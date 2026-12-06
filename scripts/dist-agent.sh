#!/usr/bin/env bash
# 配置先（ステージング・本番）の機械で動かす agent の配布物を作る: dist-agent/lib/*.jar と起動用の dist-agent/sweka-agent。
# agent を動かす機械には JDK 25 が要る（podman・DB は要らない）。設定は環境変数（README の「agent」を参照）。
# 使い方: SWEKA_URL=https://sweka.example.com SWEKA_AGENT_TOKEN=sweka_ag_... APP_DIR=/srv/skea \
#         RESTART_CMD='sudo systemctl restart skea' dist-agent/sweka-agent
set -euo pipefail
cd "$(dirname "$0")/.."
rm -rf dist-agent && mkdir -p dist-agent/lib
CP=$(sbt -Dsbt.supershell=false -error "export agent/Runtime/fullClasspath" | tail -1)
IFS=':' read -ra ENTRIES <<< "$CP"
for e in "${ENTRIES[@]}"; do
  if [ -f "$e" ]; then out="dist-agent/lib/$(basename "$e")"
  elif [ -d "$e" ]; then
    # モジュールのクラスディレクトリを jar にまとめる（dist.sh と同じ決め方）。このリポジトリの外のもの（ソースで
    # 参照している sbirds-lib）は sbirds-<モジュール>.jar にする（同じ名前の shared などが上書きしないように）
    name=$(echo "$e" | sed -E 's#.*/modules/([^/]+)/(\.?jvm/)?target/.*#\1#')
    case "$e" in "$PWD"/*) prefix=sweka ;; *) prefix=sbirds ;; esac
    out="dist-agent/lib/$prefix-$name.jar"
  else continue
  fi
  # 同じ名前の jar を黙って上書きしない（クラスが欠けて起動できなくなる）
  [ ! -e "$out" ] || { echo "dist-agent: $(basename "$out") が重なっています（${e}）" >&2; exit 1; }
  if [ -f "$e" ]; then cp "$e" "$out"; else jar cf "$out" -C "$e" .; fi
done
cat > dist-agent/sweka-agent <<'AGENT'
#!/usr/bin/env sh
# sweka の agent。設定は環境変数（SWEKA_URL・SWEKA_AGENT_TOKEN・APP_DIR・RESTART_CMD・HEALTH_URL など。README を参照）
here=$(cd "$(dirname "$0")" && pwd)
exec java -XX:MaxRAMPercentage=25 --sun-misc-unsafe-memory-access=allow -cp "$here/lib/*" sweka.agent.Main "$@"
AGENT
chmod +x dist-agent/sweka-agent
echo "dist-agent/: $(ls dist-agent/lib | wc -l | tr -d ' ') jars"
