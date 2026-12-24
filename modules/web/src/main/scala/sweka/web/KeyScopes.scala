package sweka.web

import org.scalajs.dom

/** API キーの発行の画面（sbirds-lib の parts/ApiKeys.st）に出すスコープと、使い方の例. */
object KeyScopes {

  val all: List[(String, String)] = List("read" -> "参照", "write" -> "環境を作る・消す")

  private def origin: String = dom.window.location.origin

  def samples(key: String): List[(String, String)] = List(
    "使い方の例（環境の一覧）" -> s"curl -fsS -H \"Authorization: Bearer $key\" $origin/api/envs",
    "Claude Code の MCP として登録する" ->
      s"claude mcp add --transport http sweka $origin/mcp --header \"Authorization: Bearer $key\""
  )
}
