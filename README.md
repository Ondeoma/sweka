# sweka

sweka は、sbirds シリーズのサービスを、プルリクエスト・ブランチごとの使い捨ての環境（プレビュー）で動かすためのツールです。
push した版を、本番と同じ配布物（`scripts/dist.sh` の `dist/`）のまま、DB・S3 付きで podman の pod に立ち上げ、URL を返します。ログインは OpenID Connect（OIDC）。ライセンス: MIT

- **プロジェクト**: 1 つのサービス（リポジトリ）。システム管理者が作り、プロジェクトの管理者・デプロイトークン・Webhook の秘密を持ちます
- **環境**: プロジェクトの中の名前（`pr-12`・`main` など）ごとに 1 つ。`https://<環境>--<プロジェクト>.<PREVIEW_DOMAIN>/` で開けます。
  配布物を受け取るたびにアプリを入れ替え、DB は残します（`?reset=true` で作り直す）
- **中身**: アプリ（JRE のイメージに配布物を読み込み専用で載せる）＋ 使い捨ての PostgreSQL ＋ 入口からの中継。S3 は共用の ScalaS3 に環境ごとのバケット
- **動かし方の記述**: 各リポジトリの `.sbirds/deploy.yml`（起動するクラス・ポート・health・環境変数. 配布物と一緒に受け取る）
- **入口**: sweka のログイン（sruru）で通すか、`X-Sweka-Token` ヘッダーに API キー・デプロイトークン（範囲に preview があるもの）・入口だけのトークンを付けて通します。どれもアプリへは渡しません。
  環境の中では `DEV_LOGIN` を使えます
- **後始末**: プルリクエストを閉じたら（spiwakawaka・GitHub・Forgejo・Gitea の Webhook）消します。`IDLE_DAYS` 日使われない環境も消します。sweka が落ちた跡（pod・ボリューム・バケット）は起動時に片付けます
- **デプロイの窓口**: プレビューで確かめた配布物を「リリース」にして、ステージング・本番などの「配置先」へ同じものを置きます。
  配置先の機械では agent（`sweka.agent.Main`）が置くべき版を取りに来て、1 台ずつ入れ替えます（失敗したら前の版に戻す）。
  承認が要る配置先（本番は既定で要る）は、プロジェクトの管理者が画面で承認するまで動きません。sweka は記録・承認・指示だけをし、本番の秘密や機械の権限を持ちません
- **画面**: 環境の一覧・詳細とアプリのログ・デプロイ（デプロイ・リリース・配置先）・プロジェクトの設定・個人設定（API キー）・管理
- **MCP**: MCP のクライアント（Claude Code など）から環境の一覧・状態・ログを見て、環境の DB に読み取り専用のロールで SQL を流せます。リリース・デプロイの参照と、デプロイの依頼もできます（承認はできません）
- **兄弟のサービスとの連携**: ログインとアイコンは **sruru**（IdP）、観測は **skorimako**、Webhook は **spiwakawaka**
- レスポンシブ対応、ダークモード

