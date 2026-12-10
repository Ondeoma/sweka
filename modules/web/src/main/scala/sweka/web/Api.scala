package sweka.web

import io.circe.*
import io.circe.syntax.*
import sweka.shared.*

import java.util.UUID
import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

/** バックエンドの REST API（共通部分は sbirds-lib の ApiBase. CSRF 対策のヘッダー X-Sweka: 1 は Main で Fetch.extraHeaders に設定する）. */
object Api extends sbirds.web.ApiBase {

  /** 直近のログインが要る操作を断られたときのコード（ErrorCode.ReauthRequired）. */
  private val ReauthCode = "SWEKA-1026"

  /** 直近のログインが要る操作（承認を弱める変更・管理者の付け外しなど）を断られたら、ログインし直すかを尋ねる（戻る先は今の画面）. */
  override protected def handle(res: org.scalajs.dom.Response): Future[Option[Json]] =
    if (res.status != 403) super.handle(res)
    else
      res.clone().text().toFuture.recover(_ => "").flatMap { t =>
        if (parser.parse(t).toOption.flatMap(_.hcursor.get[String]("code").toOption).contains(ReauthCode)) {
          val back = org.scalajs.dom.window.location.pathname + org.scalajs.dom.window.location.search
          Dialog.confirm("安全のため、ログインし直してからこの操作をしてください。ログインし直しますか？", "ログインし直す", danger = false) {
            org.scalajs.dom.window.location.href = loginUrl(back)
          }
        }
        super.handle(res)
      }

  // ---------------------------------------------------------------- 認証・自分

  def clientConfig(): Future[ClientConfigDto] = get[ClientConfigDto]("/api/client-config")
  def me(): Future[MeDto] = get[MeDto]("/api/me")
  def devLogin(name: String, email: String, admin: Boolean, returnTo: String): Future[Json] =
    post[Json](
      "/auth/dev-login",
      Json.obj("name" -> name.asJson, "email" -> email.asJson, "admin" -> admin.asJson, "returnTo" -> returnTo.asJson)
    )

  /** ログアウトして、次に開く URL（IdP のログアウト画面か「/」）を返す. */
  def logout(): Future[String] = post[Json]("/auth/logout").map(_.hcursor.get[String]("redirect").getOrElse("/"))
  def users(q: String, limit: Int = 20): Future[List[UserBrief]] =
    get[List[UserBrief]]("/api/users" + query("q" -> Some(q), "limit" -> Some(limit.toString)))

  // ---------------------------------------------------------------- プロジェクト

  private def pr(name: String): String = s"/api/projects/${enc(name)}"

  def projects(): Future[List[ProjectDto]] = get[List[ProjectDto]]("/api/projects")
  def project(name: String): Future[ProjectDto] = get[ProjectDto](pr(name))
  def createProject(name: String, repo: String): Future[ProjectDto] =
    post[ProjectDto]("/api/projects", CreateProjectReq(name, Some(repo)).asJson)
  def updateProject(name: String, repo: String): Future[ProjectDto] =
    patch[ProjectDto](pr(name), UpdateProjectReq(repo).asJson)
  def deleteProject(name: String): Future[Unit] = delete(pr(name) + query("confirm" -> Some(name)))

  def admins(name: String): Future[List[UserBrief]] = get[List[UserBrief]](pr(name) + "/admins")
  def setAdmins(name: String, ids: List[UUID]): Future[List[UserBrief]] =
    put[List[UserBrief]](pr(name) + "/admins", SetAdminsReq(ids).asJson)

  def tokens(name: String): Future[List[DeployTokenDto]] = get[List[DeployTokenDto]](pr(name) + "/tokens")
  def createToken(name: String, r: CreateDeployTokenReq): Future[CreatedDeployTokenDto] =
    post[CreatedDeployTokenDto](pr(name) + "/tokens", r.asJson)
  def revokeToken(name: String, id: UUID): Future[Unit] = delete(pr(name) + s"/tokens/$id")

  def regenerateHookSecret(name: String): Future[HookSecretDto] = post[HookSecretDto](pr(name) + "/hook-secret")
  def clearHookSecret(name: String): Future[Unit] = delete(pr(name) + "/hook-secret")
  def projectAudit(name: String): Future[List[AuditDto]] = get[List[AuditDto]](pr(name) + "/audit?limit=200")

  // ---------------------------------------------------------------- 環境

  private def ev(project: String, env: String): String = pr(project) + s"/envs/${enc(env)}"

  def allEnvs(): Future[List[EnvDto]] = get[List[EnvDto]]("/api/envs")
  def env(project: String, env: String): Future[EnvDto] = get[EnvDto](ev(project, env))
  def envLogs(project: String, env: String, lines: Int): Future[LogsDto] =
    get[LogsDto](ev(project, env) + "/logs" + query("lines" -> Some(lines.toString)))
  def deleteEnv(project: String, env: String): Future[Unit] = delete(ev(project, env))

  // ---------------------------------------------------------------- デプロイの窓口

  def releases(project: String): Future[List[ReleaseDto]] = get[List[ReleaseDto]](pr(project) + "/releases?limit=100")

  /** プレビュー環境の今の版をリリースにする. */
  def envRelease(project: String, env: String): Future[ReleaseDto] = post[ReleaseDto](ev(project, env) + "/release")

  def targets(project: String): Future[List[TargetDto]] = get[List[TargetDto]](pr(project) + "/targets")
  def createTarget(project: String, r: SaveTargetReq): Future[TargetDto] =
    post[TargetDto](pr(project) + "/targets", r.asJson)
  def updateTarget(project: String, name: String, r: SaveTargetReq): Future[TargetDto] =
    patch[TargetDto](pr(project) + s"/targets/${enc(name)}", r.asJson)
  def deleteTarget(project: String, name: String): Future[Unit] = delete(pr(project) + s"/targets/${enc(name)}")
  def createNode(project: String, target: String, name: String): Future[NodeTokenDto] =
    post[NodeTokenDto](pr(project) + s"/targets/${enc(target)}/nodes", CreateNodeReq(name).asJson)
  def nodeToken(project: String, target: String, name: String): Future[NodeTokenDto] =
    post[NodeTokenDto](pr(project) + s"/targets/${enc(target)}/nodes/${enc(name)}/token")
  def deleteNode(project: String, target: String, name: String): Future[Unit] =
    delete(pr(project) + s"/targets/${enc(target)}/nodes/${enc(name)}")

  def deployments(project: String): Future[List[DeploymentDto]] =
    get[List[DeploymentDto]](pr(project) + "/deployments?limit=100")
  def deployment(project: String, number: Int): Future[DeploymentDto] =
    get[DeploymentDto](pr(project) + s"/deployments/$number")
  def requestDeploy(project: String, release: Int, target: String): Future[DeploymentDto] =
    post[DeploymentDto](pr(project) + "/deployments", RequestDeployReq(release, target).asJson)
  def approve(project: String, number: Int): Future[DeploymentDto] =
    post[DeploymentDto](pr(project) + s"/deployments/$number/approve")
  def pendingDeployments(): Future[List[DeploymentDto]] = get[List[DeploymentDto]]("/api/deployments/pending")
  def approveMany(items: List[DeploymentRef]): Future[List[ApproveResultDto]] =
    post[List[ApproveResultDto]]("/api/deployments/approve", ApproveManyReq(items).asJson)
  def cancelDeploy(project: String, number: Int): Future[DeploymentDto] =
    post[DeploymentDto](pr(project) + s"/deployments/$number/cancel")
}
