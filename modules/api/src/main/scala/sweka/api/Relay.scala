package sweka.api

import org.http4s.{Header, Headers}
import org.typelevel.ci.CIString
import sbirds.auth.Crypto
import sweka.core.DeploySpec

/**
 * pod の中の中継（入口 → アプリ）が、入口から来た要求だけを通すための値.
 *
 * 環境ごとの乱数（env.relay_secret_enc. 配布のときに無ければ作る）を、入口が中継へ送る要求の `X-Sweka-Relay` に付ける.
 * 中継は乱数そのものは持たず、SHA-256 の値（環境変数 SWEKA_RELAY_DIGEST）だけを持ち、届いた値の SHA-256 と比べる
 * （ハッシュどうしを比べるので、比べる時間から元の値は分からない）. 合わなければ 403 を返してつなぎを切る.
 * ヘッダーは中継で外し、アプリには渡さない. 値はログ・コマンドラインに出さない（環境変数のファイルで渡す）.
 *
 * 中継は 1 本のつなぎの最初の要求だけを確かめる（あとは素通し）. 2 つ目からの要求にもヘッダーが付いてアプリに届かないよう、
 * 入口は中継へ `Connection: close` を付けて、つなぎを使い回さない（WebSocket は 1 本 = 1 回の確かめ）.
 */
object Relay {

  /** 入口が中継へ送る値のヘッダー（利用者が付けたものは入口で捨てる）. */
  val HeaderName: CIString = CIString("X-Sweka-Relay")

  /** 中継に渡す、値の SHA-256（16 進）の環境変数. */
  val DigestVar = "SWEKA_RELAY_DIGEST"

  /** 中継が持つ値（乱数の SHA-256 の 16 進. sha256sum の出力と同じ形）. */
  def digest(secret: String): String = Crypto.hex(Crypto.sha256(secret))

  /** 入口・health が中継へ送る要求に付けるヘッダー（値と、つなぎを使い回さない指定）. */
  def headers(secret: String): Headers =
    Headers(Header.Raw(HeaderName, secret), Header.Raw(CIString("Connection"), "close"))

  /**
   * 1 本のつなぎごとに動くシェル（busybox の sh. $1 はアプリのポート）.
   * 要求行とヘッダーを空行まで読み（read は 1 バイトずつ読むので、本文は残る. 合わせて 20 秒・200 行まで）、X-Sweka-Relay を外して確かめる.
   * 合えば読んだ頭を付け直して、残りをそのまま nc でアプリへ流す.
   * 頭は ( ) の中の printf で書く（同じシェルの printf は出力が溜まったままになる）. 残りは dd で流す（busybox の cat は
   * ソケットから sendfile で読み、まとまるまで流さないため、本文がアプリに届かないことがある）.
   * アプリの応答は長さ（Content-Length・chunked）で区切られている前提（切断で終わりを示す応答は、入口が閉じるまで終わらない）.
   */
  val script: String =
    """cr=$(printf '\r'); nl='
      |'
      |(sleep 20 && kill -9 $$) </dev/null >/dev/null 2>&1 &
      |w=$!
      |IFS= read -r -t 20 line || exit 0
      |hdrs=; ok=; end=; n=0
      |while IFS= read -r -t 20 h; do
      |  h="${h%"$cr"}"
      |  if [ -z "$h" ]; then end=1; break; fi
      |  n=$((n + 1)); [ "$n" -gt 200 ] && break
      |  case "$h" in
      |    [Xx]-[Ss][Ww][Ee][Kk][Aa]-[Rr][Ee][Ll][Aa][Yy]:*)
      |      v="${h#*:}"; v="${v#"${v%%[! ]*}"}"; v="${v%"${v##*[! ]}"}"
      |      d=$(printf '%s' "$v" | sha256sum); d="${d%% *}"
      |      [ -n "$SWEKA_RELAY_DIGEST" ] && [ "$d" = "$SWEKA_RELAY_DIGEST" ] && ok=1
      |      continue ;;
      |  esac
      |  hdrs="$hdrs$h$cr$nl"
      |done
      |kill "$w" 2>/dev/null
      |if [ -z "$end" ] || [ -z "$ok" ]; then
      |  printf 'HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain\r\nContent-Length: 10\r\nConnection: close\r\n\r\nforbidden\n'
      |  exit 0
      |fi
      |{ (printf '%s' "${line%"$cr"}$cr$nl$hdrs$cr$nl"); dd bs=65536 2>/dev/null; } | nc 127.0.0.1 "$1"
      |""".stripMargin

  /** 中継のコンテナのコマンド: RelayPort で受け、1 本ごとに script を動かす（同時に 200 本まで. 1 本で 5 つほどのプロセスを使う）. */
  def command(appPort: Int): List[String] =
    List(
      "tcpsvd",
      "-c",
      "200",
      "0.0.0.0",
      DeploySpec.RelayPort.toString,
      "sh",
      "-c",
      script,
      "relay",
      appPort.toString
    )
}
