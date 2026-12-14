package sweka.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import sbirds.auth.Crypto
import sbirds.links.StuiClient
import sbirds.shared.AppError
import sweka.auth.AgentTokens
import sweka.core.*
import sweka.db.*
import sweka.shared.*

import Res.fail

/** デプロイの窓口のうち、配置先とノード（agent）の登録・変更・削除. */
private[api] final class DeployTargets(deploys: DeployStore, activity: ActivityStore) {

  private val MaxTargets = 20
  private val MaxNodes = 20

  // ---------------------------------------------------------------- 配置先

  def targets(p: Project): IO[List[TargetDto]] =
    for {
      ts <- deploys.targets(p.id)
      ns <- deploys.nodes(ts.map(_.id))
      cur <- deploys.currentReleases(p.id)
    } yield ts.map(t =>
      TargetDto(
        t.id,
        t.name,
        t.requiresApproval,
        t.twoPerson,
        t.stuiHook.map(sbirds.auth.SecretBox.maskUrl),
        ns.getOrElse(t.id, Nil),
        cur.get(t.id),
        t.createdAt
      )
    )

  def target(p: Project, name: String): Res[Target] =
    deploys.target(p.id, name).map(_.toRight(AppError(ErrorCode.TargetNotFound)))

  /** 配置先を見つけてから f（無ければ TargetNotFound）. */
  private def withTarget[A](p: Project, name: String)(f: Target => Res[A]): Res[A] =
    target(p, name).flatMap(_.fold(e => IO.pure(Left(e)), f))

  /** 1 つの配置先（その配置先のノードだけを読む）. */
  private def targetDto(p: Project, name: String): Res[TargetDto] =
    deploys.target(p.id, name).flatMap {
      case None => fail(ErrorCode.TargetNotFound)
      case Some(t) =>
        (deploys.nodes(List(t.id)), deploys.currentReleases(p.id)).tupled.map((ns, cur) =>
          Right(TargetDto(
            t.id,
            t.name,
            t.requiresApproval,
            t.twoPerson,
            t.stuiHook.map(sbirds.auth.SecretBox.maskUrl),
            ns.getOrElse(t.id, Nil),
            cur.get(t.id),
            t.createdAt
          ))
        )
    }

  /** stui の受信 Webhook の URL（空文字は外す. 伏せた URL のままなら今の URL のまま）. Left は誤り. */
  private def hookOf(v: Option[String], current: Option[String]): Either[AppError, Option[String]] =
    v.map(_.trim).map(u => current.fold(u)(sbirds.auth.SecretBox.unmaskUrl(u, _))) match {
      case None => Right(current)
      case Some("") => Right(None)
      case Some(u) if u.length <= 500 && StuiClient.isHookUrl(u) => Right(Some(u))
      case Some(_) => Left(AppError(ErrorCode.StuiHookInvalid))
    }

  /** 作る. production は既定で承認が要る. */
  def createTarget(p: Project, s: AuthSession, r: SaveTargetReq): Res[TargetDto] = {
    val name = r.name.getOrElse("").trim
    if !Rules.targetName(name) then fail(ErrorCode.TargetNameInvalid)
    else
      hookOf(r.stuiHook, None) match {
        case Left(e) => IO.pure(Left(e))
        case Right(hook) =>
          deploys.countTargets(p.id).flatMap {
            case n if n >= MaxTargets => fail(ErrorCode.TargetTooMany)
            case _ =>
              val approval = r.requiresApproval.getOrElse(name == "production")
              deploys.createTarget(p.id, name, approval, r.twoPerson.getOrElse(false), hook).flatMap {
                case None => fail(ErrorCode.TargetNameTaken)
                case Some(t) =>
                  audit(s, p, "target.create", name, Json.obj("approval" -> approval.asJson)) *> targetDto(p, name)
              }
          }
      }
  }

  /**
   * 変える. 承認を弱める変更（承認を要らなくする・2 人の目を外す）は、画面のセッションで直近にログインした人だけ
   * （漏れた API キーで承認を外して、そのまま本番へデプロイできないように）.
   */
  def updateTarget(p: Project, s: AuthSession, name: String, r: SaveTargetReq): Res[TargetDto] =
    withTarget(p, name) { t =>
      hookOf(r.stuiHook, t.stuiHook) match {
        case Left(e) => IO.pure(Left(e))
        case Right(hook) =>
          val approval = r.requiresApproval.getOrElse(t.requiresApproval)
          val two = r.twoPerson.getOrElse(t.twoPerson)
          val save =
            deploys.updateTarget(t.id, approval, two, hook) *>
              audit(
                s,
                p,
                "target.update",
                name,
                Json.obj("approval" -> approval.asJson, "twoPerson" -> two.asJson, "stui" -> hook.isDefined.asJson)
              ) *> targetDto(p, name)
          if Rollout.weakens(t, approval, two) then Res.recentSession(s)(save) else save
      }
    }

  /** 消す（画面のセッションで直近にログインした人だけ. 承認の要る配置先を消して、要らない配置先を作り直させない）. */
  def deleteTarget(p: Project, s: AuthSession, name: String): Res[Unit] =
    Res.recentSession(s) {
      withTarget(p, name) { t =>
        deploys.deleteTarget(t.id).flatMap {
          case false => fail(ErrorCode.TargetBusy)
          case true => audit(s, p, "target.delete", name, Json.obj()).as(Right(()))
        }
      }
    }

  // ---------------------------------------------------------------- ノード（agent）

  /** ノードを足して、agent のトークンを返す（画面のセッションからだけ. このときだけ見せる）. */
  def createNode(p: Project, s: AuthSession, targetName: String, r: CreateNodeReq): Res[NodeTokenDto] = {
    val name = r.name.trim
    if !s.isSession then fail(ErrorCode.SessionOnly)
    else if !Rules.targetName(name) then fail(ErrorCode.TargetNameInvalid)
    else
      withTarget(p, targetName) { t =>
        deploys.countNodes(t.id).flatMap {
          case n if n >= MaxNodes => fail(ErrorCode.TargetTooMany)
          case _ =>
            val (token, prefix) = AgentTokens.generate()
            deploys.createNode(t.id, name, prefix, Crypto.sha256(token)).flatMap {
              case None => fail(ErrorCode.TargetNameTaken)
              case Some(_) =>
                audit(s, p, "node.create", s"$targetName/$name", Json.obj()) *> nodeToken(p, targetName, name, token)
            }
        }
      }
  }

  /** agent のトークンを作り直す（前のトークンは使えなくなる. 画面のセッションからだけ）. */
  def regenerateNodeToken(p: Project, s: AuthSession, targetName: String, name: String): Res[NodeTokenDto] =
    if !s.isSession then fail(ErrorCode.SessionOnly)
    else
      withTarget(p, targetName) { t =>
        val (token, prefix) = AgentTokens.generate()
        deploys.setNodeToken(t.id, name, prefix, Crypto.sha256(token)).flatMap {
          case false => fail(ErrorCode.NodeNotFound)
          case true =>
            audit(s, p, "node.token", s"$targetName/$name", Json.obj()) *> nodeToken(p, targetName, name, token)
        }
      }

  private def nodeToken(p: Project, targetName: String, name: String, token: String): Res[NodeTokenDto] =
    targetDto(p, targetName).map(_.flatMap(t =>
      t.nodes.find(_.name == name).map(NodeTokenDto(token, _)).toRight(AppError(ErrorCode.NodeNotFound))
    ))

  def deleteNode(p: Project, s: AuthSession, targetName: String, name: String): Res[Unit] =
    withTarget(p, targetName) { t =>
      deploys.deleteNode(t.id, name).flatMap {
        case false => fail(ErrorCode.NodeNotFound)
        case true => audit(s, p, "node.delete", s"$targetName/$name", Json.obj()).as(Right(()))
      }
    }

  private def audit(s: AuthSession, p: Project, action: String, target: String, detail: Json): IO[Unit] =
    activity.audit(Some(s.user.id), s.viaString, action, Some(s"${p.name}/$target"), detail, Some(p.id))
}
