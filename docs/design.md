# sweka の設計

sweka は、sbirds シリーズのサービスを、ブランチ・プルリクエストごとの使い捨ての環境（プレビュー）で動かすサービスです。
push した版を、本番と同じ配布物（`scripts/dist.sh` の `dist/`）のまま、DB・S3 付きで立ち上げ、URL を返します。
確かめた配布物は「リリース」にして、ステージング・本番などの「配置先」へ同じものを置けます（デプロイの窓口。13 章）。
人は画面で、CI と AI エージェント（MCP のクライアント）は API と MCP で使います。兄弟プロジェクトと同じ技術・同じ運用方針で作ります。

## 1. 要件サマリ

| 区分 | 内容 |
|---|---|
| テナント | シングルテナント |
| 認証 | 人は sruru（OIDC）でログイン。API・MCP は、人の API キー（`sweka_…`）か、プロジェクトごとのデプロイトークン（`sweka_dt_…`. CI 用. 範囲付き） |
| 前提 | 信頼できる開発者のチームのためのもの。ログインした人はだれでも、すべての環境を開き、ログと DB（読み取り専用）を見られる。環境には開発と同じ扱いの値だけを置く |
| プロジェクト | 1 つのサービス（リポジトリ）。動かし方の記述（`.sbirds/deploy.yml`）と、spiwakawaka の Webhook の秘密を持つ |
| 環境 | プロジェクトの中の名前（`pr-12`・`main` など）ごとに 1 つ。配布物を受け取るたびに入れ替える |
| 中身 | podman の pod 1 つ: アプリ（JRE のイメージに配布物を読み込み専用で載せる。`command`・`image` で JVM でないアプリも）＋ 使い捨ての PostgreSQL。S3 は共用の ScalaS3 に環境ごとのバケット |
| 入口 | `https://<環境>--<プロジェクト>.<PREVIEW_DOMAIN>/` を sweka が受けて、環境へ中継する。sruru でログインした人か、トークンを持つものだけ通す |
| 後始末 | プルリクエストを閉じたら（spiwakawaka・GitHub・Forgejo・Gitea の Webhook）消す。決めた日数、配布物も利用も無ければ消す |
| デプロイの窓口 | リリース（配布物と deploy.yml の組）を配置先（ステージング・本番）へ置く。配置先の機械の agent が取りに来て 1 台ずつ入れ替える。承認・2 人の目・切り戻し（13 章） |
| 対象外 | 止めておいて起こす、複数のサービスをまとめた環境、画面の見た目の差分 |

## 2. 動かし方の記述（`.sbirds/deploy.yml`）

各リポジトリに置きます。プレビューで使い、デプロイの窓口（本番・ステージング。13 章）でも同じものを使います。

```yaml
main: skea.app.Main           # 起動するクラス（java -cp 'lib/*' <main>）
port: 8090                    # アプリが待ち受けるポート（HTTP_PORT として渡す）
health: /healthz              # 準備ができたかを確かめるパス
static: true                  # dist/static を STATIC_DIR として渡す
memory: 768                   # アプリの上限（MB。既定 768）
env:                          # すべての環境に共通の値
  RATE_LIMIT_AUTH: "1000"
preview:
  postgres: true              # 使い捨ての PostgreSQL を付ける（DATABASE_URL・DATABASE_USER・DATABASE_PASSWORD）
  s3: true                    # 共用の S3 にバケットを作る（S3_ENDPOINT・S3_BUCKET・S3_ACCESS_KEY・S3_SECRET_KEY）
  env:
    DEV_LOGIN: "true"
    APP_SECRET: ${random}     # 環境ごとの乱数
```

- 値の中で使える置き換え: `${public_url}`（環境の URL）・`${random}`（環境を作るときの乱数。入れ替えても変えない）・`${env}`（環境の名前）。
- `PUBLIC_URL`・`HTTP_PORT`・`DEPLOY_ENV=preview`（と `STATIC_DIR`）は sweka が必ず渡す。`DEPLOY_ENV=preview` があると、sbirds-lib を使うサービスは公開 URL が手元でなくても `DEV_LOGIN=true` を使える（入口で sweka のログインを通った人しか届かないため）。
- 記述は配布物と一緒に受け取る（配布物の `.sbirds/deploy.yml`）。ブランチごとに違ってよい。
- JVM でないアプリは `main` の代わりに `command`（引数の並び）と `image` を書く。`command` なら `lib/` は要らない。
  `image` は、sweka の `APP_IMAGE` と `APP_IMAGES`（既定 `docker.io/library/`。末尾が `/` なら頭が一致するもの）に合うものだけを使う
  （どこのイメージでも引けると、知らないレジストリから中身を取り込むため）。名前はレジストリから書く（短い名前は podman の設定次第で引き先が変わる）。

