# 開発用の環境変数（source scripts/dev-env.sh）。docker-compose.dev.yml の DB・ScalaS3 を使う
export DATABASE_URL=jdbc:postgresql://localhost:54470/sweka DATABASE_USER=sweka DATABASE_PASSWORD=sweka
export PUBLIC_URL=${PUBLIC_URL:-http://localhost:5209} HTTP_PORT=8132
export DEV_LOGIN=true
# 回数の制限（IP ごとの1分あたり）。Vite の開発サーバー経由ではすべての要求が 127.0.0.1 から来るので、開発中は緩める
export RATE_LIMIT_AUTH=${RATE_LIMIT_AUTH:-300} RATE_LIMIT_PUBLIC=${RATE_LIMIT_PUBLIC:-1000}
# テスト（sbt test）で DB を使うもの
export TEST_DATABASE_URL=jdbc:postgresql://localhost:54470/sweka_test
# 環境の URL は http://<環境>--<プロジェクト>.localhost:8132（*.localhost はブラウザ・curl が 127.0.0.1 に向ける）
export PREVIEW_DOMAIN=${PREVIEW_DOMAIN:-localhost} PREVIEW_SCHEME=http   # 手元でないドメインで確かめるときは PREVIEW_DOMAIN=sweka.test PREVIEW_PORT=8132 など
# 配布物を展開する場所. podman machine（macOS）から見えるよう、ホームの下（target/ は git の管理外）に置く
export WORK_DIR=${WORK_DIR:-$PWD/target/sweka-work}
# 共用の S3（開発は docker-compose.dev.yml の ScalaS3）
export S3_ENDPOINT=http://localhost:3930 S3_ACCESS_KEY=sweka S3_SECRET_KEY=swekaswekaswekasweka
export S3_PUBLIC_ENDPOINT=http://host.containers.internal:3930
# podman machine のメモリ（2GB）に収まるよう、同時に置ける環境を絞る
export MAX_ENVS=${MAX_ENVS:-2}
# 開発では環境用の S3 の鍵を作らず、sweka の鍵を環境に渡す（DEV_LOGIN のときだけ効く）
export PREVIEW_S3_SHARE_KEY=true
# 開発機では外向きの通信を絞らないので、配布の前の確かめを外す（本番は既定の restricted. README の「プレビューの外向きの通信」）
export PREVIEW_EGRESS=${PREVIEW_EGRESS:-open}