兄弟のシステム: [skea](https://github.com/Ondeoma/skea)（タスク管理）、[skiwi](https://github.com/Ondeoma/skiwi)（Wiki）、
[skawau](https://github.com/Ondeoma/skawau)（ファイル共有）、[skuaka](https://github.com/Ondeoma/skuaka)（カレンダー）、[skaka](https://github.com/Ondeoma/skaka)（Web 会議）、
[stui](https://github.com/Ondeoma/stui)（チャット）、[skereru](https://github.com/Ondeoma/skereru)（メール）、[smohua](https://github.com/Ondeoma/smohua)（フォーム）、
[stoutouwai](https://github.com/Ondeoma/stoutouwai)（シークレット）、[spiwakawaka](https://github.com/Ondeoma/spiwakawaka)（Git ホスティング）、
[skorimako](https://github.com/Ondeoma/skorimako)（オブザーバビリティ）、[sruru](https://github.com/Ondeoma/sruru)（IdP）。

設計の詳細は [docs/design.md](docs/design.md)。

**前提**: sweka は、信頼できる開発者のチームが、自分たちのリポジトリのプレビューを動かすための道具です。プレビューのアプリはリポジトリのコード（プルリクエストの中身）をそのまま動かすので、
信頼できない人のコードを動かす場（公開のプルリクエストを誰でも動かせる CI など）には使わないでください。fork からのプルリクエストには、デプロイトークンを渡さないでください。

## 構成

| モジュール | 内容 |
|---|---|
| `modules/shared` | バックエンドと画面（Scala.js）で共有する API の型と、名前の決まり（環境・プロジェクトの名前、ホスト名）（circe） |
| `modules/core` | モデル、`deploy.yml` の読み込み・確認・置き換え、配布物の展開と確認（`Archive`）、デプロイの進め方（`Rollout`）、エラーコード |
| `modules/db` | doobie のストア（ユーザー・プロジェクト・デプロイトークン・環境・入口のログイン・リリース・配置先・デプロイ）、Flyway のマイグレーション |
| `modules/auth` | OIDC（Authorization Code + PKCE）、API キー、デプロイトークン、agent のトークン |
| `modules/api` | http4s のルート、環境の操作（`EnvService`）、podman の操作（`Podman`）、バケット（`Buckets`）、入口（`Gateway`）、リリース（`ReleaseService`）、デプロイ（`DeployService`）、MCP |
| `modules/app` | 起動・設定（環境変数）・画面の配信 |
| `modules/agent` | 配置先の機械で動かす agent（`sweka.agent.Main`。JDK の HttpClient だけで動き、`core` と `shared` にだけ依る） |
| `modules/web` | 画面（[Scalactive](https://github.com/Ondeoma/scalactive) の `.st` 単一ファイルコンポーネント） |
| `frontend/` | Vite。Scala.js の出力をビルドする。PWA の manifest・アイコン |
| `tools/preview.sh` | サービスのリポジトリで dist を作り、sweka に配る（CI・手元用） |
| `tools/release.sh` | サービスのリポジトリで dist を作り、sweka のリリースにする。任意で配置先へデプロイを依頼する（CI の main 用） |
| `tools/common.sh` | `preview.sh`・`release.sh` に共通の部品（配布物を固める・API を呼ぶ） |
| `scripts/dist-agent.sh` | agent の配布物（`dist-agent/`）を作る |

技術: Scala 3.9 LTS、Cats Effect 3、http4s 1.0（マイルストーン版）、doobie、Flyway、PostgreSQL 17、podman、Scala.js + Scalactive。共通の部品は [sbirds-lib](https://github.com/Ondeoma/sbirds-lib)。

## 開発

必要なもの: JDK 25、sbt、Node.js、Docker、podman（macOS は `podman machine`）。

```bash
docker compose -f docker-compose.dev.yml up -d --wait   # PostgreSQL (:54470。テスト用の sweka_test も作る) と ScalaS3 (:3930)
scripts/dev-restart.sh                                   # バックエンドを :8132 で起動（scripts/dev-env.sh の設定。DEV_LOGIN=true）
cd frontend && npm install && npm run dev                # 画面を :5209 で起動（/api・/auth・/mcp は :8132 へ中継）
```

http://localhost:5209 を開き、名前を入れてログインします（開発用のログイン。本番は OIDC）。
環境は `http://<環境>--<プロジェクト>.localhost:8132/` で開けます（`*.localhost` はブラウザ・curl が 127.0.0.1 に向けます）。
macOS では、配布物を展開する場所（`WORK_DIR`）を `podman machine` から見えるホームの下（既定 `target/sweka-work`）に置きます。

```bash
. scripts/dev-env.sh && sbt test          # テスト。TEST_DATABASE_URL がなければ DB を使うテストは飛ばす
sbt web/fastLinkJS                         # 画面（Scala.js）だけをコンパイル
(cd frontend && npm run build)             # 画面をビルド（frontend/dist）
```

テストは `modules/core`（`deploy.yml`・置き換え・名前の決まり・デプロイの進め方）、`modules/db`（ストア）、
`modules/api`（ルートを通した配布・作り直し・削除・失敗、権限、Webhook、入口の判定と中継するヘッダー、守りのヘッダー、リリース・承認・ノードの順番・切り戻し）、
`modules/agent`（入れ替え・切り戻し・SHA-256 の確認・古い版の片付け）にあります。
podman・S3・stui は偽物（`FakePodman`・`FakeBuckets`・`FakeNotifier`）に差し替えます。

## 配る（CI・手元）

サービスのリポジトリに `.sbirds/deploy.yml` を置き、リポジトリの直下で `tools/preview.sh` を実行します。

```yaml
main: skea.app.Main           # 起動するクラス（java -cp '/app/lib/*' <main>）. command と、どちらか一方
port: 8090                    # アプリが待ち受けるポート（HTTP_PORT として渡す）
health: /healthz              # 準備ができたかを確かめるパス（2xx・3xx）
memory: 768                   # アプリのメモリの上限（MB）
preview:
  postgres: true              # 使い捨ての PostgreSQL（DATABASE_URL・DATABASE_USER・DATABASE_PASSWORD）
  s3: true                    # 共用の S3 にバケット（S3_ENDPOINT・S3_BUCKET・S3_ACCESS_KEY・S3_SECRET_KEY）
  env:
    DEV_LOGIN: "true"
    APP_SECRET: ${random}     # ${public_url}・${random}・${env} を置き換える
```

JVM でないアプリは、`main` の代わりに `command`（起動するコマンドの引数の並び）と `image`（プレビューで動かすイメージ）を書きます。

```yaml
image: docker.io/library/node:22-slim   # 省くと sweka の APP_IMAGE（Java）. sweka の APP_IMAGES で許したものだけ
command: [node, server.js]              # 配布物は /app に読み込み専用で載り、/app で動かす（シェルは通さない）
port: 3000
health: /healthz
static: false
```

- `command` のときは、配布物に `lib/` は要りません。アプリは `HTTP_PORT` で待ち受け、`/app` には書き込めません（書くなら `/tmp`）。
- 権限はすべて落として動かします（`--cap-drop all`・`no-new-privileges`）。1024 未満のポートは使えません。
- ほかの言語のリポジトリでは、`SWEKA_BUILD`（配布物を作るコマンド。既定 `scripts/dist.sh`）と `SWEKA_DIST`（配布物のディレクトリ。既定 `dist`）で `tools/preview.sh`・`tools/release.sh` に合わせます。

```bash
SWEKA_URL=https://sweka.example.com SWEKA_TOKEN=sweka_dt_... ../sweka/tools/preview.sh            # 環境の名前はブランチから
SWEKA_URL=... SWEKA_TOKEN=... ../sweka/tools/preview.sh pr-12 --smoke                              # 配ったあと scripts/smoke.sh <URL> を流す
```

- `scripts/dist.sh`（`SWEKA_BUILD`）を実行し、`dist/`（`SWEKA_DIST`）の中身と `.sbirds/deploy.yml` を tar.gz にして `PUT /api/projects/<p>/envs/<環境>` に送ります。
  準備ができたら URL を出し、失敗したら理由とアプリのログの末尾を出して、0 以外で終わります。
- オプション: `--project`（既定はディレクトリの名前）・`--deploy <deploy.yml>`・`--no-build`・`--reset`（DB とバケットを作り直す）・`--no-wait`・`--smoke`。
- `--smoke` は、その環境の入口だけを通れる短命（30 分）のトークンを sweka に発行させ（`POST …/envs/<環境>/gateway-token`）、それを `X-Sweka-Token` に付ける `.curlrc` を一時ディレクトリに作り、`CURL_HOME` で `scripts/smoke.sh` の curl に読ませます。
- トークンは環境変数から読み、コマンドラインには出しません。配布物を作るコマンドと `smoke.sh`（リポジトリのコード）には `SWEKA_TOKEN` を見せません。
- プルリクエストの CI に置くのは、範囲が「プレビュー」だけで、環境の名前の頭を `pr-` に絞ったデプロイトークンにします（下の「デプロイトークンの範囲」）。

## 本番・ステージングへ置く（デプロイの窓口）

同じ `deploy.yml` と同じ配布物（tar.gz）を、プレビュー → ステージング → 本番へ順に上げます。

1. **リリースを作る**: プレビュー環境の画面の「この版をリリースにする」か、CI の main で `tools/release.sh --preview <環境> --smoke`。
   `--preview` を付けると、先にその環境へ配って（DB などは作り直す）準備ができるのを待ち、`--smoke` なら `scripts/smoke.sh` も通してから、
   その環境の配布物をリリースにします（`POST /api/projects/<p>/envs/<環境>/release`）。確かめたものと同じ配布物が配置先に置かれます。
   リリースにしたあと、環境は消します（`--keep-preview` で残す）。`--preview` を付けなければ、確かめずにリリースにします（`PUT /api/projects/<p>/releases`）。
   リリースは共用の S3 の専用のバケット（`RELEASE_BUCKET`）に置き、番号（`r12`）を付けます。同じ中身（SHA-256）なら作り直さずに前のものを使います。
2. **配置先を作る**: プロジェクトの「デプロイ」→「配置先」で、`staging`・`production` などを作り、ノード（機械）を足します。
   ノードを足すと agent のトークン（`sweka_ag_…`）を一度だけ見せます。`production` は既定で承認が要ります。「2 人の目」にすると依頼した本人は承認できません。
   stui の受信 Webhook の URL を入れると、承認待ち・開始・成功・失敗・切り戻し・取り消しを知らせます。
3. **デプロイを依頼する**: リリースの「配置先へ」・環境の「配置先へ」・`tools/release.sh --target <配置先>`・API・MCP の `request_deploy`。
   承認が要る配置先は「承認待ち」で止まり、プロジェクトの管理者が画面のデプロイの詳細で承認すると始まります。
4. **agent が置く**: 名前の順に 1 台ずつ、agent が配布物を取りに来て入れ替え、health を待って報告します。
   1 台でも失敗したら残りを飛ばし、置き終えたノードを逆の順に前の版へ戻します（「切り戻し済み」）。

```bash
SWEKA_URL=https://sweka.example.com SWEKA_TOKEN=sweka_dt_... ../sweka/tools/release.sh --preview release --smoke --target production
```

- `tools/release.sh` のオプション: `--project`・`--deploy <deploy.yml>`・`--no-build`・`--note <文>`・`--target <配置先>`・`--wait`（成功でなければ 0 以外で終わる）・
  `--preview <環境>`（先にプレビューで確かめる）・`--smoke`（`--preview` の環境で `scripts/smoke.sh` を流す）・`--keep-preview`（環境を残す）。

### agent

```bash
scripts/dist-agent.sh            # dist-agent/lib/*.jar と dist-agent/sweka-agent を作る（JDK 25 で動く）
SWEKA_URL=https://sweka.example.com SWEKA_AGENT_TOKEN=sweka_ag_... APP_DIR=/srv/skea \
  RESTART_CMD='sudo systemctl restart skea' dist-agent/sweka-agent
```

| 変数 | 内容 |
|---|---|
| `SWEKA_URL` | sweka の URL（必須。`https://`。`http://` はこの機械の中〈localhost・127.0.0.1〉の sweka だけ） |
| `SWEKA_AGENT_TOKEN` | このノードの agent のトークン（必須。`sweka_ag_…`。1 つのノードにだけ効く） |
| `APP_DIR` | アプリを置く場所（必須）。`releases/<リリースの ID>/` に展開し、`current` のリンクを差し替える |
| `RESTART_CMD` | 入れ替えたあとに動かすコマンド（必須。`sh -c` で `APP_DIR` の中で動かす）。`APP_DIR`・`SWEKA_RELEASE`・`SWEKA_RELEASE_DIR`・`APP_MAIN`・`APP_PORT` を渡す。`command` のアプリなら `APP_COMMAND`（sh 用に引用した 1 行。`eval "exec $APP_COMMAND"` で動かせる）、`image` があれば `APP_IMAGE` も（`SWEKA_AGENT_TOKEN` は渡さない） |
| `HEALTH_URL` | 入れ替えたあとに確かめる URL（既定 `http://127.0.0.1:<deploy.yml の port><health>`） |
| `POLL_INTERVAL` | 問い合わせの間隔（秒。既定 15） |
| `HEALTH_TIMEOUT`・`RESTART_TIMEOUT` | health を待つ秒数（既定 180）・`RESTART_CMD` を待つ秒数（既定 300） |
| `KEEP_RELEASES` | 残す版の数（既定 3。2 以上） |
| `MAX_DIST_MB` | 受け取る配布物の上限（既定 512。超えたら取り出しを止める） |

- agent は秘密を扱いません。アプリの本番の設定（DB のパスワードなど）は、その機械の systemd の `EnvironmentFile` などで渡してください。
- 問い合わせのたびに、最後に見えた時刻・agent の版・今の版を sweka に知らせます（配置先の画面に出ます）。

## 配布・起動

```bash
scripts/dist.sh                                     # dist/lib/*.jar と dist/static（画面）を作る
STATIC_DIR=dist/static java -cp 'dist/lib/*' sweka.app.Main
```

sweka を動かす機械には podman が要ります（sweka を動かす利用者で `podman` が使えること）。
`PREVIEW_DOMAIN` のワイルドカード（`*.pv.example.com`）の DNS と TLS の証明書を、sweka の前のリバースプロキシに向けます。

### 環境変数

| 変数 | 内容 |
|---|---|
| `DATABASE_URL`・`DATABASE_USER`・`DATABASE_PASSWORD` | PostgreSQL（必須）。`DATABASE_POOL_SIZE`（既定 10） |
| `PUBLIC_URL` | 利用者から見た URL（必須。例: `https://sweka.example.com`） |
| `APP_SECRET` | 秘密の値（Webhook の秘密・stui の受信 Webhook の URL・環境の乱数）を DB で暗号化する鍵（必須。32文字以上の乱数。`openssl rand -base64 48` など。開発用のログインのときだけ省ける） |
| `APP_SECRET_PREVIOUS` | 前の `APP_SECRET`（入れ替えのときだけ。カンマ区切りで複数可）。読むときだけ使い、起動のときに今の鍵で書き直す。ログに `[secret-rewrap]` が出て書き直しが済んだら外す |
| `PREVIEW_DOMAIN` | 環境のホスト名の親（必須。例: `pv.example.com`。開発は `localhost`） |
| `PREVIEW_SCHEME` | 環境の URL の scheme（既定 `https`。`http` は開発用のログインか localhost のときだけ） |
| `PREVIEW_PORT` | 環境の URL に付けるポート（既定なし。`PREVIEW_DOMAIN=localhost` なら `HTTP_PORT`） |
| `HTTP_PORT` | 待ち受けるポート（既定 8080） |
| `BIND_HOST` | 待ち受けるアドレス（既定 `0.0.0.0`。`DEV_LOGIN` のときは既定 `127.0.0.1`） |
| `STATIC_DIR` | ビルドした画面（`dist/static`）。指定すると画面も配信する |
| `WORK_DIR` | 配布物を受け取り、展開する場所（既定 `/var/lib/sweka`。`:`・`,` は使えない） |
| `PODMAN` | podman のコマンド（既定 `podman`。空白で区切って `podman --connection other` のようにも書ける） |
| `APP_IMAGE`・`PG_IMAGE`・`RELAY_IMAGE` | アプリ（既定 `eclipse-temurin:25-jre`）・PostgreSQL（既定 `groonga/pgroonga:4.1.0-alpine-17-slim`。PGroonga を使うサービスがあるため）・中継（既定 `busybox:1.37`）のイメージ。本番では `<名前>@sha256:<digest>` で固める（タグは付け替えられるため） |
| `APP_IMAGES` | `deploy.yml` の `image` に許すイメージ（`,` 区切り。末尾が `/` なら頭が一致するもの。既定 `docker.io/library/`。`APP_IMAGE` はいつも許す） |
| `S3_ENDPOINT`・`S3_ACCESS_KEY`・`S3_SECRET_KEY`・`S3_REGION` | 共用の S3（バケットを作る・消す権限が要る）。無ければ `preview.s3: true` の配布を断る |
| `PREVIEW_S3_SHARE_KEY` | `true` で、`PREVIEW_S3_ACCESS_KEY` が無いときに sweka の鍵を環境に渡す（開発用。`DEV_LOGIN` のときだけ効く） |
| `S3_PUBLIC_ENDPOINT` | 環境の中から見た共用の S3 の URL（既定 `http://host.containers.internal:<S3 のポート>`） |
| `PREVIEW_S3_ACCESS_KEY`・`PREVIEW_S3_SECRET_KEY` | 環境のアプリに渡す S3 の鍵（`preview.s3: true` に要る）。環境のバケットを作るときに、バケットのポリシーでこの鍵にそのバケットの中身の読み書きだけを許す。無ければ `preview.s3: true` の配布を断る（sweka の鍵は渡さない） |
| `MAX_ENVS` | 同時に置ける環境の数（既定 12） |
| `MAX_ENVS_PER_PROJECT` | 1 つのプロジェクトが同時に置ける環境の数（既定 6） |
| `PREVIEW_EGRESS` | `restricted`（既定）: 配布の前に、環境から内部のアドレス（`PREVIEW_EGRESS_PROBE`）へ届かないことを確かめ、届くなら配布を断る。`open`: 確かめない（開発用） |
| `PREVIEW_EGRESS_PROBE` | 環境から届いてはいけない `ホスト:ポート`（カンマ区切り。既定は `DATABASE_URL` の DB。localhost なら `host.containers.internal`） |
| `PREVIEW_NETWORK` | 環境の pod をつなぐ podman のネットワーク（既定は podman の既定。外向きを絞ったネットワークを用意したときに指定する） |
| `PREVIEW_APP_USER` | アプリのコンテナを動かす利用者（既定 `65534:65534`。`image` にするとイメージの既定） |
| `PREVIEW_CPUS` | アプリのコンテナの CPU の上限（既定 1.0。0 なら上限なし） |
| `PREVIEW_CA_FILE` | 環境のアプリの JVM に信じさせる CA（PEM。内部の CA など）。指定すると、JDK の既定の信頼にこの CA を足した truststore（`WORK_DIR/trust/truststore.p12`）を作り、アプリのコンテナに読むだけで載せて `-Djavax.net.ssl.trustStore` で渡す（`command` のアプリは `JAVA_TOOL_OPTIONS` の頭に足す）。無ければ今までどおり |
| `IDLE_DAYS` | 配布も入口の利用も無い環境を消すまでの日数（既定 7） |
| `MAX_DIST_MB` | 受け取る配布物の上限（既定 512） |
| `HEALTH_TIMEOUT` | health が通るのを待つ秒数（既定 180） |
| `PODMAN_REMOTE` | `true` で podman がほかの機械にある（`PODMAN='podman --connection other'`）とみなし、配布物をボリュームに読み込んで載せる |
| `PODMAN_ADDR` | pod のポートを出す・つなぐアドレス（既定 `127.0.0.1`）。中継は入口だけが知る値（`X-Sweka-Relay`）を確かめるが、値は平文の HTTP で流れるため、ループバック以外は `PODMAN_ADDR_EXPOSED=true` を添えたときだけ受け付ける（ほかの機械の podman なら、SSH のトンネルか WireGuard などの閉じた経路の中のアドレスにする） |
| `RELEASE_BUCKET` | リリースを置く共用の S3 のバケット（既定 `sweka-releases`） |
| `RELEASE_KEEP` | プロジェクトごとに残すリリースの数（既定 20。どこかの配置先で今使っているものは消さない） |
| `OUTBOUND_ALLOW_HOSTS`・`OUTBOUND_ALLOW_PRIVATE` | stui への通知で、内側のアドレスに送ってよいホスト（カンマ区切り）・内側のアドレスをすべて許す（`true`。開発用） |
| `OIDC_ISSUER`・`OIDC_CLIENT_ID`・`OIDC_CLIENT_SECRET` | OIDC の IdP（sruru）。リダイレクト URI は `${PUBLIC_URL}/auth/callback`。`OIDC_GROUPS_CLAIM`（既定 `groups`）。sruru のアプリの `user_update_uri` に `${PUBLIC_URL}/auth/user-events` を登録すると、sruru で無効にした・外した人は sweka でも自動で止まり（画面・入口のセッションを消し、API キーを断る。デプロイトークンはプロジェクトのものなので止まらない）、sruru で戻すと自動で戻る。1 日 1 回 sruru と照らし合わせる |
| `ADMIN_GROUPS` | システム管理者にする IdP のグループ（カンマ区切り）。プロジェクトを作れ、すべてのプロジェクトを管理できる |
| `TIMEZONE` | 新しいユーザーの既定のタイムゾーン（既定 `Asia/Tokyo`） |
| `OTEL_EXPORTER_OTLP_ENDPOINT`・`OTEL_EXPORTER_OTLP_HEADERS` | skorimako へログ・トレース・メトリクスを送る |
| `RATE_LIMIT_AUTH`・`RATE_LIMIT_PUBLIC` | IP ごとの1分あたりの回数の上限（0 なら制限しない） |
| `TRUSTED_PROXIES` | リバースプロキシの IP か CIDR（カンマ区切り）。ここから来た要求だけ `X-Forwarded-For` を信じる |
| `LOG_FORMAT`（`text`・`json`）・`LOG_LEVEL` | 標準出力のログ |
| `NODE_ID` | ノードの名前（ログに出る。省略するとホスト名から作る） |
| `DEV_LOGIN` | `true` で開発用のログイン（名前だけ）。`PUBLIC_URL` が localhost のときだけ使える。このときは 127.0.0.1 だけで待ち受ける |

## API

- **API キー**: 個人設定で発行する（`sweka_…`。スコープは read・write）。あなたの権限で使う。承認の設定を弱める変更・配置先の削除・管理者の付け外しはできない（画面から）。
- **デプロイトークン**: プロジェクトの設定で発行する（`sweka_dt_…`）。そのプロジェクトの、選んだ範囲のことだけができる（下の表）。
- **入口だけのトークン**: `POST /api/projects/{p}/envs/{環境}/gateway-token` で発行する（30 分。その環境の入口を通るだけ。CI の smoke 用）。
- どれも `Authorization: Bearer <キー>` で送る（入口では `X-Sweka-Token: <キー>`）。

### デプロイトークンの範囲

| 範囲 | できること |
|---|---|
| `preview` | 環境の配布・作り直し・削除・状態を見る・入口を通る・入口だけのトークンの発行（環境の名前の頭で絞れる。例: `pr-`） |
| `release` | リリースを作る（`PUT …/releases`。`POST …/envs/{環境}/release` は `preview` も要る） |
| `deploy` | すべての配置先へデプロイを依頼する・取り消す |
| `deploy:<配置先>` | その配置先にだけ依頼する・取り消す（例: `deploy:staging`） |

- 発行のときに範囲を選ばなければ `preview` だけになります。
- **既存のトークンの扱い（移行）**: 範囲ができる前に発行したトークンは、マイグレーション（`V2__token_scopes.sql`）で `preview`・`release`・`deploy` を持ち、これまでどおり動きます。
  プルリクエストの CI に置いているものは、範囲を `preview`・環境の名前の頭を `pr-` にして発行し直し、古いトークンを失効させてください。
  main の CI には `release`（と `deploy:staging` など、要る配置先だけ）のトークンを置きます。

| API | 内容 |
|---|---|
| `GET /api/projects`・`POST /api/projects` | プロジェクトの一覧・作成（作成はシステム管理者） |
| `GET`・`PATCH`・`DELETE /api/projects/{p}` | プロジェクトの情報・リポジトリの変更・削除（削除は `?confirm={p}` が要り、環境が残っていれば断る） |
| `GET`・`PUT /api/projects/{p}/admins` | プロジェクトの管理者（変更は画面のセッションで直近にログインした人だけ。100 人まで） |
| `GET`・`POST /api/projects/{p}/tokens`・`DELETE …/tokens/{ID}` | デプロイトークンの一覧・発行（画面のセッションからだけ）・失効 |
| `POST`・`DELETE /api/projects/{p}/hook-secret` | Webhook の秘密の作り直し（このときだけ見せる）・削除 |
| `GET /api/projects/{p}/audit` | プロジェクトの監査ログ |
| `GET /api/envs`・`GET /api/projects/{p}/envs` | 環境の一覧 |
| `PUT /api/projects/{p}/envs/{環境}?sha=&ref=&reset=&wait=` | 配布物（tar.gz）を受け取り、作る・入れ替える。準備ができたら 200、失敗は 422（どちらも環境とログの末尾）、`wait=false` なら 202 |
| `GET`・`DELETE /api/projects/{p}/envs/{環境}` | 環境の状態・削除 |
| `POST /api/projects/{p}/envs/{環境}/gateway-token` | その環境の入口だけを通れる、30 分のトークンを発行する（`{"token": …, "expiresAt": …}`） |
| `GET /api/projects/{p}/envs/{環境}/logs?lines=` | アプリのログの末尾（人だけ） |
| `POST /api/projects/{p}/envs/{環境}/sql` | 環境の DB に読み取り専用のロールで SQL を流す（`{"sql": …, "maxRows": …}`。人だけ。文は 1 つだけ。psql のコマンド〈`\` で始まるもの〉は不可） |
| `GET /api/projects/{p}/releases`・`GET …/releases/{番号}` | リリースの一覧・1 つ |
| `PUT /api/projects/{p}/releases?sha=&ref=&note=` | 配布物（tar.gz）をリリースにする。新しく作れば 201、同じ中身があれば 200 |
| `POST /api/projects/{p}/envs/{環境}/release` | プレビュー環境の今の配布物をリリースにする |
| `GET`・`POST /api/projects/{p}/targets`・`PATCH`・`DELETE …/targets/{配置先}` | 配置先の一覧・作成・変更・削除（管理者。承認を外す・2 人の目を外す変更と削除は、画面のセッションで直近〈15 分〉にログインした人だけ） |
| `POST …/targets/{配置先}/nodes`・`POST …/nodes/{ノード}/token`・`DELETE …/nodes/{ノード}` | ノードを足す・agent のトークンを作り直す（画面のセッションからだけ）・外す |
| `GET`・`POST /api/projects/{p}/deployments` | デプロイの一覧（`?target=&active=true`）・依頼（`{"release": 12, "target": "staging", "note": …}`） |
| `GET /api/projects/{p}/deployments/{番号}` | デプロイの状態とノードごとの進み具合 |
| `POST …/deployments/{番号}/approve` | 承認（画面のセッションからだけ。プロジェクトの管理者） |
| `GET /api/deployments/pending` | すべてのプロジェクトの承認待ち（人だけ。`canApprove` で承認できるかが分かる） |
| `POST /api/deployments/approve` | まとめて承認（`{"items": [{"project": "skea", "number": 12}, …]}`、100 件まで。画面のセッションからだけ。結果は 1 件ずつ `ok`・`message`） |
| `POST …/deployments/{番号}/cancel` | 取り消し（実行中なら、いま置いているノードのあとを飛ばす） |
| `POST /api/agent/poll`・`POST /api/agent/report`・`GET /api/agent/releases/{ID}` | agent 用（`Authorization: Bearer sweka_ag_…`） |
| `POST /api/hooks/git/{p}` | spiwakawaka・GitHub・Forgejo・Gitea の Webhook（`X-Hub-Signature-256`。本文は JSON か、GitHub の form〈`payload=`〉）。プルリクエストを閉じたら `pr-<番号>` を消す。同じ配送（`X-GitHub-Delivery` など）は 1 度だけ扱う |
| `POST /mcp` | MCP（`list_envs`・`get_env`・`env_logs`・`env_sql`・`delete_env`・`list_releases`・`list_deployments`・`get_deployment`・`request_deploy`） |

```bash
claude mcp add --transport http sweka https://sweka.example.com/mcp --header "Authorization: Bearer sweka_..."
```

## 安全のための決まり

- 配布物は、通常のファイルとディレクトリだけを受け付けます（絶対パス・`..`・リンクは断る）。展開した中身の大きさと項目（ディレクトリを含む）の数に上限があります。
- アプリのコンテナは、配布物を読み込み専用で載せ、`--cap-drop all`・`no-new-privileges`・`--read-only`（書けるのは `/tmp` だけ）・root でない利用者（`PREVIEW_APP_USER`）・
  メモリ・CPU・プロセスの数の上限付きで動かします。ログは 10MB で切り替えます。環境変数はファイル（0600）で渡し、コマンドラインに出しません。
- pod のポートは `PODMAN_ADDR`（既定 127.0.0.1）にだけ出し、入口だけがつなぎます。入口は sweka のログインかトークンを確かめ、`X-Sweka-Token` と sweka の Cookie をアプリに渡さず、
  アプリがそれらの Cookie を置く `Set-Cookie` も捨てます。
- pod の中の中継は、入口から来た要求かを、環境ごとの乱数（入口だけが知る. DB に暗号化して持つ）で確かめます。入口は中継へ送る要求の `X-Sweka-Relay` に乱数を付け、
  中継はその SHA-256 を、持っている値（乱数そのものではなく SHA-256 だけを環境変数のファイルで渡す）と比べ、合わなければ 403 で断ります。
  ヘッダーは中継で外し、アプリには渡しません（利用者が付けた `X-Sweka-Relay` は入口で捨てる）。同じ網の機械・ほかの環境のアプリが出口のポートに直接つないでも、アプリには届きません。
  - 中継は 1 本のつなぎの最初の要求だけを確かめるので、入口は中継へ `Connection: close` を付けて、つなぎを使い回しません（要求ごとにつなぎ直す）。
    アプリの応答は長さ（`Content-Length`・chunked）で区切られている前提です（http4s の ember は必ず区切る）。
  - この仕組みが入る前の版で作った環境は乱数を持たず、中継も確かめません。次の配布（作り直し・Webhook・CI）で乱数を作り、中継を作り直します。
    それまで入口は値を付けません（確かめない中継を通して、アプリに値が届かないように）。古い環境を残さないなら、入れ替えたあとに配布し直してください。
  - 入れ替えの間、古い版の sweka は値を付けないので、新しい版で配布し直した環境には、古い版の入口からは 403 になります。
- 入口のログインは、sweka 本体で一度だけ使えるコード（2 分・ホストに結び付ける）を作り、環境のホストで、そのホストだけに効く Cookie（https では `__Host-sweka_gw`）に替えます。
  ほかの環境のアプリが親ドメインに同じ名前の Cookie を置いても、入口のログインは上書きされません。入口の Cookie の値は、sweka 本体のセッションとしては使えません。
- 入口の Cookie で通す、状態を変える要求と WebSocket は、その環境のページから来たもの（Origin・`Sec-Fetch-Site`）だけを中継します。
- デプロイトークンには、ほかのプロジェクトがあることも見せません。プロジェクトの設定は変えられず、ログ・SQL も見られません。範囲（上の表）の外のことは `SWEKA-1025` で断ります。
- 2 人の目の配置先で、デプロイトークンで依頼したデプロイは、そのトークンを発行した人の依頼とみなします（発行した人は承認できない）。
- `env_sql` は `psql -c` で、読み取り専用のロール（`pg_read_all_data` だけ）・読み取り専用のトランザクション・10 秒・同時接続 3・行数の上限付きで流します（ロールの既定値でも掛ける）。
  文は 1 つだけです（`set statement_timeout = 0; …` のように設定を外してから流すことはできない）。psql のコマンド（`\!`・`\c` など）は使えません。
- Webhook は秘密で署名を確かめ、プロジェクトのリポジトリと違う送り元は断ります。プロジェクトが無い・秘密が無い・署名が違う、はどれも同じ 401 で返します（プロジェクトがあるかを見せない）。
  同じ配送の ID は 1 日のあいだ 1 度だけ扱います。IP ごとの回数の上限（`RATE_LIMIT_PUBLIC`）も掛けます。
- デプロイトークン・API キー・agent のトークンは DB にハッシュだけを置き、発行した直後に一度だけ見せます。
- Cookie のセッションで状態を変える要求は、画面が付ける `X-Sweka` ヘッダーがあり、Origin（なければ Referer）・`Sec-Fetch-Site` が自分のサイトのものだけを受け付けます
  （Cookie だけを持つ curl なども断る）。`Authorization` の付いた要求は Cookie のセッションとしては扱いません。画面には CSP を付け、ほかのサイトへの埋め込みは許しません。
- 環境のアプリに渡す S3 の鍵は `PREVIEW_S3_ACCESS_KEY` で、その環境のバケットだけに効きます（バケットのポリシーで許す。リリースのバケットやほかの環境のバケットには届かず、ポリシーの変更・バケットの削除もできない）。
  この鍵が無ければ `preview.s3: true` の配布を断ります（sweka の鍵は渡さない）。
- 環境のアプリからの外向きの通信は、下の「プレビューの外向きの通信」のとおり、ホストで絞ります。sweka は配布の前に、環境から内部のアドレスへ届かないことを確かめます。環境には本番の秘密を渡さないでください。
- デプロイの承認は、画面のセッションからプロジェクトの管理者だけができます。API キー・デプロイトークン・MCP では承認できません。
  承認の設定を弱める変更（承認を外す・2 人の目を外す）・配置先の削除・プロジェクトの管理者とシステム管理者の付け外しも、画面のセッションで、直近（15 分）にログインした人だけができます（`SWEKA-1026` なら、ログインし直す）。
- https では、本体のセッションとログインの途中の Cookie を `__Host-` の名前で置きます（環境のアプリが親ドメインに同じ名前の Cookie を置いても、本体のセッションを固定できない）。
  それでも環境のアプリは sweka 本体と同じサイト（registrable domain）にあるので、`PREVIEW_DOMAIN` は本体とは別の登録ドメイン（例: 本体 `sweka.example.com`・環境 `*.example-preview.net`）にすることを勧めます。
- agent のトークンは 1 つのノードにだけ効き、そのノードに置くべきリリースしか取り出せません。agent は配布物の大きさと SHA-256 を確かめてから展開し、
  トークンを `RESTART_CMD` に渡しません。
- sweka はノードに秘密を渡しません（配布物と指示だけ）。本番の秘密は配置先の機械に置きます。

## プレビューの外向きの通信

プレビューのアプリはリポジトリのコードなので、sweka の機械の内側（sweka の DB・S3・メタデータのアドレス・社内のサービス）へ出られないようにします。
podman の pasta（rootless の既定）では、コンテナからホストのループバックと、ホストが届くすべてのアドレスへ出られるため、ホストのファイアウォールで絞ります。

- sweka は配布の前に、`PREVIEW_EGRESS_PROBE` のアドレスへ環境と同じネットワークのコンテナから届くかを確かめ（`nc -z`。結果は 10 分覚える）、届く・確かめられないなら配布を `SWEKA-3013`（503）で断ります。
  開発機などで絞らないときは `PREVIEW_EGRESS=open` にします。
- 絞り方の例（**この機械の環境に依存するため、試していません**。使う前に、絞ったあと `PREVIEW_EGRESS=restricted` で配布できること・アプリから内部のアドレスへ届かないことを確かめてください）:

```bash
# rootful の podman: 環境用のネットワークを作り、そのブリッジからの内部・ホストへの通信を落とす
podman network create --subnet 10.89.40.0/24 sweka-preview      # PREVIEW_NETWORK=sweka-preview
nft add table inet sweka
nft add chain inet sweka fwd '{ type filter hook forward priority 0; }'
nft add chain inet sweka in  '{ type filter hook input priority 0; }'
nft add rule inet sweka fwd ip saddr 10.89.40.0/24 ip daddr '{ 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 169.254.0.0/16, 100.64.0.0/10 }' drop
nft add rule inet sweka in  ip saddr 10.89.40.0/24 drop          # ホスト自身（sweka・DB・S3）へは出さない
# 中継（入口 → pod）はホストから pod への通信なので、この規則には掛からない

# rootless の podman（pasta）: sweka を動かす利用者の通信から、内部のアドレスへの新しい接続を落とす
# （sweka 自身が DB・S3 へつなぐ必要があるので、sweka とは別の利用者で podman を動かし、その利用者だけを絞る）
nft add rule inet sweka out meta skuid sweka-podman ip daddr '{ 127.0.0.0/8, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 169.254.0.0/16 }' ct state new drop
```

- 環境の pod どうしは、ネットワークが同じでも、出したポートは `PODMAN_ADDR` にだけあるので、絞ったあとは互いに届きません。