## 3. 流れ

```
CI（spiwakawaka）・手元   sweka/tools/preview.sh
   │  dist.sh で配布物を作り、tar.gz にして PUT /api/projects/<p>/envs/<環境>?sha=<コミット>
   ▼
sweka  受け取る → 展開（/var/lib/sweka/envs/<id>/<版>）→ pod を作る・アプリを入れ替える → health を待つ
   │  返す: URL・状態（ready / failed）・起動のログの末尾
   ▼
CI   scripts/smoke.sh <URL>（入口のトークンは .curlrc で付ける）→ コミットの状態
```

- 同じ環境への配布は順に処理する（環境ごとのロック）。新しい配布が来たら、待っている古い配布は捨てる。
- アプリの入れ替えでは DB を残す（Flyway が続きを適用する）。`?reset=true` なら DB とバケットも作り直す。
- 失敗（起動しない・health が通らない）は環境の状態を `failed` にし、ログの末尾を返す。前の版は残さない（プレビューなので）。

## 4. 環境の中身（podman）

| もの | 内容 |
|---|---|
| pod | `sweka-<環境の ID>`。pod の中の中継のポート（65080）を `127.0.0.1:<空きポート（20000〜29999）>` に出す（入口だけがつなぐ） |
| 中継 | イメージ `RELAY_IMAGE`（既定 `docker.io/library/busybox:1.37`）。`tcpsvd` で 65080 を受けて、入口だけが知る値（`X-Sweka-Relay`）を確かめ、アプリのポート（`127.0.0.1:<port>`）へつなぐ |
| アプリ | イメージ `APP_IMAGE`（既定 `docker.io/library/eclipse-temurin:25-jre`）。配布物を `/app` に読み込み専用で載せ、`java -XX:MaxRAMPercentage=60 --sun-misc-unsafe-memory-access=allow -cp '/app/lib/*' <main>`。`command` なら、`image`（無ければ `APP_IMAGE`）でそのコマンドを動かす。メモリの上限は `memory`。`PREVIEW_CA_FILE` があれば、その CA を JDK の既定の信頼に足した truststore を `/etc/sweka-trust` に読むだけで載せ、`-Djavax.net.ssl.trustStore` で渡す（内部の CA の https の S3 などを確かめられる。ほかの機械の podman ならボリューム `sweka-trust-<中身の印>` で渡す） |
| PostgreSQL | イメージ `PG_IMAGE`（既定 `docker.io/groonga/pgroonga:4.1.0-alpine-17-slim`。PGroonga を使うサービスがあるため）。pod の中の `localhost:5432`。データはボリューム `sweka-<ID>-pg`。上限 256MB |
| S3 | 共用の ScalaS3（`S3_ENDPOINT`）にバケット `pv-<環境の ID（- を除いた 32 文字）>` を作る。アプリには pod の中から見えるアドレス（`S3_PUBLIC_ENDPOINT`）と、環境用の鍵（`PREVIEW_S3_ACCESS_KEY`. バケットのポリシーでそのバケットだけを許す. 無ければ配布を断る）を渡す |

- podman は CLI で操作する（`PODMAN` の既定は `podman`）。ほかの機械に置くときは `--connection` で向け先を変え、`PODMAN_REMOTE=true` にする（13 章）。
- 同時に動かす環境の数に上限（`MAX_ENVS`・プロジェクトごとの `MAX_ENVS_PER_PROJECT`）を設け、超えたら断る。
- 環境のアプリからの外向きの通信は、ホストのファイアウォールで絞る（README の「プレビューの外向きの通信」）。sweka は配布の前に、
  環境と同じネットワークのコンテナから `PREVIEW_EGRESS_PROBE`（既定は sweka の DB）へ届かないことを確かめ、届くなら `SWEKA-3013` で断る（`PREVIEW_EGRESS=open` で外す）。

## 5. 入口

