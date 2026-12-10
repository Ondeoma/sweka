# tools/preview.sh・tools/release.sh に共通の部品（source して使う. 単独では動かさない）.
# 使う前に PROG（メッセージの頭に付ける名前）を決めておく.

die() { echo "$PROG: $*" >&2; exit 1; }

# SWEKA_URL・SWEKA_TOKEN と、プロジェクトの名前を確かめる（URL のパスに入れるため）
check_args() {
  [ -n "${SWEKA_URL:-}" ] || die "SWEKA_URL を設定してください（例: https://sweka.example.com）"
  [ -n "${SWEKA_TOKEN:-}" ] || die "SWEKA_TOKEN を設定してください（プロジェクトの設定で発行するデプロイトークン）"
  SWEKA_URL=${SWEKA_URL%/}
  [[ $1 =~ ^[a-z][a-z0-9-]{0,29}$ && $1 != *--* && $1 != *- ]] \
    || die "プロジェクトの名前に使えません: '$1'（英小文字・数字・-、30 文字まで. 先頭は英小文字. -- と末尾の - は不可）"
}

# 環境の名前を確かめる（sweka の Rules.envName と同じ決まり. URL のパスに入れるため）
check_env() {
  [[ $1 =~ ^[a-z0-9]([a-z0-9-]{0,28}[a-z0-9])?$ && $1 != *--* ]] \
    || die "環境の名前に使えません: '$1'（英小文字・数字・-、30 文字まで. -- と末尾の - は不可）"
}

# 配布物のディレクトリの中身と deploy.yml を tar.gz に固める（macOS の拡張属性のファイルは入れない）.
# build=1 なら先に SWEKA_BUILD（既定 scripts/dist.sh）を sh -c で動かす（リポジトリのコードなので、SWEKA_TOKEN は見せない）.
# ディレクトリは SWEKA_DIST（既定 dist）.
# deploy.yml が main（JVM）なら lib/ を確かめる（command のアプリには要らない）.
# 使い方: pack <deploy.yml> <build> <出力先>
pack() {
  local deploy=$1 build=$2 out=$3 meta dist=${SWEKA_DIST:-dist} cmd=${SWEKA_BUILD:-scripts/dist.sh}
  [ -f "$deploy" ] || die "$deploy がありません（main か command・port などを書いた deploy.yml を用意してください）"
  if [ "$build" = 1 ]; then
    if [ -z "${SWEKA_BUILD:-}" ]; then
      [ -x scripts/dist.sh ] || die "scripts/dist.sh がありません（リポジトリの直下で実行するか、SWEKA_BUILD に配布物を作るコマンドを指定してください）"
    fi
    env -u SWEKA_TOKEN sh -c "$cmd"
  fi
  [ -d "$dist" ] || die "$dist がありません（$cmd の結果を確かめるか、SWEKA_DIST を指定してください）"
  if ! grep -qE '^command:' "$deploy"; then
    [ -d "$dist/lib" ] || die "$dist/lib がありません（main で起動するなら jar を lib/ に置いてください）"
  fi
  meta=$(dirname "$out")/meta
  mkdir -p "$meta/.sbirds"
  cp "$deploy" "$meta/.sbirds/deploy.yml"
  COPYFILE_DISABLE=1 tar -czf "$out" -C "$dist" . -C "$meta" .sbirds
}

urlenc() { python3 -c 'import sys, urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=""))' "$1"; }

# JSON のファイルから値を取り出す（式は d を使う Python の式. 読めなければ空）
field() { python3 -c 'import json, sys; d = json.load(open(sys.argv[1])); print(eval(sys.argv[2]) or "")' "$1" "$2" 2>/dev/null || true; }

# sweka の API を呼ぶ（トークンは標準入力の設定で curl に渡し、コマンドラインに出さない）
api() { printf 'header = "Authorization: Bearer %s"\n' "$SWEKA_TOKEN" | curl -sS -K - "$@"; }

# いまのコミットとブランチ（git でなければ空）
git_sha() { git rev-parse HEAD 2>/dev/null || true; }
git_branch() { local b; b=$(git rev-parse --abbrev-ref HEAD 2>/dev/null || true); [ "$b" = HEAD ] || echo "$b"; }

# 配布物をプレビュー環境に配る. 成功したら env_url に入口の URL を入れる. 失敗したら、アプリのログの末尾を出して止める.
# 使い方: put_env <プロジェクト> <環境> <tar.gz> <reset: true/false> <wait: true/false> <作業ディレクトリ>
put_env() {
  local project=$1 env=$2 archive=$3 reset=$4 wait=$5 work=$6 query sha branch code result
  query="reset=$reset&wait=$wait"
  sha=$(git_sha)
  branch=$(git_branch)
  [ -n "$sha" ] && query="$query&sha=$sha"
  [ -n "$branch" ] && query="$query&ref=$(urlenc "$branch")"
  result=$work/env.json
  code=$(api -o "$result" -w '%{http_code}' -X PUT -H 'Content-Type: application/gzip' -T "$archive" \
    "$SWEKA_URL/api/projects/$project/envs/$env?$query") || die "sweka に届きませんでした"
  case $code in
    200|202)
      env_url=$(field "$result" "d['env']['url']")
      echo "$PROG: $project/$env は $(field "$result" "d['env']['status']")  $env_url"
      ;;
    422)
      echo "$PROG: $project/$env に置けませんでした: $(field "$result" "d['env']['message']")" >&2
      echo "---- アプリのログの末尾" >&2
      field "$result" "d['logs']" >&2
      exit 1
      ;;
    *) die "HTTP $code: $(field "$result" "d.get('message') or d.get('error')")" ;;
  esac
}

# scripts/smoke.sh <URL> を流す. 入口を通るため、smoke.sh の curl すべてに X-Sweka-Token を付ける.
# 渡すのは、その環境の入口だけを通れる短命のトークン（sweka に発行させる. デプロイトークンそのものはリポジトリのコードに見せない）.
# .curlrc は自分だけが読める作業ディレクトリに置く. 使い方: run_smoke <プロジェクト> <環境> <URL> <作業ディレクトリ>
run_smoke() {
  local project=$1 env=$2 url=$3 work=$4 code gw
  [ -x scripts/smoke.sh ] || die "scripts/smoke.sh がありません"
  mkdir -m 700 "$work/curl"
  code=$(api -o "$work/curl/gw.json" -w '%{http_code}' -X POST \
    "$SWEKA_URL/api/projects/$project/envs/$env/gateway-token") || die "sweka に届きませんでした"
  [ "$code" = 201 ] || die "入口のトークンを発行できませんでした: HTTP $code: $(field "$work/curl/gw.json" "d.get('error')")"
  gw=$(field "$work/curl/gw.json" "d['token']")
  rm -f "$work/curl/gw.json"
  (umask 077 && printf 'header = "X-Sweka-Token: %s"\n' "$gw" > "$work/curl/.curlrc")
  echo "$PROG: scripts/smoke.sh $url"
  CURL_HOME="$work/curl" env -u SWEKA_TOKEN scripts/smoke.sh "$url"
}
