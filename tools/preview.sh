#!/usr/bin/env bash
# sbirds のサービスを sweka のプレビュー環境に配る. サービスのリポジトリの直下で実行する.
#
#   SWEKA_URL=https://sweka.example.com SWEKA_TOKEN=sweka_dt_... sweka/tools/preview.sh [環境の名前] [オプション]
#
# プルリクエストの CI には、範囲が preview だけ（環境の名前の頭を pr- に絞ったもの）のトークンを置く.
# 配布物を作るコマンド・smoke.sh（リポジトリのコード）には SWEKA_TOKEN を見せない（smoke には入口だけの短命のトークンを渡す）.
# 環境の名前を省くと、いまのブランチから作る（feature/Login → feature-login）.
# オプション:
#   --project <名前>  sweka のプロジェクト（既定: SWEKA_PROJECT か、このディレクトリの名前）
#   --deploy <ファイル> deploy.yml（既定: DEPLOY_YML か .sbirds/deploy.yml）
#   --no-build        配布物を作らない（SWEKA_DIST をそのまま使う）
#   --reset           環境の DB・バケットを作り直す
#   --no-wait         準備ができるのを待たない
#   --smoke           準備ができたら scripts/smoke.sh <URL> を流す（入口だけの短命のトークンを .curlrc で付ける）
# トークンは SWEKA_TOKEN から読み、コマンドラインには出さない（curl には標準入力で渡す）.
set -euo pipefail

PROG=preview
. "$(dirname "$0")/common.sh"

project=${SWEKA_PROJECT:-$(basename "$PWD")}
deploy=${DEPLOY_YML:-.sbirds/deploy.yml}
env_name="" build=1 reset=false wait=true smoke=0
while [ $# -gt 0 ]; do
  case $1 in
    --project) project=$2; shift ;;
    --deploy) deploy=$2; shift ;;
    --no-build) build=0 ;;
    --reset) reset=true ;;
    --no-wait) wait=false ;;
    --smoke) smoke=1 ;;
    -h|--help) sed -n '2,17p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    -*) die "知らないオプションです: $1" ;;
    *) env_name=$1 ;;
  esac
  shift
done
check_args "$project"
[ $smoke = 0 ] || [ "$wait" = true ] || die "--smoke は --no-wait と一緒には使えません"

# ブランチから環境の名前を作る（英小文字にし、ほかの文字の並びを - にして、30 文字まで）
branch=$(git_branch)
if [ -z "$env_name" ]; then
  [ -n "$branch" ] || die "ブランチが分からないので、環境の名前を指定してください"
  env_name=$(printf '%s' "$branch" | tr 'A-Z' 'a-z' | sed -E 's/[^a-z0-9]+/-/g; s/^-+//; s/-+$//' | cut -c1-30 | sed -E 's/-+$//')
fi
check_env "$env_name"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
pack "$deploy" $build "$work/dist.tar.gz"
echo "preview: $(du -h "$work/dist.tar.gz" | cut -f1) を $project/$env_name に配ります"

put_env "$project" "$env_name" "$work/dist.tar.gz" $reset $wait "$work"
[ $smoke = 0 ] || run_smoke "$project" "$env_name" "$env_url" "$work"