- `PREVIEW_DOMAIN` 配下のホスト名（`<環境>--<プロジェクト>.<PREVIEW_DOMAIN>`）への要求を、その環境のポートへ中継する（WebSocket も）。
- 通すのは次のどちらか:
  - sruru でログインした人（入口の Cookie。環境のホストごとに発行する。ログインは sweka 本体の画面で行う）
  - `X-Sweka-Token` に API キー・範囲に preview があるデプロイトークン・入口だけのトークン（30 分・1 つの環境）を付けた要求（CI の smoke・MCP のクライアント用）。このヘッダーは中継しない
- 入口の Cookie と sweka 本体のセッションの Cookie は中継せず、アプリの応答がそれらを置く `Set-Cookie` も捨てる。環境の中のアプリの Cookie・`Authorization` はそのまま通す。
- 環境の中では `DEV_LOGIN` を使ってよい（入口で利用者を確かめているため）。

## 6. 権限

| 役割 | できること |
|---|---|
| だれでも（ログインした人） | プロジェクト・環境の一覧、環境を開く、ログを見る、環境の DB に読み取り専用で SQL を流す（write の API キー・MCP も） |
| プロジェクトの管理者 | 環境を作る・入れ替える・作り直す・消す、デプロイトークン、Webhook の秘密 |
| システム管理者（`ADMIN_GROUPS`） | プロジェクトの作成・削除、すべてのプロジェクトの管理 |

- 利用者の候補（`GET /api/users?q=`）には、IdP が sruru なら、まだ一度も sweka にログインしていない人も出る（探すときに sruru の利用者を先に登録する）。
- デプロイトークンは 1 つのプロジェクトに属し、範囲（`preview`・`release`・`deploy`・`deploy:<配置先>`）と、扱える環境の名前の頭を持つ（README の「デプロイトークンの範囲」）。
- 人の API キーはスコープ（read・write）と本人の権限の両方を満たすときだけ使える。

## 7. API

API の一覧は README の「API」を正とする。ここでは決まりだけを書く（12 章）。

## 8. MCP（AI エージェント用）

| ツール | 内容 |
|---|---|
| `list_envs` | プロジェクトと環境の一覧（状態・URL・版） |
| `get_env` | 1 つの環境の状態 |
| `env_logs` | アプリのログの末尾 |
| `env_sql` | 環境の DB に読み取り専用のロールで SQL を流す（文は 1 つ・行数の上限つき。DB に負荷を掛けうるので readOnly とは示さない） |
| `delete_env` | 環境を消す |
| `list_releases` | リリースの一覧 |
| `list_deployments` | デプロイの一覧（配置先・動いているものだけで絞れる） |
| `get_deployment` | デプロイの状態とノードごとの進み具合 |
| `request_deploy` | リリースを配置先へ置くよう依頼する（承認が要る配置先は承認待ちになる。承認のツールは作らない） |

配布は MCP ではなく `tools/preview.sh`（手元で dist を作って PUT する）で行う。

## 9. 後始末

- Webhook でプルリクエストが閉じた（マージを含む）ら、その環境を消す。
- `IDLE_DAYS`（既定 7）日、配布も入口の利用も無い環境を消す（`main` などの名前も同じ）。
- 起動時と定期的に、DB に無い pod・ボリューム・展開したファイルを消す（sweka が落ちた跡の片付け）。

## 10. モジュール

兄弟と同じ構成です（`modules/{shared,core,db,api,app,web}`）。ほかに配置先の機械で動かす `agent` があります。

| モジュール | 中身 |
|---|---|
| `core` | モデル、`deploy.yml` の読み込みと置き換え、名前の確認、配布物の展開と確認（`Archive`）、デプロイの進め方（`Rollout`。純粋な関数）、エラーコード |
| `db` | ユーザー・セッション・API キー、プロジェクト・環境・デプロイトークン、リリース・配置先・ノード・デプロイ（`DeployStore`） |
| `api` | Routes（認証・ユーザー・プロジェクト・環境・Webhook・デプロイ・agent・MCP）、環境の操作（`EnvService`）、podman の操作（`Podman`）、入口（`Gateway`）、リリース（`ReleaseService`）、デプロイ（`DeployService`）、stui への通知（`Notifier`） |
| `agent` | 配置先の機械の agent（`sweka.agent.Main`）。cats-effect を使わず、JDK の HttpClient と `core` だけで動く |
| `web` | 画面（プロジェクトと環境の一覧・環境の詳細とログ・デプロイ・プロジェクトの設定・個人設定） |

## 11. 設定（環境変数）

