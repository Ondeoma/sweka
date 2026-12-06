package sweka.api

import cats.effect.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import sweka.shared.*

import java.util.UUID

/** プロジェクト・管理者・デプロイトークン・Webhook の秘密・プロジェクトの監査ログ. 環境は EnvRoutes. */
final class ProjectRoutes(svc: ProjectService, val sessions: SessionAuth) extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "projects" => getProjects(req)
    case req @ POST -> Root / "api" / "projects" => postProjects(req)
    case req @ GET -> Root / "api" / "projects" / name => getProject(req, name)
    case req @ PATCH -> Root / "api" / "projects" / name => patchProject(req, name)
    case req @ DELETE -> Root / "api" / "projects" / name => deleteProject(req, name)
    case req @ GET -> Root / "api" / "projects" / name / "admins" => getAdmins(req, name)
    case req @ PUT -> Root / "api" / "projects" / name / "admins" => putAdmins(req, name)
    case req @ GET -> Root / "api" / "projects" / name / "tokens" => getTokens(req, name)
    case req @ POST -> Root / "api" / "projects" / name / "tokens" => postTokens(req, name)
    case req @ DELETE -> Root / "api" / "projects" / name / "tokens" / UuidVar(id) => deleteToken(req, name, id)
    case req @ POST -> Root / "api" / "projects" / name / "hook-secret" => postHookSecret(req, name)
    case req @ DELETE -> Root / "api" / "projects" / name / "hook-secret" => deleteHookSecret(req, name)
    case req @ GET -> Root / "api" / "projects" / name / "audit" => getAudit(req, name)
  }

  private def getProjects(req: Request[IO]): IO[Response[IO]] = authed(req)(s => svc.list(s).flatMap(Ok(_)))

  private def postProjects(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s => body[CreateProjectReq](req)(r => respond(svc.create(s, r))(Created(_))))

  private def getProject(req: Request[IO], name: String): IO[Response[IO]] =
    callerOf(req)(c => okJson(svc.info(name, c)))

  private def patchProject(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => body[UpdateProjectReq](req)(r => okJson(svc.update(name, s, r))))

  private def deleteProject(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => respond(svc.delete(name, s, param(req, "confirm")))(_ => NoContent()))

  private def getAdmins(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => okJson(svc.admins(name, s)))

  private def putAdmins(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => body[SetAdminsReq](req)(r => okJson(svc.setAdmins(name, s, r))))

  private def getTokens(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => okJson(svc.tokens(name, s)))

  private def postTokens(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => body[CreateDeployTokenReq](req)(r => respond(svc.createToken(name, s, r))(Created(_))))

  private def deleteToken(req: Request[IO], name: String, id: UUID): IO[Response[IO]] =
    authed(req)(s => respond(svc.revokeToken(name, s, id))(_ => NoContent()))

  private def postHookSecret(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => okJson(svc.regenerateHookSecret(name, s)))

  private def deleteHookSecret(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => respond(svc.clearHookSecret(name, s))(_ => NoContent()))

  private def getAudit(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s =>
      okJson(svc.audit(name, s, param(req, "before").flatMap(_.toLongOption), intParam(req, "limit", 100, 500)))
    )

}
