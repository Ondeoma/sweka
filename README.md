# sweka

sweka は、sbirds シリーズのサービスを、プルリクエスト・ブランチごとの使い捨ての環境（プレビュー）で動かすためのツールです。
push した版を、本番と同じ配布物（`scripts/dist.sh` の `dist/`）のまま、DB・S3 付きで podman の pod に立ち上げ、URL を返します。ログインは OpenID Connect（OIDC）。ライセンス: MIT

- **プロジェクト**: 1 つのサービス（リポジトリ）。システム管理者が作り、プロジェクトの管理者・デプロイトークン・Webhook の秘密を持ちます
- **環境**: プロジェクトの中の名前（`pr-12`・`main` など）ごとに 1 つ。`https://<環境>--<プロジェクト>.<PREVIEW_DOMAIN>/` で開けます。
  配布物を受け取るたびにアプリを入れ替え、DB は残します（`?reset=true` で作り直す）
- **中身**: アプリ（JRE のイメージに配布物を読み込み専用で載せる）＋ 使い捨ての PostgreSQL ＋ 入口からの中継。S3 は共用の ScalaS3 に環境ごとのバケット
- **動かし方の記述**: 各リポジトリの `.sbirds/deploy.yml`（起動するクラス・ポート・health・環境変数. 配布物と一緒に受け取る）
- **入口**: sweka のログイン（sruru）で通すか、`X-Sweka-Token` ヘッダーに API キー・デプロイトークンを付けて通します。どちらもアプリへは渡しません。
  環境の中では `DEV_LOGIN` を使えます
- **後始末**: プルリクエストを閉じたら（spiwakawaka・GitHub・Forgejo・Gitea の Webhook）消します。`IDLE_DAYS` 日使われない環境も消します。sweka が落ちた跡（pod・ボリューム・バケット）は起動時に片付けます
- **デプロイの窓口**: プレビューで確かめた配布物を「リリース」にして、ステージング・本番などの「配置先」へ同じものを置きます。
  配置先の機械では agent（`sweka.agent.Main`）が置くべき版を取りに来て、1 台ずつ入れ替えます（失敗したら前の版に戻す）。
  承認が要る配置先（本番は既定で要る）は、プロジェクトの管理者が画面で承認するまで動きません。sweka は記録・承認・指示だけをし、本番の秘密や機械の権限を持ちません
- **画面**: 環境の一覧・詳細とアプリのログ・デプロイ（デプロイ・リリース・配置先）・プロジェクトの設定・個人設定（API キー）・管理
- **MCP**: MCP のクライアント（Claude Code など）から環境の一覧・状態・ログを見て、環境の DB に読み取り専用で SQL を流せます。リリース・デプロイの参照と、デプロイの依頼もできます（承認はできません）
- **兄弟のサービスとの連携**: ログインとアイコンは **sruru**（IdP）、観測は **skorimako**、Webhook は **spiwakawaka**
- レスポンシブ対応、ダークモード

