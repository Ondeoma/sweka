package sweka.api

import cats.effect.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import sweka.core.*
import sweka.shared.*

/** 環境: 一覧・配布（tar.gz の PUT）・状態・ログ・SQL・削除. 人とデプロイトークンの両方で使う. */
final class EnvRoutes(projects: ProjectService, envs: EnvService, val sessions: SessionAuth) extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "envs" => getAllEnvs(req)
    case req @ GET -> Root / "api" / "projects" / p / "envs" => getEnvs(req, p)
    case req @ PUT -> Root / "api" / "projects" / p / "envs" / e => putEnv(req, p, e)
    case req @ GET -> Root / "api" / "projects" / p / "envs" / e => getEnv(req, p, e)
    case req @ GET -> Root / "api" / "projects" / p / "envs" / e / "logs" => getLogs(req, p, e)
    case req @ POST -> Root / "api" / "projects" / p / "envs" / e / "sql" => postSql(req, p, e)
    case req @ DELETE -> Root / "api" / "projects" / p / "envs" / e => deleteEnv(req, p, e)
    case req @ POST -> Root / "api" / "projects" / p / "envs" / e / "gateway-token" => postGatewayToken(req, p, e)
  }

  /** すべての環境（デプロイトークンなら、そのプロジェクトの環境だけ）. */
  private def getAllEnvs(req: Request[IO]): IO[Response[IO]] =
    callerOf(req) {
      case Caller.Person(_) => envs.all.flatMap(Ok(_))
      case Caller.Token(t) => envs.ofProject(t.projectId).flatMap(Ok(_))
    }

  private def getEnvs(req: Request[IO], p: String): IO[Response[IO]] =
    callerOf(req)(c => okJson(projects.withProject(p, c, Need.View)(pr => envs.ofProject(pr.id).map(Right(_)))))

  /** 配布物を受け取る. 準備ができたら 200、失敗したら 422（どちらも結果とログの末尾）、wait=false なら 202. */
  private def putEnv(req: Request[IO], p: String, e: String): IO[Response[IO]] =
    callerOf(req) { c =>
      val opts = DeployOpts(
        param(req, "sha").map(_.take(64)),
        param(req, "ref").map(_.take(200)),
        param(req, "reset").contains("true"),
        !param(req, "wait").contains("false")
      )
      respond(projects.withProject(p, c, Need.Preview(e))(pr => envs.deploy(pr, c, e, req.body, opts))) { o =>
        if o.accepted then Accepted(o.result)
        else if o.result.env.status == EnvStatus.Ready then Ok(o.result)
        else IO.pure(Response[IO](Status.UnprocessableContent).withEntity(o.result))
      }
    }

  /** 環境を見つけてから f（呼び出し元の権限は need. personOnly ならデプロイトークンは断る）. */
  private def withEnv[A](c: Caller, p: String, e: String, need: Need, personOnly: Boolean = false)(
    f: (Project, Env) => Res[A]): Res[A] =
    c match {
      case Caller.Token(_) if personOnly => Res.fail(ErrorCode.TokenNotAllowed)
      case _ => projects.withProject(p, c, need)(pr => envs.get(pr, e).flatMap(_.fold(x => IO.pure(Left(x)), f(pr, _))))
    }

  private def getEnv(req: Request[IO], p: String, e: String): IO[Response[IO]] =
    callerOf(req)(c => okJson(withEnv(c, p, e, Need.View)((_, env) => IO.pure(Right(envs.dto(env))))))

  private def getLogs(req: Request[IO], p: String, e: String): IO[Response[IO]] =
    callerOf(req)(c =>
      okJson(withEnv(c, p, e, Need.View, personOnly = true)((_, env) =>
        envs.logs(env, intParam(req, "lines", 200, 5000)).map(l => Right(LogsDto(l)))
      ))
    )

  private def postSql(req: Request[IO], p: String, e: String): IO[Response[IO]] =
    callerOf(req)(c =>
      body[SqlReq](req)(r =>
        okJson(withEnv(c, p, e, Need.View, personOnly = true)((_, env) =>
          envs.sql(env, r.sql, r.maxRows.getOrElse(100).max(1).min(1000))
        ))
      )
    )

  private def deleteEnv(req: Request[IO], p: String, e: String): IO[Response[IO]] =
    callerOf(req)(c =>
      respond(withEnv(c, p, e, Need.Preview(e))((pr, env) => envs.delete(pr, env, c, "手で消した")))(_ => NoContent())
    )

  /** 入口だけを通れる短命のトークン（smoke などに渡す. デプロイトークンそのものをプルリクエストのコードに見せないため）. */
  private def postGatewayToken(req: Request[IO], p: String, e: String): IO[Response[IO]] =
    callerOf(req)(c =>
      respond(withEnv(c, p, e, Need.Preview(e))((pr, env) => projects.gatewayToken(pr, env.name, c)))(Created(_))
    )
}
