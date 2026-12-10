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
 * Git のサービスの Webhook（POST /api/hooks/git/<プロジェクト>）.
 * spiwakawaka・GitHub・Forgejo・Gitea のどれからでもよい. プルリクエストを閉じたら（マージを含む）環境 pr-<番号> を消す.
 * 署名は X-Hub-Signature-256（"sha256=" + HMAC-SHA256(プロジェクトの Webhook の秘密, 本文) の 16 進）.
 * イベントの名前は X-Forgejo-Event・X-Gitea-Event・X-GitHub-Event のどれか.
 * 本文は JSON か、GitHub の既定の形（application/x-www-form-urlencoded の payload に JSON）.
 * プロジェクトが無い・秘密が無い・署名が違うは、同じ応答（401）にする（ログインなしで、プロジェクトの有無を確かめさせない）.
 * 同じ配送（X-GitHub-Delivery などの ID）が 2 回届いたら、2 回目は何もしない（delivered に覚える. 1 日・1 万件まで）.
 */
final class HookRoutes(projects: ProjectStore, envs: EnvService, delivered: Ref[IO, Map[String, Long]])
  extends Http4sDsl[IO] {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] { case req @ POST -> Root / "api" / "hooks" / "git" / name =>
    postHook(req, name)
  }

  private def postHook(req: Request[IO], name: String): IO[Response[IO]] =
    req.body.compile.to(Array).flatMap { bytes =>
      projects.find(name).flatMap {
        case Some(p) if p.hookSecret.exists(HookRoutes.verify(_, bytes, header(req, "X-Hub-Signature-256"))) =>
          fresh(req).flatMap {
            case false => Ok(Json.obj("ignored" -> "同じ配送が届いています".asJson))
            case true =>
              HookRoutes.payload(new String(bytes, "UTF-8"), form(req)) match {
                case None => Errors.respond(AppError(ErrorCode.RequestBodyInvalid))
                case Some(j) => handle(p, event(req), j)
              }
          }
        case found =>
          val why = found.fold("プロジェクトがありません")(p => if p.hookSecret.isEmpty then "秘密がありません" else "署名が違います")
          Errors.respondLogged(ErrorCode.HookSignatureInvalid, s"$name: $why", Some(req))
      }
    }

  /** 配送の ID が初めてなら true（ID が無ければいつも true）. */
  private def fresh(req: Request[IO]): IO[Boolean] =
    List("X-GitHub-Delivery", "X-Gitea-Delivery", "X-Forgejo-Delivery").flatMap(header(req, _)).headOption
      .map(_.take(100)) match {
      case None => IO.pure(true)
      case Some(id) =>
        IO.realTime.map(_.toSeconds).flatMap(now =>
          delivered.modify { m =>
            val live = if m.size >= 10000 then m.filter(_._2 > now - 86400) else m
            if live.contains(id) then (live, false) else (live.updated(id, now), true)
          }
        )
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

  def create(projects: ProjectStore, envs: EnvService): IO[HookRoutes] =
    Ref.of[IO, Map[String, Long]](Map.empty).map(new HookRoutes(projects, envs, _))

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
