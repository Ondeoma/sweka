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
 * Git のサービスの Webhook（POST /api/hooks/git/<プロジェクト>. 前の URL の /api/hooks/spiwakawaka/<プロジェクト> も受ける）.
 * spiwakawaka・GitHub・Forgejo・Gitea のどれからでもよい. プルリクエストを閉じたら（マージを含む）環境 pr-<番号> を消す.
 * 署名は X-Hub-Signature-256（"sha256=" + HMAC-SHA256(プロジェクトの Webhook の秘密, 本文) の 16 進）.
 * イベントの名前は X-Forgejo-Event・X-Gitea-Event・X-GitHub-Event のどれか.
 * 本文は JSON か、GitHub の既定の形（application/x-www-form-urlencoded の payload に JSON）.
 */
final class HookRoutes(projects: ProjectStore, envs: EnvService) extends Http4sDsl[IO] {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ POST -> Root / "api" / "hooks" / "git" / name => postHook(req, name)
    case req @ POST -> Root / "api" / "hooks" / "spiwakawaka" / name => postHook(req, name)
  }

  private def postHook(req: Request[IO], name: String): IO[Response[IO]] =
    projects.find(name).flatMap {
      case None => Errors.respond(AppError(ErrorCode.ProjectNotFound))
      case Some(p) =>
        req.body.compile.to(Array).flatMap { bytes =>
          p.hookSecret match {
            case None => Errors.respond(AppError(ErrorCode.HookSecretMissing))
            case Some(secret) if !HookRoutes.verify(secret, bytes, header(req, "X-Hub-Signature-256")) =>
              Errors.respond(AppError(ErrorCode.HookSignatureInvalid))
            case Some(_) =>
              HookRoutes.payload(new String(bytes, "UTF-8"), form(req)) match {
                case None => Errors.respond(AppError(ErrorCode.RequestBodyInvalid))
                case Some(j) => handle(p, event(req), j)
              }
          }
        }
    }

  private def header(req: Request[IO], k: String): Option[String] = req.headers.get(CIString(k)).map(_.head.value)

  private def form(req: Request[IO]): Boolean =
    req.contentType.exists(_.mediaType == MediaType.application.`x-www-form-urlencoded`)

  private def event(req: Request[IO]): String =
    List("X-Forgejo-Event", "X-Gitea-Event", "X-GitHub-Event").flatMap(header(req, _)).headOption.getOrElse("")

  private def handle(p: Project, event: String, j: Json): IO[Response[IO]] = {
    val c = j.hcursor
    val repo = c.downField("repository").get[String]("full_name").toOption
    // GitHub のリポジトリの名前は大文字小文字を区別しない
    if p.repo.nonEmpty && !repo.exists(_.equalsIgnoreCase(p.repo)) then
      Errors.respond(AppError(ErrorCode.HookRepoMismatch))
    else if event == "ping" then Ok(Json.obj("pong" -> true.asJson))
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

  /** 本文の JSON（form なら payload の値）. 読めなければ None. */
  def payload(body: String, form: Boolean): Option[Json] = {
    val text =
      if form then UrlForm.decodeString(Charset.`UTF-8`)(body).toOption.flatMap(_.getFirst("payload"))
      else Some(body)
    text.flatMap(io.circe.parser.parse(_).toOption)
  }

  /** プルリクエストを閉じた（マージを含む）なら、その番号. */
  def closedPull(event: String, j: Json): Option[Int] = {
    val c = j.hcursor
    Option.when(event == "pull_request" && c.get[String]("action").contains("closed"))(
      c.get[Int]("number").orElse(c.downField("pull_request").get[Int]("number")).toOption
    ).flatten
  }
}