兄弟と共通のもの（`DATABASE_*`・`PUBLIC_URL`・`OIDC_*`・`ADMIN_GROUPS`・`DEV_LOGIN` など）のほかに、環境（`PREVIEW_*`・`WORK_DIR`・`PODMAN*`・
`*_IMAGE`・`MAX_ENVS`・`IDLE_DAYS`・`MAX_DIST_MB`・`HEALTH_TIMEOUT`）、共用の S3（`S3_*`）、リリース（`RELEASE_*`）、通知の宛先（`OUTBOUND_*`）の設定がある。
一覧と既定値は README の「環境変数」にまとめる。

## 12. 詳しい決まり

### 環境の中身

- **中継のコンテナ**: 開発用のログイン（`DEV_LOGIN=true`）のアプリは 127.0.0.1 だけで待ち受けるため、pod の外に出したポートからは直接届かない。
  pod に中継のコンテナ（busybox の `tcpsvd` と、1 本ごとに動くシェル〈`Relay.scala`〉）を置き、pod の外にはその 65080 番だけを出す。
- **中継の確かめ**: 中継は、要求行とヘッダーを空行まで読み（合わせて 20 秒・200 行まで）、`X-Sweka-Relay` の値の SHA-256 を、環境変数のファイルで渡した値
  （`env.relay_secret_enc` の乱数の SHA-256）と比べる。合わなければ 403 を返して切る。合えばそのヘッダーを外して読んだ頭を付け直し、残りを `nc` でアプリへ流す。
  乱数は配布のときに無ければ作る（古い版で作った環境もここで作る）。入口・health は乱数を付け、`Connection: close` でつなぎを使い回さない
  （中継は 1 本の最初の要求だけを確かめるため）。乱数の無い環境（古い版の中継）には付けない。
  ハッシュどうしを比べるので、比べる時間から値は分からない。値はアプリ・ログ・コマンドラインに出さない。
  そのため `deploy.yml` の `port` に 65080 は使えない（`postgres: true` なら 5432 も使えない）。
- **アプリの起動**: `--env-file`（0600 のファイル）で環境変数を渡し、配布物は `-v <展開先>:/app:ro`。`--cap-drop all`・`no-new-privileges`・`--read-only`（`/tmp` は tmpfs）・
  `--user`（`PREVIEW_APP_USER`）・`--memory`・`--cpus`・`--pids-limit`・ログは 10MB で切り替え。PostgreSQL にも `--pids-limit`・`--cpus` を掛ける。
  podman には引数を 1 つずつ渡し（シェルを通さない）、`deploy.yml` の値は名前・形を確かめてから使う（`main` はクラスの名前、環境変数の名前は英数字と `_`、値に改行は不可）。
- **PostgreSQL**: ユーザーと DB は `app`。パスワードは環境の乱数から作る（入れ替えても変わらない）。256MB・`shared_buffers=32MB`・`max_connections=40`。
  `pg_isready -h 127.0.0.1` が通るまで待つ。読み取り専用のロール `sweka_ro` を作り、`env_sql` で使う（下の「SQL」）。
- **health**: `health` が 2xx・3xx を返したら準備ができたとする。アプリのコンテナが止まったら、待たずに失敗にする。
- **版**: `<時刻>-<コミットの先頭 12 文字>`。展開先は `WORK_DIR/envs/<環境の ID>/<版>`。準備ができたら古い版を消す。
- **環境の数**: `MAX_ENVS`・`MAX_ENVS_PER_PROJECT` を超える新しい環境は 409 で断る（入れ替えは数えない）。数えて作るまでを DB の advisory lock の中で行う（同時の作成で上限を超えない）。
- **ポート**: 20000〜29999 から、ほかの環境が使っていないものを選ぶ（DB の一意制約で重ならないようにする。重なったら選び直す）。
- **失敗した版**: 準備ができなかった版の展開先・ボリュームは消す（前の版は残す）。podman の誤りの詳細はログ（`SWEKA-3005`）にだけ出し、画面には要約を出す。

### 配布物の展開

- 通常のファイルとディレクトリだけを受け付ける（絶対パス・`..`・`.`・シンボリックリンク・ハードリンクは断る。デバイスなどは無視する）。
- 展開した中身は配布物の上限（`MAX_DIST_MB`）の 4 倍まで、項目（ディレクトリを含む）は 50,000 個まで。
- 展開先は毎回新しいディレクトリにし、展開したあとで `.sbirds/deploy.yml` と `lib/` を確かめる。agent も同じ決まりで展開する。

