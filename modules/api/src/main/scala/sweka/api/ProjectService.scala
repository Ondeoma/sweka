package sweka.api

import cats.effect.*
import io.circe.Json
import io.circe.syntax.*
import sbirds.auth.Crypto
import sweka.auth.DeployTokens
import sweka.core.*
import sweka.db.*
import sweka.shared.*

import Res.fail

import java.util.UUID

/** プロジェクトでの操作に要る権限. */
enum Need {

  /** 見る（だれでも. デプロイトークンは自分のプロジェクトだけ）. */
  case View

  /** 環境を作る・入れ替える・消す（プロジェクトの管理者かデプロイトークン）. */
  case Deploy

  /** プロジェクトの設定（プロジェクトの管理者だけ. デプロイトークンは不可）. */
  case Manage
}

/**
 * プロジェクト・管理者・デプロイトークン・Webhook の秘密と、権限の確認.
 * removed はプロジェクトを消したあとの後始末（リリースの配布物を消す）.
 */
final class ProjectService(projects: ProjectStore,
                           activity: ActivityStore,
                           publicUrl: String,
                           removed: UUID => IO[Unit] = _ => IO.unit) {

  def byId(id: UUID): IO[Option[Project]] = projects.findById(id)

  /** 呼び出し元が、そのプロジェクトの管理者（かシステム管理者）か. */
  def canManage(p: Project, s: AuthSession): IO[Boolean] =
    if s.isAdmin then IO.pure(true) else projects.isAdmin(p.id, s.user.id)

  /** プロジェクトを見つけて、権限を確かめてから f. 見えないプロジェクト（ほかのプロジェクトのトークン）は 404 にする. */
  def withProject[A](name: String, c: Caller, need: Need)(f: Project => Res[A]): Res[A] =
    projects.find(name).flatMap {
      case None => fail(ErrorCode.ProjectNotFound)
      case Some(p) =>
        c match {
          case Caller.Token(t) if t.projectId != p.id => fail(ErrorCode.ProjectNotFound)
          case Caller.Token(_) if need == Need.Manage => fail(ErrorCode.TokenNotAllowed)
          case Caller.Token(_) => f(p)
          case Caller.Person(_) if need == Need.View => f(p)
          case Caller.Person(s) if !s.canWrite => fail(ErrorCode.ApiKeyNeedsWrite)
          case Caller.Person(s) => canManage(p, s).flatMap(ok => if ok then f(p) else fail(ErrorCode.ProjectForbidden))
        }
    }

  private def dto(p: Project, manage: Boolean, envs: Int, pending: Int = 0): ProjectDto =
    ProjectDto(p.id, p.name, p.repo, manage, envs, p.hookSecret.isDefined, p.createdAt, pending)

  def list(s: AuthSession): IO[List[ProjectDto]] =
    projects.list(s.user.id).map(_.map((p, admin, n, pending) => dto(p, admin || s.isAdmin, n, pending)))

  def info(name: String, c: Caller): Res[ProjectDto] =
    withProject(name, c, Need.View) { p =>
      for {
        manage <- c match {
          case Caller.Person(s) => canManage(p, s)
          case Caller.Token(_) => IO.pure(false)
        }
        n <- projects.envs(Some(p.id)).map(_.size)
      } yield Right(dto(p, manage, n))
    }

  /** 作る（システム管理者だけ）. 作った人が管理者になる. */
  def create(s: AuthSession, r: CreateProjectReq): Res[ProjectDto] = {
    val name = r.name.trim
    val repo = r.repo.getOrElse("").trim
    if !s.canAdmin || !s.canWrite then fail(ErrorCode.AdminOnly)
    else if !Rules.projectName(name) then fail(ErrorCode.ProjectNameInvalid)
    else if !Rules.repo(repo) then fail(ErrorCode.RepoInvalid)
    else
      projects.create(name, repo, s.user.id).flatMap {
        case None => fail(ErrorCode.ProjectNameTaken)
        case Some(p) =>
          activity.audit(
            Some(s.user.id),
            s.viaString,
            "project.create",
            Some(name),
            Json.obj("repo" -> repo.asJson),
            Some(p.id)
          ).as(Right(dto(p, manage = true, 0)))
      }
  }

  def update(name: String, s: AuthSession, r: UpdateProjectReq): Res[ProjectDto] =
    withProject(name, Caller.Person(s), Need.Manage) { p =>
      val repo = r.repo.trim
      if !Rules.repo(repo) then fail(ErrorCode.RepoInvalid)
      else
        projects.setRepo(p.id, repo) *>
          activity.audit(
            Some(s.user.id),
            s.viaString,
            "project.update",
            Some(name),
            Json.obj("repo" -> repo.asJson),
            Some(p.id)
          ) *> info(name, Caller.Person(s))
    }

  /** 消す（システム管理者だけ. 環境が残っていれば断る）. */
  def delete(name: String, s: AuthSession, confirm: Option[String]): Res[Unit] =
    if !s.canAdmin || !s.canWrite then fail(ErrorCode.AdminOnly)
    else if !confirm.contains(name) then fail(ErrorCode.ProjectDeleteConfirm)
    else
      projects.find(name).flatMap {
        case None => fail(ErrorCode.ProjectNotFound)
        case Some(p) =>
          projects.delete(p.id).flatMap {
            case false => fail(ErrorCode.ProjectHasEnvs)
            case true =>
              removed(p.id).handleErrorWith(e =>
                sbirds.observe.Log.report(ErrorCode.ReleaseStoreFailed, s"$name: ${e.getMessage}")
              ) *>
                activity.audit(Some(s.user.id), s.viaString, "project.delete", Some(name), Json.obj()).as(Right(()))
          }
      }

  // ---------------------------------------------------------------- 管理者

  def admins(name: String, s: AuthSession): Res[List[UserBrief]] =
    withProject(name, Caller.Person(s), Need.View)(p => projects.admins(p.id).map(Right(_)))

  def setAdmins(name: String, s: AuthSession, r: SetAdminsReq): Res[List[UserBrief]] =
    withProject(name, Caller.Person(s), Need.Manage) { p =>
      if r.userIds.isEmpty then fail(ErrorCode.AdminNeeded)
      else
        projects.setAdmins(p.id, r.userIds).flatMap {
          case false => fail(ErrorCode.AdminUserNotFound)
          case true =>
            activity.audit(
              Some(s.user.id),
              s.viaString,
              "project.admins",
              Some(name),
              Json.obj("admins" -> r.userIds.size.asJson),
              Some(p.id)
            ) *> projects.admins(p.id).map(Right(_))
        }
    }

  // ---------------------------------------------------------------- デプロイトークン

  def tokens(name: String, s: AuthSession): Res[List[DeployTokenDto]] =
    withProject(name, Caller.Person(s), Need.Manage)(p => projects.tokens(p.id).map(Right(_)))

  /** 発行する（画面のセッションからだけ. 漏れたキーで新しいトークンを作らせない）. */
  def createToken(name: String, s: AuthSession, r: CreateDeployTokenReq): Res[CreatedDeployTokenDto] =
    withProject(name, Caller.Person(s), Need.Manage) { p =>
      val n = r.name.trim
      if !s.isSession then fail(ErrorCode.SessionOnly)
      else if n.isEmpty then fail(ErrorCode.NameRequired)
      else if n.length > 100 then fail(ErrorCode.NameTooLong)
      else
        projects.countTokens(p.id).flatMap {
          case c if c >= 50 => fail(ErrorCode.DeployTokenTooMany)
          case _ =>
            val (token, prefix) = DeployTokens.generate()
            projects.createToken(p.id, n, prefix, Crypto.sha256(token), s.user.id).flatMap { info =>
              activity.audit(
                Some(s.user.id),
                s.viaString,
                "token.create",
                Some(info.id.toString),
                Json.obj("name" -> n.asJson),
                Some(p.id)
              ).as(Right(CreatedDeployTokenDto(token, info)))
            }
        }
    }

  def revokeToken(name: String, s: AuthSession, id: UUID): Res[Unit] =
    withProject(name, Caller.Person(s), Need.Manage) { p =>
      projects.revokeToken(p.id, id).flatMap {
        case false => fail(ErrorCode.DeployTokenNotFound)
        case true =>
          activity.audit(Some(s.user.id), s.viaString, "token.revoke", Some(id.toString), Json.obj(), Some(p.id)).as(
            Right(())
          )
      }
    }

  // ---------------------------------------------------------------- Webhook の秘密

  /** Webhook の URL（spiwakawaka・GitHub・Forgejo・Gitea のリポジトリに登録する）. */
  def hookUrl(name: String): String = s"${publicUrl.stripSuffix("/")}/api/hooks/git/$name"

  /** 作り直して返す（このときだけ見せる. 画面のセッションからだけ）. */
  def regenerateHookSecret(name: String, s: AuthSession): Res[HookSecretDto] =
    withProject(name, Caller.Person(s), Need.Manage) { p =>
      if !s.isSession then fail(ErrorCode.SessionOnly)
      else {
        val secret = Crypto.randomToken(32)
        projects.setHookSecret(p.id, Some(secret)) *>
          activity.audit(Some(s.user.id), s.viaString, "hook.secret", Some(name), Json.obj(), Some(p.id)).as(
            Right(HookSecretDto(secret, hookUrl(name)))
          )
      }
    }

  def clearHookSecret(name: String, s: AuthSession): Res[Unit] =
    withProject(name, Caller.Person(s), Need.Manage) { p =>
      projects.setHookSecret(p.id, None) *>
        activity.audit(Some(s.user.id), s.viaString, "hook.clear", Some(name), Json.obj(), Some(p.id)).as(Right(()))
    }

  def audit(name: String, s: AuthSession, before: Option[Long], limit: Int): Res[List[AuditDto]] =
    withProject(name, Caller.Person(s), Need.Manage)(p =>
      activity.auditLog(before, None, limit, Some(p.id)).map(Right(_))
    )
}
