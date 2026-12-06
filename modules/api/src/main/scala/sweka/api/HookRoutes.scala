package sweka.api

import cats.effect.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import org.typelevel.ci.CIString
import sbirds.auth.Crypto
import sbirds.http.Errors
import sbirds.observe.Log
import sbirds.shared.AppError
import sweka.core.*
import sweka.db.*
import sweka.shared.Rules

/**
 * spiwakawaka の Webhook（POST /api/hooks/spiwakawaka/<プロジェクト>）. プルリクエストを閉じたら（マージを含む）環境 pr-<番号> を消す.
 * 署名は X-Hub-Signature-256（"sha256=" + HMAC-SHA256(プロジェクトの Webhook の秘密, 本文) の 16 進）.
 * イベントの名前は X-Forgejo-Event・X-Gitea-Event・X-GitHub-Event のどれか.
 */
final class HookRoutes(projects: ProjectStore, envs: EnvService) extends Http4sDsl[IO] {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] { case req @ POST -> Root / "api" / "hooks" / "spiwakawaka" / name =>
    postSpiwakawaka(req, name)
  }

  private def postSpiwakawaka(req: Request[IO], name: String): IO[Response[IO]] =
    projects.find(name).flatMap {
      case None => Errors.respond(AppError(ErrorCode.ProjectNotFound))
      case Some(p) =>
        req.body.compile.to(Array).flatMap { bytes =>
          p.hookSecret match {
            case None => Errors.respond(AppError(ErrorCode.HookSecretMissing))
            case Some(secret) if !HookRoutes.verify(secret, bytes, header(req, "X-Hub-Signature-256")) =>
              Errors.respond(AppError(ErrorCode.HookSignatureInvalid))
            case Some(_) =>
              io.circe.parser.parse(new String(bytes, "UTF-8")) match {
                case Left(_) => Errors.respond(AppError(ErrorCode.RequestBodyInvalid))
                case Right(j) => handle(p, event(req), j)
              }
          }
        }
    }

  private def header(req: Request[IO], k: String): Option[String] = req.headers.get(CIString(k)).map(_.head.value)

  private def event(req: Request[IO]): String =
    List("X-Forgejo-Event", "X-Gitea-Event", "X-GitHub-Event").flatMap(header(req, _)).headOption.getOrElse("")

  private def handle(p: Project, event: String, j: Json): IO[Response[IO]] = {
    val c = j.hcursor
    val repo = c.downField("repository").get[String]("full_name").toOption
    if p.repo.nonEmpty && !repo.contains(p.repo) then Errors.respond(AppError(ErrorCode.HookRepoMismatch))
    else
      HookRoutes.closedPull(event, j) match {
        case None => Ok(Json.obj("ignored" -> event.asJson))
        case Some(number) =>
          val env = Rules.prEnv(number)
          projects.env(p.id, env).flatMap {
            case None => Ok(Json.obj("ignored" -> s"$env はありません".asJson))
            case Some(e) =>
              // 消すのには時間がかかるので、裏で行う（送り手の待ち時間を超えないように）
              envs.deleteAs(p, e, None, "hook", s"プルリクエスト #$number を閉じた").flatMap {
                case Left(x) => Log.report(ErrorCode.CleanupFailed, s"${p.name}/$env: ${x.getMessage}")
                case Right(_) => IO.unit
              }.handleErrorWith(x => Log.report(ErrorCode.CleanupFailed, s"${p.name}/$env: $x")).start *>
                Accepted(Json.obj("deleting" -> env.asJson))
          }
      }
  }
}

object HookRoutes {

  /** 署名を確かめる（定数時間で比べる）. */
  def verify(secret: String, body: Array[Byte], signature: Option[String]): Boolean =
    signature.exists(s => Crypto.constantTimeEquals(s.trim.toLowerCase, "sha256=" + Crypto.hmacHex(secret, body)))

  /** プルリクエストを閉じた（マージを含む）なら、その番号. */
  def closedPull(event: String, j: Json): Option[Int] = {
    val c = j.hcursor
    Option.when(event == "pull_request" && c.get[String]("action").contains("closed"))(
      c.get[Int]("number").orElse(c.downField("pull_request").get[Int]("number")).toOption
    ).flatten
  }
}