### SQL（`env_sql`）

- 環境の PostgreSQL のコンテナの中で、`psql -c <SQL>` を読み取り専用のロール `sweka_ro`（`pg_read_all_data` だけ）で動かす。
  SQL を標準入力で渡すと psql のコマンド（`\!`・`\c` など）が効いてしまうため、`-c` の 1 つの文字列にし、`\` で始まるものは断る。
- 読み取り専用のトランザクション・`statement_timeout=10s`・アイドルのトランザクションは 10 秒で切る、をロールの既定値と接続の設定の両方で掛ける。
  ロールの同時接続は 3 まで。一時テーブルは作れない。結果は CSV で、行数（既定 100・最大 1000）と 1MB の上限付き。
- 文は 1 つだけ（文字列・識別子・コメント・ドル記号の引用の外の `;` で区切ったものを数える）。`set statement_timeout = 0; …` で設定を外させないため。
  クライアントが切れたら問い合わせを止める（`client_connection_check_interval`）。

### 配布の API

- 準備ができたら 200、失敗したら 422（Unprocessable Content）。どちらも環境（状態・理由）とアプリのログの末尾を返す。`?wait=false` なら 202。
- 名前・`deploy.yml`・配布物の誤りも、環境を `failed` にして理由を残す（画面で理由が見えるように）。
- 同じ環境への配布は順に処理する（環境ごとの札）。待っている間に新しい配布が来たら、古い配布は `SWEKA-3008`（409）で捨てる。
  ロックは 1 つの sweka の中だけに効く（sweka は 1 ノードで動かす）。
- sweka が配布の途中で落ちたら、起動時に `deploying` の環境を `failed` にする。

### 入口

- 入口のログイン: 環境のホストに Cookie が無いまま開くと、`PUBLIC_URL/auth/gateway?to=<元の URL>` へ送る。sweka は `to` が環境の URL
  （scheme・ポートも一致）であることと本体のセッションを確かめて、一度だけ使えるコード（2 分・環境のホストに結び付ける）を作り、
  `<環境>/__sweka/login?code=…&to=…` に戻す。環境のホストはコードを入口のセッションに替えて Cookie を付ける（12 時間）。
- 入口の Cookie は環境のホストだけに効く（`Domain` を付けない。https では `__Host-sweka_gw`、開発の http では `sweka_gw`）。
  同じ `PREVIEW_DOMAIN` のほかの環境のアプリ（プルリクエストのコード）が、親ドメインに同じ名前の Cookie を置いて、入口のログインを上書き・固定できないようにするため。
  同じ名前の Cookie が複数届いたら、確かめられたものを使う。
- 入口のセッションは本体のセッションと同じ表に、別の名前空間のハッシュで置く。入口の Cookie の値を sweka 本体のセッションとしては使えない。
- 入口の Cookie で通す要求のうち、状態を変えるもの（GET・HEAD・OPTIONS 以外）と WebSocket は、Origin（なければ Referer）・`Sec-Fetch-Site` が
  その環境のものでなければ断る（`SWEKA-4008`）。ほかの環境は同じサイトなので `SameSite=Lax` の Cookie が付いてしまうため（CSRF・WebSocket の乗っ取り）。
- ページの遷移（`Accept: text/html` の GET）でなければ、ログインへ送らずに 401 を返す。
- 通すかの判定: 人（セッション・API キー）はどの環境も通す。デプロイトークンは自分のプロジェクトの、範囲に preview があり名前の頭が合う環境だけ。入口だけのトークンはその 1 つの環境だけ（ほかは 403）。
- 環境の引き当て（3 秒）と入口のセッション（10 秒）は、短い間だけ覚えて DB への問い合わせを減らす（消した環境・ログアウトはその間だけ遅れて効く）。
- 本体でログアウトすると、その人の入口のセッションもすべて消す。
- 中継するときは、元の Host を保ち、`X-Forwarded-For`・`X-Forwarded-Proto`・`X-Forwarded-Host` を付け直す（`Forwarded` は渡さない。
  届いた `X-Forwarded-For` は `TRUSTED_PROXIES` から来たときだけ引き継ぐ）。
  hop-by-hop のヘッダー・`X-Sweka-Token`・`X-Sweka-Relay`・sweka の Cookie は渡さない。WebSocket も中継する（サブプロトコルの交渉は扱わない）。
- 環境が `ready` でなければ 503。

### 権限

- デプロイトークンは、範囲の中のことだけ（範囲の外は `SWEKA-1025`）。プロジェクトの設定・ログ・SQL は扱えない（設定の API はトークンを人の認証として受け付けないので 401）。
  ほかのプロジェクトを指定したときは 404 にして、プロジェクトがあることも見せない。
- デプロイトークンと Webhook の秘密は、画面のセッションからだけ発行・作り直しができる（漏れた API キーで作らせない）。
- read スコープだけの API キーでは、配布・削除・設定の変更はできない。
- `Authorization` の付いた要求は、Cookie のセッションとしては扱わない（人の API キーでなければ未ログイン）。
- Cookie のセッションで状態を変える要求は、画面が付ける `X-Sweka` ヘッダーがあり、Origin（なければ Referer）・`Sec-Fetch-Site` が自分のサイトのものだけを受け付ける
  （`SWEKA-1020`）。Origin を付けない curl などで、盗まれた Cookie だけを使って承認などをさせないため。
- 承認の設定を弱める変更（承認・2 人の目を外す）・配置先の削除・プロジェクトの管理者とシステム管理者の付け外しは、画面のセッションからだけ（`SWEKA-1022`）、
  かつログインから 15 分以内（`SWEKA-1026`。画面はログインし直すかを尋ねる）。漏れた API キーや、離席中の画面から承認の守りを外させないため。
- 秘密の値（Webhook の秘密 `project.hook_secret_enc`・stui の受信 Webhook の URL `deploy_target.stui_hook_enc`・環境の乱数 `env.secret_enc`）は、
  sbirds-lib の `SecretBox`（v2. 鍵は `APP_SECRET`、前の鍵は `APP_SECRET_PREVIOUS`）でストアが暗号化して持ち、表・列・行の ID を文脈（AAD）にする
  （ほかの行に写した暗号文は開けない. `sweka.db.Secrets`）。stui の受信 Webhook の URL は `https://ホスト/…末尾 4 文字` に伏せて返し、
  伏せたまま保存されたら今の URL のままにする。起動のときに 1 台だけが、平文の値を暗号化して移し、前の形式・前の鍵の値を書き直す（lib の `SecretRewrap`. 列は `StoredSecrets`）。