兄弟のシステム: [skea](https://github.com/Ondeoma/skea)（タスク管理）、[skiwi](https://github.com/Ondeoma/skiwi)（Wiki）、
[skawau](https://github.com/Ondeoma/skawau)（ファイル共有）、[skuaka](https://github.com/Ondeoma/skuaka)（カレンダー）、[skaka](https://github.com/Ondeoma/skaka)（Web 会議）、
[stui](https://github.com/Ondeoma/stui)（チャット）、[skereru](https://github.com/Ondeoma/skereru)（メール）、[smohua](https://github.com/Ondeoma/smohua)（フォーム）、
[stoutouwai](https://github.com/Ondeoma/stoutouwai)（シークレット）、[spiwakawaka](https://github.com/Ondeoma/spiwakawaka)（Git ホスティング）、
[skorimako](https://github.com/Ondeoma/skorimako)（オブザーバビリティ）、[sruru](https://github.com/Ondeoma/sruru)（IdP）。

設計の詳細は [docs/design.md](docs/design.md)。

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
- `--smoke` は、`X-Sweka-Token` を付ける `.curlrc` を一時ディレクトリに作り、`CURL_HOME` で `scripts/smoke.sh` の curl に読ませます。
- トークンは環境変数から読み、コマンドラインには出しません。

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
| `PREVIEW_DOMAIN` | 環境のホスト名の親（必須。例: `pv.example.com`。開発は `localhost`） |
| `PREVIEW_SCHEME` | 環境の URL の scheme（既定 `https`。`http` は開発用のログインか localhost のときだけ） |
| `PREVIEW_PORT` | 環境の URL に付けるポート（既定なし。`PREVIEW_DOMAIN=localhost` なら `HTTP_PORT`） |
| `HTTP_PORT` | 待ち受けるポート（既定 8080） |
| `BIND_HOST` | 待ち受けるアドレス（既定 `0.0.0.0`。`DEV_LOGIN` のときは既定 `127.0.0.1`） |
| `STATIC_DIR` | ビルドした画面（`dist/static`）。指定すると画面も配信する |
| `WORK_DIR` | 配布物を受け取り、展開する場所（既定 `/var/lib/sweka`。`:`・`,` は使えない） |
| `PODMAN` | podman のコマンド（既定 `podman`。空白で区切って `podman --connection other` のようにも書ける） |
| `APP_IMAGE`・`PG_IMAGE`・`RELAY_IMAGE` | アプリ（既定 `eclipse-temurin:25-jre`）・PostgreSQL（既定 `groonga/pgroonga:4.1.0-alpine-17-slim`。PGroonga を使うサービスがあるため）・中継（既定 `busybox:1.37`）のイメージ |
| `APP_IMAGES` | `deploy.yml` の `image` に許すイメージ（`,` 区切り。末尾が `/` なら頭が一致するもの。既定 `docker.io/library/`。`APP_IMAGE` はいつも許す） |
| `S3_ENDPOINT`・`S3_ACCESS_KEY`・`S3_SECRET_KEY`・`S3_REGION` | 共用の S3（バケットを作る・消す権限が要る）。無ければ `preview.s3: true` の配布を断る |
| `S3_PUBLIC_ENDPOINT` | 環境の中から見た共用の S3 の URL（既定 `http://host.containers.internal:<S3 のポート>`） |
| `PREVIEW_S3_ACCESS_KEY`・`PREVIEW_S3_SECRET_KEY` | 環境のアプリに渡す S3 の鍵（勧める）。環境のバケットを作るときに、バケットのポリシーでこの鍵にそのバケットの中身の読み書きだけを許す。無ければ sweka の鍵をそのまま渡す（リリースのバケットにも届く） |
| `MAX_ENVS` | 同時に置ける環境の数（既定 12） |
| `IDLE_DAYS` | 配布も入口の利用も無い環境を消すまでの日数（既定 7） |
| `MAX_DIST_MB` | 受け取る配布物の上限（既定 512） |
| `HEALTH_TIMEOUT` | health が通るのを待つ秒数（既定 180） |
| `PODMAN_REMOTE` | `true` で podman がほかの機械にある（`PODMAN='podman --connection other'`）とみなし、配布物をボリュームに読み込んで載せる |
| `PODMAN_ADDR` | pod のポートを出す・つなぐアドレス（既定 `127.0.0.1`。ほかの機械の podman なら、その機械の内側のアドレス） |
| `RELEASE_BUCKET` | リリースを置く共用の S3 のバケット（既定 `sweka-releases`） |
| `RELEASE_KEEP` | プロジェクトごとに残すリリースの数（既定 20。どこかの配置先で今使っているものは消さない） |
| `OUTBOUND_ALLOW_HOSTS`・`OUTBOUND_ALLOW_PRIVATE` | stui への通知で、内側のアドレスに送ってよいホスト（カンマ区切り）・内側のアドレスをすべて許す（`true`。開発用） |
| `OIDC_ISSUER`・`OIDC_CLIENT_ID`・`OIDC_CLIENT_SECRET` | OIDC の IdP（sruru）。リダイレクト URI は `${PUBLIC_URL}/auth/callback`。`OIDC_GROUPS_CLAIM`（既定 `groups`） |
| `ADMIN_GROUPS` | システム管理者にする IdP のグループ（カンマ区切り）。プロジェクトを作れ、すべてのプロジェクトを管理できる |
| `TIMEZONE` | 新しいユーザーの既定のタイムゾーン（既定 `Asia/Tokyo`） |
| `OTEL_EXPORTER_OTLP_ENDPOINT`・`OTEL_EXPORTER_OTLP_HEADERS` | skorimako へログ・トレース・メトリクスを送る |
| `RATE_LIMIT_AUTH`・`RATE_LIMIT_PUBLIC` | IP ごとの1分あたりの回数の上限（0 なら制限しない） |
| `TRUSTED_PROXIES` | リバースプロキシの IP か CIDR（カンマ区切り）。ここから来た要求だけ `X-Forwarded-For` を信じる |
| `LOG_FORMAT`（`text`・`json`）・`LOG_LEVEL` | 標準出力のログ |
| `NODE_ID` | ノードの名前（ログに出る。省略するとホスト名から作る） |
| `DEV_LOGIN` | `true` で開発用のログイン（名前だけ）。`PUBLIC_URL` が localhost のときだけ使える。このときは 127.0.0.1 だけで待ち受ける |

## API

- **API キー**: 個人設定で発行する（`sweka_…`。スコープは read・write）。あなたの権限で使う。
- **デプロイトークン**: プロジェクトの設定で発行する（`sweka_dt_…`）。そのプロジェクトの配布・環境の削除・入口の通過だけができる。
- どちらも `Authorization: Bearer <キー>` で送る（入口では `X-Sweka-Token: <キー>`）。

| API | 内容 |
|---|---|
| `GET /api/projects`・`POST /api/projects` | プロジェクトの一覧・作成（作成はシステム管理者） |
| `GET`・`PATCH`・`DELETE /api/projects/{p}` | プロジェクトの情報・リポジトリの変更・削除（削除は `?confirm={p}` が要り、環境が残っていれば断る） |
| `GET`・`PUT /api/projects/{p}/admins` | プロジェクトの管理者 |
| `GET`・`POST /api/projects/{p}/tokens`・`DELETE …/tokens/{ID}` | デプロイトークンの一覧・発行（画面のセッションからだけ）・失効 |
| `POST`・`DELETE /api/projects/{p}/hook-secret` | Webhook の秘密の作り直し（このときだけ見せる）・削除 |
| `GET /api/projects/{p}/audit` | プロジェクトの監査ログ |
| `GET /api/envs`・`GET /api/projects/{p}/envs` | 環境の一覧 |
| `PUT /api/projects/{p}/envs/{環境}?sha=&ref=&reset=&wait=` | 配布物（tar.gz）を受け取り、作る・入れ替える。準備ができたら 200、失敗は 422（どちらも環境とログの末尾）、`wait=false` なら 202 |
| `GET`・`DELETE /api/projects/{p}/envs/{環境}` | 環境の状態・削除 |
| `GET /api/projects/{p}/envs/{環境}/logs?lines=` | アプリのログの末尾（人だけ） |
| `POST /api/projects/{p}/envs/{環境}/sql` | 環境の DB に読み取り専用で SQL を流す（`{"sql": …, "maxRows": …}`。人だけ。psql のコマンド〈`\` で始まるもの〉は不可） |
| `GET /api/projects/{p}/releases`・`GET …/releases/{番号}` | リリースの一覧・1 つ |
| `PUT /api/projects/{p}/releases?sha=&ref=&note=` | 配布物（tar.gz）をリリースにする。新しく作れば 201、同じ中身があれば 200 |
| `POST /api/projects/{p}/envs/{環境}/release` | プレビュー環境の今の配布物をリリースにする |
| `GET`・`POST /api/projects/{p}/targets`・`PATCH`・`DELETE …/targets/{配置先}` | 配置先の一覧・作成・変更・削除（管理者） |
| `POST …/targets/{配置先}/nodes`・`POST …/nodes/{ノード}/token`・`DELETE …/nodes/{ノード}` | ノードを足す・agent のトークンを作り直す（画面のセッションからだけ）・外す |
| `GET`・`POST /api/projects/{p}/deployments` | デプロイの一覧（`?target=&active=true`）・依頼（`{"release": 12, "target": "staging", "note": …}`） |
| `GET /api/projects/{p}/deployments/{番号}` | デプロイの状態とノードごとの進み具合 |
| `POST …/deployments/{番号}/approve` | 承認（画面のセッションからだけ。プロジェクトの管理者） |
| `GET /api/deployments/pending` | すべてのプロジェクトの承認待ち（人だけ。`canApprove` で承認できるかが分かる） |
| `POST /api/deployments/approve` | まとめて承認（`{"items": [{"project": "skea", "number": 12}, …]}`、100 件まで。画面のセッションからだけ。結果は 1 件ずつ `ok`・`message`） |
| `POST …/deployments/{番号}/cancel` | 取り消し（実行中なら、いま置いているノードのあとを飛ばす） |
| `POST /api/agent/poll`・`POST /api/agent/report`・`GET /api/agent/releases/{ID}` | agent 用（`Authorization: Bearer sweka_ag_…`） |
| `POST /api/hooks/git/{p}` | spiwakawaka・GitHub・Forgejo・Gitea の Webhook（`X-Hub-Signature-256`。本文は JSON か、GitHub の form〈`payload=`〉）。プルリクエストを閉じたら `pr-<番号>` を消す。前の URL の `/api/hooks/spiwakawaka/{p}` も受ける |
| `POST /mcp` | MCP（`list_envs`・`get_env`・`env_logs`・`env_sql`・`delete_env`・`list_releases`・`list_deployments`・`get_deployment`・`request_deploy`） |

```bash
claude mcp add --transport http sweka https://sweka.example.com/mcp --header "Authorization: Bearer sweka_..."
```

## 安全のための決まり

- 配布物は、通常のファイルとディレクトリだけを受け付けます（絶対パス・`..`・リンクは断る）。展開した中身の大きさと項目（ディレクトリを含む）の数に上限があります。
- アプリのコンテナは、配布物を読み込み専用で載せ、`--cap-drop all`・`no-new-privileges`・メモリの上限付きで動かします。環境変数はファイル（0600）で渡し、コマンドラインに出しません。
- pod のポートは `PODMAN_ADDR`（既定 127.0.0.1）にだけ出し、入口だけがつなぎます。入口は sweka のログインかトークンを確かめ、`X-Sweka-Token` と sweka の Cookie をアプリに渡さず、
  アプリがそれらの Cookie を置く `Set-Cookie` も捨てます。
- 入口のログインは、sweka 本体で一度だけ使えるコード（2 分・ホストに結び付ける）を作り、環境のホストで、そのホストだけに効く Cookie（https では `__Host-sweka_gw`）に替えます。
  ほかの環境のアプリが親ドメインに同じ名前の Cookie を置いても、入口のログインは上書きされません。入口の Cookie の値は、sweka 本体のセッションとしては使えません。
- 入口の Cookie で通す、状態を変える要求と WebSocket は、その環境のページから来たもの（Origin・`Sec-Fetch-Site`）だけを中継します。
- デプロイトークンには、ほかのプロジェクトがあることも見せません。プロジェクトの設定は変えられず、ログ・SQL も見られません。
- `env_sql` は `psql -c` で、読み取り専用のロール（`pg_read_all_data` だけ）・読み取り専用のトランザクション・10 秒・同時接続 3・行数の上限付きで流します（ロールの既定値でも掛ける）。
  psql のコマンド（`\!`・`\c` など）は使えません。
- Webhook は秘密で署名を確かめ、プロジェクトのリポジトリと違う送り元は断ります。
- デプロイトークン・API キー・agent のトークンは DB にハッシュだけを置き、発行した直後に一度だけ見せます。
- Cookie のセッションで状態を変える要求は、画面が付ける `X-Sweka` ヘッダーがあり、Origin（なければ Referer）・`Sec-Fetch-Site` が自分のサイトのものだけを受け付けます
  （Cookie だけを持つ curl なども断る）。`Authorization` の付いた要求は Cookie のセッションとしては扱いません。画面には CSP を付け、ほかのサイトへの埋め込みは許しません。
- 環境のアプリに渡す S3 の鍵は、`PREVIEW_S3_ACCESS_KEY` を設定すれば、その環境のバケットだけに効きます（バケットのポリシーで許す。リリースのバケットやほかの環境のバケットには届かず、ポリシーの変更・バケットの削除もできない）。
- 環境のアプリからの外向きの通信は制限していません。環境には本番の秘密を渡さないでください。
- デプロイの承認は、画面のセッションからプロジェクトの管理者だけができます。API キー・デプロイトークン・MCP では承認できません。
- agent のトークンは 1 つのノードにだけ効き、そのノードに置くべきリリースしか取り出せません。agent は配布物の大きさと SHA-256 を確かめてから展開し、
  トークンを `RESTART_CMD` に渡しません。
- sweka はノードに秘密を渡しません（配布物と指示だけ）。本番の秘密は配置先の機械に置きます。
