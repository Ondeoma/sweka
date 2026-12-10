package sweka.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.{ACursor, Json}
import io.circe.syntax.*
import org.http4s.*
import org.http4s.headers.Authorization
import sbirds.http.Errors
import sbirds.mcp.{McpCaller, McpServer, McpTool}
import sbirds.mcp.McpSchema.*
import sweka.core.{Caller, ErrorCode}

import scala.concurrent.duration.*

/**
 * MCP（Model Context Protocol）のサーバー（AI エージェント用）. POST /mcp に JSON-RPC を送る.
 * 認証は APIキーかデプロイトークン（Bearer）. 各ツールは REST API をそのキーで内部から呼ぶので、権限は REST API と同じになる.
 * 配布は MCP ではなく tools/preview.sh（手元で配布物を作って PUT する）で行う.
 * デプロイ（ステージング・本番）は依頼まで. 承認は画面からだけなので、承認が要る配置先へのデプロイは承認待ちで止まる.
 */
final class McpRoutes(api: HttpRoutes[IO], sessions: SessionAuth) {

  lazy val routes: HttpRoutes[IO] = McpServer.routes(host)

  private type Tool = McpTool[McpCaller]
  private def Tool(name: String, description: String, schema: Json, readOnly: Boolean, destructive: Boolean = false)(
    run: (McpCaller, ACursor) => McpTool.Result): Tool = McpTool(name, description, schema, readOnly, destructive)(run)
  private def path(segments: String*): Uri = McpCaller.path(segments*)

  private val projectArg = "project" -> str("プロジェクトの名前（例: skea）")
  private val envArg = "env" -> str("環境の名前（例: pr-12・main）")

  private def target(a: ACursor): Either[String, (String, String)] = (need(a, "project"), need(a, "env")).tupled