- https では本体のセッションの Cookie を `__Host-sweka_session`、ログインの途中の Cookie を `__Host-sweka_login_state` にする（環境のアプリが親ドメインに置く Cookie で上書きさせない）。

### 後始末

- Webhook の削除は、受け付けたら 202 を返して裏で消す（spiwakawaka を待たせない）。
- 起動時に、DB に無い pod・ボリューム・展開したファイル・`pv-` のバケットを消す。10 分ごとに、`IDLE_DAYS` 日使われない環境を消す。

- 1 時間ごとに、DB に無い pod・ボリューム（`sweka=1` の印があるものだけ）・使われていないイメージを片付ける。期限の切れたトークンも消す。

### 対応していないこと

- 外向きの通信を sweka 自身が絞ること（ホストのファイアウォールに任せ、sweka は絞られていることを確かめるだけ）。
- 複数のノードで動かすこと（環境ごとのロックは 1 つの sweka の中だけ）。
- WebSocket のサブプロトコル。

## 13. デプロイの窓口（ステージング・本番）

プレビューで確かめたものと同じ配布物を、ステージング・本番へ置く仕組みです。sweka は記録・承認・指示だけを行い、
本番の秘密や機械への権限は持ちません。配置先の機械では agent が sweka に問い合わせ、自分で取りに来て入れ替えます（プル型）。

### 言葉

| 言葉 | 内容 |
|---|---|
| リリース | 配布物（`dist/` の中身と `.sbirds/deploy.yml` の tar.gz）1 つ。プロジェクトごとに番号（`r12`）。中身の SHA-256・コミット・ブランチ・元のプレビュー環境・メモを持つ |
| 配置先 | `staging`・`production` など。承認が要るか・2 人の目か・stui の受信 Webhook の URL・ノードの一覧を持つ |
| ノード | 配置先の機械 1 台。agent のトークン（`sweka_ag_…`）・今の版・最後に見えた時刻・agent の版を持つ |
| デプロイ | 「リリースを配置先へ置く」依頼 1 つ。プロジェクトごとに番号（`#7`）。状態とノードごとの進み具合（ステップ）を持つ |

### 流れ

