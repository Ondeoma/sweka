#!/usr/bin/env bash
# sbirds のサービスを sweka のプレビュー環境に配る. サービスのリポジトリの直下で実行する.
#
#   SWEKA_URL=https://sweka.example.com SWEKA_TOKEN=sweka_dt_... sweka/tools/preview.sh [環境の名前] [オプション]
#
# 環境の名前を省くと、いまのブランチから作る（feature/Login → feature-login）.
# オプション:
#   --project <名前>  sweka のプロジェクト（既定: SWEKA_PROJECT か、このディレクトリの名前）
#   --deploy <ファイル> deploy.yml（既定: DEPLOY_YML か .sbirds/deploy.yml）
#   --no-build        scripts/dist.sh を実行しない（dist/ をそのまま使う）
#   --reset           環境の DB・バケットを作り直す
#   --no-wait         準備ができるのを待たない
#   --smoke           準備ができたら scripts/smoke.sh <URL> を流す（X-Sweka-Token を .curlrc で付ける）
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
    -h|--help) sed -n '2,14p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    -*) die "知らないオプションです: $1" ;;
    *) env_name=$1 ;;
  esac
  shift
done
check_args "$project"
[ $smoke = 0 ] || [ "$wait" = true ] || die "--smoke は --no-wait と一緒には使えません"

# ブランチから環境の名前を作る（sweka の Rules.envFromBranch と同じ決まり）
branch=$(git_branch)
if [ -z "$env_name" ]; then
  [ -n "$branch" ] || die "ブランチが分からないので、環境の名前を指定してください"
  env_name=$(printf '%s' "$branch" | tr 'A-Z' 'a-z' | sed -E 's/[^a-z0-9]+/-/g; s/^-+//; s/-+$//' | cut -c1-30 | sed -E 's/-+$//')
fi
[[ $env_name =~ ^[a-z0-9]([a-z0-9-]{0,28}[a-z0-9])?$ && $env_name != *--* ]] \
  || die "環境の名前に使えません: '$env_name'（英小文字・数字・-、30 文字まで. -- と末尾の - は不可）"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
pack "$deploy" $build "$work/dist.tar.gz"
echo "preview: $(du -h "$work/dist.tar.gz" | cut -f1) を $project/$env_name に配ります"

query="reset=$reset&wait=$wait"
sha=$(git_sha)
[ -n "$sha" ] && query="$query&sha=$sha"
[ -n "$branch" ] && query="$query&ref=$(urlenc "$branch")"

code=$(api -o "$work/result.json" -w '%{http_code}' -X PUT -H 'Content-Type: application/gzip' -T "$work/dist.tar.gz" \
  "$SWEKA_URL/api/projects/$project/envs/$env_name?$query") || die "sweka に届きませんでした"

result=$work/result.json
case $code in
  200|202)
    url=$(field "$result" "d['env']['url']")
    echo "preview: $(field "$result" "d['env']['status']")  $url"
    ;;
  422)
    echo "preview: 失敗しました: $(field "$result" "d['env']['message']")" >&2
    echo "---- アプリのログの末尾" >&2
    field "$result" "d['logs']" >&2
    exit 1
    ;;
  *)
    die "HTTP $code: $(field "$result" "d.get('message') or d.get('error')")"
    ;;
esac

if [ $smoke = 1 ]; then
  [ -x scripts/smoke.sh ] || die "scripts/smoke.sh がありません"
  # smoke.sh の curl すべてに X-Sweka-Token を付ける（入口を通るため）. ファイルは自分だけが読める場所に置く.
  mkdir -m 700 "$work/curl"
  (umask 077 && printf 'header = "X-Sweka-Token: %s"\n' "$SWEKA_TOKEN" > "$work/curl/.curlrc")
  echo "preview: scripts/smoke.sh $url"
  CURL_HOME="$work/curl" scripts/smoke.sh "$url"
fi
