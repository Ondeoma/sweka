#!/usr/bin/env bash
# sbirds のサービスの配布物を、sweka のリリースにする（CI の main 用）. 任意で配置先へデプロイを依頼する.
# --preview を付けると、先にプレビュー環境へ配って動くことを確かめ、その環境の配布物をリリースにする
# （確かめたものと同じ配布物が、そのまま配置先へ置かれる）.
# サービスのリポジトリの直下で実行する.
#
#   SWEKA_URL=https://sweka.example.com SWEKA_TOKEN=sweka_dt_... sweka/tools/release.sh [オプション]
#
# トークンの範囲: release（--preview なら preview も. --target なら deploy か deploy:<配置先> も）. main の CI だけに置く.
# オプション:
#   --project <名前>  sweka のプロジェクト（既定: SWEKA_PROJECT か、このディレクトリの名前）
#   --deploy <ファイル> deploy.yml（既定: DEPLOY_YML か .sbirds/deploy.yml）
#   --no-build        配布物を作らない（SWEKA_DIST をそのまま使う）
#   --note <文>       リリースのメモ
#   --target <名前>   リリースを作ったあと、この配置先へデプロイを依頼する（承認が要る配置先は承認待ちで止まる）
#   --wait            --target のデプロイが終わるまで待ち、成功でなければ 0 以外で終わる
#   --preview <環境>  先にこのプレビュー環境へ配り（DB などは作り直す）、準備ができたらその配布物をリリースにする
#   --smoke           --preview の環境で scripts/smoke.sh <URL> を流し、通ったときだけリリースにする
#   --keep-preview    リリースにしたあとも --preview の環境を残す（既定は消す. 環境の数には上限がある）
# 同じ中身のリリースがあれば、それを使う（作り直さない）. トークンは SWEKA_TOKEN から読み、コマンドラインには出さない.
set -euo pipefail

PROG=release
. "$(dirname "$0")/common.sh"

project=${SWEKA_PROJECT:-$(basename "$PWD")}
deploy=${DEPLOY_YML:-.sbirds/deploy.yml}
build=1 note="" target="" wait=0 preview="" smoke=0 keep=0
while [ $# -gt 0 ]; do
  case $1 in
    --project) project=$2; shift ;;
    --deploy) deploy=$2; shift ;;
    --no-build) build=0 ;;
    --note) note=$2; shift ;;
    --target) target=$2; shift ;;
    --wait) wait=1 ;;
    --preview) preview=$2; shift ;;
    --smoke) smoke=1 ;;
    --keep-preview) keep=1 ;;
    -h|--help) sed -n '2,22p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "知らないオプションです: $1" ;;
  esac
  shift
done
check_args "$project"
[ $wait = 0 ] || [ -n "$target" ] || die "--wait は --target と一緒に使ってください"
[ -n "$preview" ] || [ $smoke = 0 ] || die "--smoke は --preview と一緒に使ってください"
[ -z "$preview" ] || check_env "$preview"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
pack "$deploy" $build "$work/dist.tar.gz"

rel=$work/release.json
if [ -n "$preview" ]; then
  # プレビューで確かめてから、その環境の配布物（いま動いているもの）をリリースにする
  echo "release: $(du -h "$work/dist.tar.gz" | cut -f1) を $project/$preview に配って確かめます"
  put_env "$project" "$preview" "$work/dist.tar.gz" true true "$work"
  [ $smoke = 0 ] || run_smoke "$project" "$preview" "$env_url" "$work"
  code=$(api -o "$rel" -w '%{http_code}' -X POST \
    "$SWEKA_URL/api/projects/$project/envs/$preview/release${note:+?note=$(urlenc "$note")}") || die "sweka に届きませんでした"
  # 消すのはリリースにできたときだけ（失敗したら、調べられるよう環境を残す）
  if [ $keep = 0 ] && { [ "$code" = 200 ] || [ "$code" = 201 ]; }; then
    api -o /dev/null -X DELETE "$SWEKA_URL/api/projects/$project/envs/$preview" || echo "release: $project/$preview を消せませんでした（あとで消してください）" >&2
  fi
else
  query=""
  sha=$(git_sha)
  branch=$(git_branch)
  [ -n "$sha" ] && query="$query&sha=$sha"
  [ -n "$branch" ] && query="$query&ref=$(urlenc "$branch")"
  [ -n "$note" ] && query="$query&note=$(urlenc "$note")"
  echo "release: $(du -h "$work/dist.tar.gz" | cut -f1) を $project のリリースにします"
  code=$(api -o "$rel" -w '%{http_code}' -X PUT -H 'Content-Type: application/gzip' -T "$work/dist.tar.gz" \
    "$SWEKA_URL/api/projects/$project/releases?${query#&}") || die "sweka に届きませんでした"
fi
case $code in
  200|201) number=$(field "$rel" "d['number']")
           echo "release: r${number}（sha256 $(field "$rel" "d['sha256'][:12]")…）$( [ "$code" = 200 ] && echo '（同じ中身のリリースを使います）')" ;;
  *) die "HTTP $code: $(field "$rel" "d.get('error')")" ;;
esac

[ -n "$target" ] || exit 0
dep_json=$work/deploy.json
body=$(python3 -c 'import json, sys; print(json.dumps({"release": int(sys.argv[1]), "target": sys.argv[2]}))' "$number" "$target")
code=$(api -o "$dep_json" -w '%{http_code}' -X POST -H 'Content-Type: application/json' --data "$body" \
  "$SWEKA_URL/api/projects/$project/deployments") || die "sweka に届きませんでした"
[ "$code" = 201 ] || die "デプロイを依頼できませんでした: HTTP $code: $(field "$dep_json" "d.get('error')")"
dep=$(field "$dep_json" "d['number']")
status=$(field "$dep_json" "d['status']")
echo "release: デプロイ #$dep を依頼しました（${target}・状態 ${status}）: $SWEKA_URL/p/$project/deploy/$dep"
[ "$status" = pending ] && echo "release: 承認待ちです（プロジェクトの管理者が sweka の画面で承認します）"
[ $wait = 1 ] || exit 0
[ "$status" != pending ] || die "承認待ちのデプロイは待てません"
while :; do
  sleep 5
  api -o "$dep_json" "$SWEKA_URL/api/projects/$project/deployments/$dep" || die "sweka に届きませんでした"
  status=$(field "$dep_json" "d['status']")
  case $status in
    succeeded) echo "release: #$dep 成功"; exit 0 ;;
    failed|rolled_back|cancelled) die "#$dep は $status で終わりました: $(field "$dep_json" "d.get('message')")" ;;
  esac
done