```
プレビュー環境 ──「この版をリリースにする」──┐
CI（main）── tools/release.sh（PUT …/releases）─┴─▶ リリース（共用の S3 の RELEASE_BUCKET）
                                                         │ 依頼（画面・API・MCP・release.sh --target）
                                                         ▼
                                       デプロイ: 承認待ち ─(管理者が画面で承認)─▶ 承認済み ─▶ 実行中 ─▶ 成功
                                                                                              ├▶ 失敗
                                                                                              └▶ 切り戻し済み
                                       （承認待ち・承認済み・実行中から 取り消し）
ノードの agent ── POST /api/agent/poll ──▶ 置く・戻す指示 ── GET /api/agent/releases/<ID> ──▶ 入れ替え ── POST /api/agent/report
```

### リリース

- `PUT /api/projects/<p>/releases`（デプロイトークン・write の API キー・管理者のセッション）か、プレビュー環境の今の配布物から作る（`POST …/envs/<環境>/release`）。
  プレビュー環境は、準備ができた版の tar.gz を `WORK_DIR/envs/<ID>/<版>.tar.gz` に残しておき、それをそのままリリースにする（作り直さない）。
- 受け取ったら、プレビューと同じ決まりで展開して確かめ（パス・リンク・大きさ・`deploy.yml`・`lib/`）、SHA-256 を計算する。
  同じプロジェクトに同じ SHA-256 のリリースがあれば、それを返す（200。新しく作れば 201）。
- 置き場所は共用の S3 の `RELEASE_BUCKET`（`<プロジェクトの ID>/<リリースの ID>.tar.gz`）。プロジェクトごとに新しい `RELEASE_KEEP` 個を残し、
  それより古く、どのノードでも使っておらず、動いているデプロイにも関わらないものは、10 分ごとに S3 から消す（記録は `purged_at` を付けて残す）。

### 配置先とノード

- 配置先の名前はノードの名前と同じ決まり（英小文字・数字・ハイフン）。`production` は作るときに既定で「承認が要る」にする。
- 「2 人の目」は承認が要る配置先だけに効き、依頼した本人の承認を断る（`SWEKA-7022`）。デプロイトークンでの依頼は、トークンを発行した人の依頼とみなす。
- ノードの agent のトークンは画面のセッションからだけ発行・作り直しができ、作ったときに一度だけ見せる（DB にはハッシュだけ）。
- stui の受信 Webhook の URL は、stui の形（`/api/hooks/…`）だけを受け付け、画面と API にはホスト名だけを見せる。
  承認待ち・開始・成功・失敗・切り戻し・取り消しを知らせる（裏で送り、失敗してもデプロイは止めない。`SWEKA-9008` をログに出す）。

### デプロイ

- 状態: `pending`（承認待ち）→ `approved`（承認済み）→ `running`（実行中）→ `succeeded`（成功）・`failed`（失敗）・`rolled_back`（切り戻し済み）・`cancelled`（取り消し）。
  承認が要らない配置先では、依頼するとすぐ `approved` になる。
- 1 つの配置先で動くデプロイは 1 つだけ（DB の部分一意索引）。動いているものがあれば、承認済みのものは待つ。
  承認済みで待っているものが複数あれば、新しいものだけを残し、古いものは取り消す（理由「新しいデプロイ（#n）に置き換えたため取り消しました」）。
- 始めるときに、ノードを名前の順に並べたステップを作り、それぞれの今の版を「前の版」として覚える。ノードが無い配置先では成功で終わる。
- ノードには 1 台ずつ置く。agent が成功を報告したら次のノードへ進む。
- 1 台でも失敗したら、残りのノードを飛ばし、置き終えたノードのうち前の版があるものを、逆の順に 1 台ずつ前の版へ戻す。
  すべて戻せたら `rolled_back`、戻せないノードがあれば `failed`（理由はデプロイとステップに残す）。失敗したノード自身は agent が前の版へ戻してから報告する。
- 取り消しは、承認待ち・承認済み・実行中で受け付ける。実行中なら、いま置いているノードはそのまま終わらせ、残りを飛ばす（戻しはしない）。
- 30 秒ごとに（`job_lock` の "deploy" を取ったノードで）承認済みのデプロイを進める。依頼・承認・報告のときにもすぐ進める。

### 権限