  private val tools: List[Tool] = List(
    Tool(
      "list_envs",
      "プロジェクトと環境の一覧（状態・URL・版）。project を指定すると、そのプロジェクトの環境だけ。",
      schema(Nil, projectArg),
      readOnly = true
    ) { (call, a) =>
      a.get[String]("project").toOption.map(_.trim).filter(_.nonEmpty) match {
        case Some(p) => call(Method.GET, path("api", "projects", p, "envs")).asText
        case None => call(Method.GET, path("api", "envs")).asText
      }
    },
    Tool(
      "get_env",
      "1 つの環境の状態（状態・URL・版・コミット・失敗の理由）。",
      schema(List("project", "env"), projectArg, envArg),
      readOnly = true
    ) {
      (call, a) => target(a).withArgs((p, e) => call(Method.GET, path("api", "projects", p, "envs", e)).asText)
    },
    Tool(
      "env_logs",
      "環境のアプリのログの末尾（起動の失敗・例外を調べる）。",
      schema(List("project", "env"), projectArg, envArg, "lines" -> int("行数（既定 200、最大 5000）")),
      readOnly = true
    ) { (call, a) =>
      target(a).withArgs { (p, e) =>
        val lines = a.get[Int]("lines").toOption.getOrElse(200)
        call(Method.GET, path("api", "projects", p, "envs", e, "logs").withQueryParam("lines", lines)).map(
          _.map(j => j.hcursor.get[String]("logs").getOrElse(j.spaces2))
        )
      }
    },
    Tool(
      "env_sql",
      "環境の DB（PostgreSQL）に読み取り専用で SQL を流し、結果を CSV で返す（1 つの文だけ・行数の上限つき・10 秒で打ち切り）。" +
        "書き込みはできない。API の POST を使うので、write スコープの APIキーが要る（デプロイトークンでは使えない）。",
      schema(
        List("project", "env", "sql"),
        projectArg,
        envArg,
        "sql" -> str("SQL（select など）"),
        "max_rows" -> int("返す行数の上限（既定 100、最大 1000）")
      ),
      readOnly = false
    ) { (call, a) =>
      (target(a), need(a, "sql")).tupled.withArgs { case ((p, e), q) =>
        val body = Json.obj("sql" -> q.asJson, "maxRows" -> a.get[Int]("max_rows").toOption.asJson)
        call(Method.POST, path("api", "projects", p, "envs", e, "sql"), Some(body)).map(_.map { j =>
          val c = j.hcursor
          val more = if c.get[Boolean]("truncated").contains(true) then "\n（行数の上限で切りました）" else ""
          c.get[String]("csv").getOrElse("") + more
        })
      }
    },
    Tool(
      "delete_env",
      "環境を消す（pod・DB・バケット・配布物をすべて消す。取り消せない）。",
      schema(List("project", "env"), projectArg, envArg),
      readOnly = false,
      destructive = true
    ) { (call, a) =>
      target(a).withArgs((p, e) =>
        call(Method.DELETE, path("api", "projects", p, "envs", e)).map(_.as(s"環境 $e--$p を消しました"))
      )
    },
    Tool(
      "list_releases",
      "プロジェクトのリリース（配置先へ置く配布物）の一覧（番号・コミット・元のプレビュー環境）。新しい順。",
      schema(List("project"), projectArg, "limit" -> int("件数（既定 20、最大 200）")),
      readOnly = true
    ) { (call, a) =>
      need(a, "project").withArgs(p =>
        call(
          Method.GET,
          path("api", "projects", p, "releases").withQueryParam("limit", a.get[Int]("limit").toOption.getOrElse(20))
        ).asText
      )
    },
    Tool(
      "list_deployments",
      "プロジェクトのデプロイ（リリース → 配置先）の一覧（状態・承認・ノードごとの進み具合）。新しい順。target で配置先を絞る。",
      schema(
        List("project"),
        projectArg,
        "target" -> str("配置先の名前（例: staging・production）"),
        "limit" -> int("件数（既定 20、最大 200）")
      ),
      readOnly = true
    ) { (call, a) =>
      need(a, "project").withArgs { p =>
        val base = path("api", "projects", p, "deployments")
          .withQueryParam("limit", a.get[Int]("limit").toOption.getOrElse(20))
        call(
          Method.GET,
          a.get[String]("target").toOption.filter(_.nonEmpty).fold(base)(t => base.withQueryParam("target", t))
        ).asText
      }
    },
    Tool(
      "get_deployment",
      "1 つのデプロイの状態（承認・ノードごとの進み具合・失敗の理由）。",
      schema(List("project", "number"), projectArg, "number" -> int("デプロイの番号（#12 なら 12）")),
      readOnly = true
    ) { (call, a) =>
      (need(a, "project"), a.get[Int]("number").left.map(_ => "number を指定してください")).tupled.withArgs((p, n) =>
        call(Method.GET, path("api", "projects", p, "deployments", n.toString)).asText
      )
    },
    Tool(
      "request_deploy",
      "リリースを配置先へデプロイするよう依頼する。承認が要る配置先（production など）は承認待ちで止まり、人が画面で承認するまで動かない（このツールでは承認できない）。",
      schema(
        List("project", "release", "target"),
        projectArg,
        "release" -> int("リリースの番号（r12 なら 12）"),
        "target" -> str("配置先の名前（例: staging・production）"),
        "note" -> str("メモ（任意）")
      ),
      readOnly = false
    ) { (call, a) =>
      (need(a, "project"), a.get[Int]("release").left.map(_ => "release を指定してください"), need(a, "target")).tupled
        .withArgs { (p, r, t) =>
          val body =
            Json.obj("release" -> r.asJson, "target" -> t.asJson, "note" -> a.get[String]("note").toOption.asJson)
          call(Method.POST, path("api", "projects", p, "deployments"), Some(body)).map(_.map { j =>
            val c = j.hcursor
            val n = c.get[Int]("number").getOrElse(0)
            val st = c.get[String]("status").getOrElse("")
            val head =
              if st == "pending" then s"デプロイ #$n を依頼しました。承認待ちです（承認は sweka の画面で、プロジェクトの管理者が行います）。"
              else s"デプロイ #$n を依頼しました（状態: $st）。"
            head + "\n" + j.spaces2
          })
        }
    }
  )

  private lazy val host = new McpServer.Host[Caller, McpCaller] {
    val settings = McpServer.Settings("sweka", toolFailed = ErrorCode.McpToolFailed, failure = _ => "内部エラーが起きました")
    val tools = McpRoutes.this.tools
    def session(req: Request[IO], auth: Authorization) = auth.credentials match {
      case Credentials.Token(AuthScheme.Bearer, t) => sessions.byToken(t)
      case _ => IO.pure(None)
    }
    def unauthorized = Errors.respond(ErrorCode.McpApiKeyRequired)
    def context(req: Request[IO], auth: Authorization, c: Caller) =
      new McpCaller(api, auth, List("X-Sweka-Mcp" -> "1"), timeout = Some(60.seconds))
    def canWrite(c: Caller) = c.canWrite
    def instructions(c: Caller) =
      "sweka（ブランチ・プルリクエストごとの使い捨てのプレビュー環境）の環境を見るツールです。" +
        "list_envs で環境の一覧と URL を、get_env で状態を、env_logs でアプリのログを、env_sql で環境の DB の中身（読み取り専用）を見ます。" +
        "環境の URL を開くには、X-Sweka-Token ヘッダーにこのキーを付けます。配布（作る・入れ替える）は tools/preview.sh で行います。" +
        "ステージング・本番へは、list_releases でリリースを選び、request_deploy で依頼します（承認が要る配置先は、人が画面で承認するまで動きません）。"
  }
}