| 操作 | だれが |
|---|---|
| リリース・配置先・デプロイを見る | プロジェクトを見られる人・そのプロジェクトのデプロイトークン |
| リリースを作る | プロジェクトの管理者・範囲に `release` があるデプロイトークン・write の API キー（本人が管理者） |
| デプロイを依頼する・取り消す | プロジェクトの管理者・範囲に `deploy`（か `deploy:<その配置先>`）があるデプロイトークン・write の API キー（本人が管理者）・MCP の `request_deploy` |
| 配置先を作る・変える、ノードを外す | プロジェクトの管理者（セッションか write の API キー） |
| 承認を外す・2 人の目を外す・配置先を消す | プロジェクトの管理者（画面のセッションで、直近 15 分にログインした人だけ） |
| ノードを足す・agent のトークンを作り直す | プロジェクトの管理者（画面のセッションからだけ） |
| 承認 | プロジェクトの管理者（画面のセッションからだけ。CSRF の確かめ付き。API キー・デプロイトークン・MCP では `SWEKA-7023`） |
| agent の API | そのノードのトークンだけ。置くよう指示されたリリース（と戻す先の版）しか取り出せない（`SWEKA-8003`） |

### agent

- 設定は環境変数だけ（`SWEKA_URL`・`SWEKA_AGENT_TOKEN`・`APP_DIR`・`RESTART_CMD`・`HEALTH_URL`・`POLL_INTERVAL` など。README を参照）。秘密は扱わない。
- `POLL_INTERVAL` ごとに `POST /api/agent/poll`（今の版・agent の版）を送る。sweka は最後に見えた時刻（1 分刻み）と今の版を記録し、指示（`none`・`deploy`・`revert`）を返す。
- 置く手順:
  1. 配布物を `APP_DIR/.dl-…` に取り出し、sweka が示す SHA-256 と大きさを確かめる。
  2. `APP_DIR/.tmp-…` に展開して確かめ（sweka と同じ決まり）、`APP_DIR/releases/<リリースの ID>` へ移す。展開済みなら取り出さない。
  3. `APP_DIR/current` のリンクを、一時的なリンクを作ってから原子的に置き換える。
  4. `RESTART_CMD` を `sh -c` で動かし（`APP_DIR`・`SWEKA_RELEASE`・`SWEKA_RELEASE_DIR`・`APP_MAIN`・`APP_PORT` を渡す）、`HEALTH_URL` が 2xx・3xx を返すのを待つ。
  5. 失敗したら、前の版があれば `current` を戻して `RESTART_CMD` を動かし直し、「切り戻した」と報告する。
- 古い版は `KEEP_RELEASES` 個（今の版を含む）だけ残す。
- 配布物は `scripts/dist-agent.sh` で作る（`dist-agent/lib/*.jar`・`dist-agent/sweka-agent`）。jar の名前の決まりは spiwakawaka の runner と同じ
  （外の jar は `sbirds-` を付け、名前が重なれば止める）。

### podman をほかの機械で動かす

- `PODMAN='podman --connection <名前>'` と `PODMAN_REMOTE=true` で、プレビューの pod をほかの機械に置ける。
  このときは展開したディレクトリを載せられないため、確かめた配布物を tar.gz にして、ボリューム `sweka-<ID>-v<版>` に `podman volume import` で読み込み、読み込み専用で載せる。
- `PODMAN_ADDR` は pod のポートを出すアドレスで、入口の中継と health もこのアドレスへつなぐ。pod の中継は入口だけが知る値を確かめるが、
  値は平文の HTTP で流れるので、ループバック以外は `PODMAN_ADDR_EXPOSED=true` を添えたときだけ受け付ける。SSH のトンネルか WireGuard などの閉じた経路の中のアドレスにし、外には出さない。
- `--env-file` は podman のクライアント側で読まれるので、そのまま使える。

### 設計の理由

- 承認は画面からだけにした。漏れた API キー・デプロイトークンや、AI エージェント（MCP）が本番への反映を自分で通せないようにするため。
- agent はプル型にした。sweka から配置先の機械へ入る経路と権限を作らないため。agent のトークンが漏れても、そのノードに置くべきリリースが読めるだけ。
- 同じ配布物を上げていくため、配置先ごとに作り直さない。配置先ごとの違い（DB の接続先・秘密）は、配置先の機械の設定（systemd など）で渡す。
- ノードの順は名前の順にした（並べ替えの設定は持たない）。
- エラーコードは `SWEKA-70xx`（リリース・配置先・デプロイ）、`SWEKA-80xx`（agent）。
