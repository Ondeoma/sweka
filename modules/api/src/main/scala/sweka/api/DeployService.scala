package sweka.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import sbirds.auth.Crypto
import sbirds.links.{StuiClient, StuiMessage}
import sbirds.shared.AppError
import sweka.auth.AgentTokens
import sweka.core.*
import sweka.db.*
import sweka.shared.*

import Res.fail

import java.io.InputStream
import java.util.UUID

/**
 * デプロイの窓口: 配置先・ノード（agent）・デプロイ（依頼・承認・取り消し）と、agent への指示・agent からの報告.
 * sweka は記録・承認・指示だけを持つ. 配置先の機械の操作は agent が行い、sweka は本番の秘密も、本番の機械への権限も持たない.
 */
final class DeployService(projects: ProjectService,
                          deploys: DeployStore,
                          releases: ReleaseService,
                          activity: ActivityStore,
                          notifier: Notifier,
                          publicUrl: String) {

  private val MaxTargets = 20
  private val MaxNodes = 20

  // ---------------------------------------------------------------- 配置先

  private def hostOf(url: String): Option[String] =
    scala.util.Try(java.net.URI.create(url)).toOption.flatMap(u => Option(u.getHost))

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
        t.stuiHook.flatMap(hostOf),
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
            t.stuiHook.flatMap(hostOf),
            ns.getOrElse(t.id, Nil),
            cur.get(t.id),
            t.createdAt
          ))
        )
    }

  /** stui の受信 Webhook の URL（空文字は外す）. Left は誤り. */
  private def hookOf(v: Option[String], current: Option[String]): Either[AppError, Option[String]] =
    v.map(_.trim) match {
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

  // ---------------------------------------------------------------- デプロイ

  /** 見ている人が承認できるか（できなければ理由）. 承認待ちのときだけ意味がある. */
  private def approval(row: DeploymentRow, t: Option[Target], c: Caller, manage: Boolean): (Boolean, Option[String]) =
    if row.d.status != DeployState.Pending then (false, None)
    else
      (c, t) match {
        case (Caller.Person(s), Some(target)) =>
          Rollout.canApprove(row.d, target, s.user.id, s.isSession, manage).fold(
            e => (false, Some(e.message)),
            _ => (true, None)
          )
        case _ => (false, Some(ErrorCode.ApproveSessionOnly.message))
      }

  private def dtos(p: Project, c: Caller, rows: List[DeploymentRow]): IO[List[DeploymentDto]] =
    for {
      steps <- deploys.steps(rows.map(_.d.id))
      ts <- deploys.targets(p.id).map(_.map(t => t.id -> t).toMap)
      manage <- c match {
        case Caller.Person(s) => projects.canManage(p, s)
        case Caller.Token(_) => IO.pure(false)
      }
    } yield build(c, rows, steps, ts, _ => manage)

  /** 画面・API に返す形（手順・配置先・管理者かは、まとめて読んだものを渡す）. */
  private def build(c: Caller,
                    rows: List[DeploymentRow],
                    steps: Map[UUID, List[StepRow]],
                    ts: Map[UUID, Target],
                    manage: UUID => Boolean): List[DeploymentDto] =
    rows.map { r =>
      val (can, hint) = approval(r, ts.get(r.d.targetId), c, manage(r.d.projectId))
      DeploymentDto(
        r.d.id,
        r.project,
        r.d.number,
        r.target,
        r.release,
        r.d.status,
        r.d.rollback,
        r.d.needsApproval,
        r.d.requestedLabel,
        r.requestedVia,
        r.approvedLabel,
        r.approvedAt,
        r.cancelledLabel,
        r.message,
        r.note,
        r.createdAt,
        r.startedAt,
        r.finishedAt,
        steps.getOrElse(r.d.id, Nil).map(x =>
          StepDto(x.node, x.step.position, x.step.status, x.step.message, x.startedAt, x.finishedAt)
        ),
        can,
        hint
      )
    }

  def list(p: Project, c: Caller, target: Option[String], active: Boolean, limit: Int): Res[List[DeploymentDto]] =
    target.traverse(n => deploys.target(p.id, n)).flatMap {
      case Some(None) => fail(ErrorCode.TargetNotFound)
      case t => deploys.deployments(p.id, t.flatten.map(_.id), active, limit).flatMap(dtos(p, c, _)).map(Right(_))
    }

  def get(p: Project, c: Caller, number: Int): Res[DeploymentDto] =
    deploys.deployment(p.id, number).flatMap {
      case None => fail(ErrorCode.DeploymentNotFound)
      case Some(r) => dtos(p, c, List(r)).map(l => Right(l.head))
    }

  /**
   * デプロイを依頼する（プロジェクトの管理者・デプロイトークン. API・MCP からも）.
   * 承認が要る配置先なら承認待ちで止まる（承認は画面からだけ）. 要らなければすぐに始める.
   */
  def request(p: Project, c: Caller, r: RequestDeployReq): Res[DeploymentDto] =
    (deploys.release(p.id, r.release), deploys.target(p.id, r.target.trim)).tupled.flatMap {
      case (None, _) => fail(ErrorCode.ReleaseNotFound)
      case (_, None) => fail(ErrorCode.TargetNotFound)
      case (Some(rel), _) if rel.purgedAt.isDefined => fail(ErrorCode.ReleasePurged)
      case (Some(rel), Some(t)) =>
        deploys.countNodes(t.id).flatMap {
          case 0 => fail(ErrorCode.TargetNoNodes)
          case _ =>
            val note = r.note.map(_.trim).filter(_.nonEmpty).map(_.take(500))
            for {
              row <- deploys.createDeployment(p.id, t.id, rel.id, Rollout.initial(t), c.requester, c.label, c.via, note)
              _ <- activity.audit(
                c.userId,
                c.via,
                "deploy.request",
                Some(s"${p.name}/#${row.d.number}"),
                Json.obj("target" -> t.name.asJson, "release" -> rel.number.asJson),
                Some(p.id)
              )
              _ <-
                if row.d.status == DeployState.Pending then
                  announce(p, t, row, s"承認待ち: r${rel.number} を ${t.name} へ（${c.label} が依頼）")
                else launch(p, t, row)
              d <- get(p, c, row.d.number)
            } yield d
        }
    }

  /** 承認する（画面のセッションからだけ. プロジェクトの管理者. 2 人の目の配置先では依頼した本人は不可）. */
  def approve(p: Project, c: Caller, number: Int): Res[DeploymentDto] =
    c match {
      case Caller.Token(_) => fail(ErrorCode.ApproveSessionOnly)
      case Caller.Person(s) =>
        deploys.deployment(p.id, number).flatMap {
          case None => fail(ErrorCode.DeploymentNotFound)
          case Some(row) =>
            (deploys.targetById(row.d.targetId), projects.canManage(p, s)).tupled.flatMap {
              case (None, _) => fail(ErrorCode.TargetNotFound)
              case (Some(t), manage) =>
                Rollout.canApprove(row.d, t, s.user.id, s.isSession, manage) match {
                  case Left(e) => fail(e)
                  case Right(_) =>
                    IO.realTimeInstant.flatMap(now => deploys.approve(row.d.id, s.user.id, s.user.name, now)).flatMap {
                      case false => fail(ErrorCode.DeploymentNotPending)
                      case true =>
                        activity.audit(
                          Some(s.user.id),
                          s.viaString,
                          "deploy.approve",
                          Some(s"${p.name}/#$number"),
                          Json.obj("target" -> t.name.asJson, "release" -> row.release.number.asJson),
                          Some(p.id)
                        ) *> launch(p, t, row) *> get(p, c, number)
                    }
                }
            }
        }
    }

  /** すべてのプロジェクトの承認待ち（見ている人が承認できるかも付ける. 手順・配置先・管理者かはまとめて読む）. */
  def pendingAll(s: AuthSession): IO[List[DeploymentDto]] =
    for {
      rows <- deploys.pendingAll
      steps <- deploys.steps(rows.map(_.d.id))
      ts <- deploys.targetsById(rows.map(_.d.targetId))
      manage <- projects.managed(s)
    } yield build(Caller.Person(s), rows, steps, ts, manage).sortBy(d => (d.project, d.number))

  /** まとめて承認する（画面のセッションからだけ）. 1 件ずつ approve と同じ確認をし、承認できないものは理由を返して飛ばす. */
  def approveMany(s: AuthSession, items: List[DeploymentRef]): Res[List[ApproveResultDto]] =
    if items.isEmpty || items.size > 100 then fail(ErrorCode.ApproveManyInvalid)
    else
      items.distinct.traverse(i =>
        projects.withProject(i.project, Caller.Person(s), Need.Manage)(approve(_, Caller.Person(s), i.number))
          .map(r => ApproveResultDto(i.project, i.number, r.isRight, r.left.toOption.map(_.message)))
      ).map(Right(_))

  /**
   * 取り消す（終わっていないもの. 実行中なら、待っているノードは飛ばす. 動いているノードの報告は記録だけする）.
   * デプロイトークンは、範囲（deploy・deploy:<配置先>）に入る配置先のものだけ.
   */
  def cancel(p: Project, c: Caller, number: Int): Res[DeploymentDto] =
    deploys.deployment(p.id, number).flatMap {
      case None => fail(ErrorCode.DeploymentNotFound)
      case Some(row) if c match {
            case Caller.Token(t) => !t.canRollout(row.target)
            case _ => false
          } =>
        fail(ErrorCode.TokenScopeMissing)
      case Some(row) =>
        IO.realTimeInstant.flatMap(now => deploys.cancel(row.d.id, c.label, now)).flatMap {
          case false => fail(ErrorCode.DeploymentFinished)
          case true =>
            for {
              _ <- activity.audit(
                c.userId,
                c.via,
                "deploy.cancel",
                Some(s"${p.name}/#$number"),
                Json.obj("target" -> row.target.asJson),
                Some(p.id)
              )
              t <- deploys.targetById(row.d.targetId)
              _ <- t.traverse_(t =>
                announce(p, t, row, s"取り消し: r${row.release.number} を ${t.name} へ（${c.label}）") *> advance(t)
              )
              d <- get(p, c, number)
            } yield d
        }
    }

  /** 承認済みにしたデプロイを始める（同じ配置先で待っている古い承認済みのものは置き換える）. */
  private def launch(p: Project, t: Target, row: DeploymentRow): IO[Unit] =
    IO.realTimeInstant.flatMap(now => deploys.supersede(t.id, row.d.id, row.d.number, now)) *> advance(t)

  /** 配置先で次のデプロイを始め、始めたものを知らせる. */
  private def advance(t: Target): IO[Unit] =
    IO.realTimeInstant.flatMap(deploys.startNext(t.id, _)).flatMap(_.traverse_ { id =>
      deploys.deploymentById(id).flatMap(_.traverse_ { row =>
        projects.byId(row.d.projectId).flatMap(_.traverse_(p =>
          if row.d.status == DeployState.Failed then
            announce(p, t, row, s"失敗: r${row.release.number} を ${t.name} へ（${row.message.getOrElse("")}）")
          else announce(p, t, row, s"開始: r${row.release.number} を ${t.name} へ")
        ))
      })
    })

  /** 定期的に: 承認済みで待っているデプロイを始める（agent の問い合わせでも始めるので、取りこぼしの手当て）. */
  def advanceAll: IO[Unit] =
    deploys.targetsWithApproved.flatMap(_.traverse_(id => deploys.targetById(id).flatMap(_.traverse_(advance))))

  /** stui に知らせる（配置先に受信 Webhook があるときだけ）. */
  private def announce(p: Project, t: Target, row: DeploymentRow, text: String): IO[Unit] =
    t.stuiHook.traverse_(h =>
      notifier.send(
        h,
        StuiMessage(
          s"${p.name} #${row.d.number}: $text",
          row.release.sha.fold("")(s => s"コミット `${s.take(12)}`"),
          s"${publicUrl.stripSuffix("/")}${Paths.deployment(p.name, row.d.number)}"
        )
      )
    )

  private def audit(s: AuthSession, p: Project, action: String, target: String, detail: Json): IO[Unit] =
    activity.audit(Some(s.user.id), s.viaString, action, Some(s"${p.name}/$target"), detail, Some(p.id))

  // ---------------------------------------------------------------- agent

  /** agent の問い合わせ: ハートビートを記録し、このノードの番なら置く（戻す）版を返す. */
  def poll(node: Node, r: AgentPollReq): IO[AgentAssignmentDto] =
    for {
      now <- IO.realTimeInstant
      _ <- deploys.heartbeat(node, r.current.map(_.trim).filter(_.nonEmpty), r.version, now)
      t <- deploys.targetById(node.targetId)
      _ <- t.traverse_(advance)
      a <- deploys.assignment(node, now)
      rel <- a.flatTraverse(x => deploys.releaseById(x.release))
    } yield (a, rel).tupled.fold(AgentAssignmentDto(AgentAction.Idle, None, None)) { (a, r) =>
      AgentAssignmentDto(a.action, Some(a.deployment), Some(AgentReleaseDto(r.id, r.number, r.sha256, r.size, r.sha)))
    }

  /** agent の報告: 手順を進め、終わったら知らせて、次の承認済みのデプロイを始める. */
  def report(node: Node, r: AgentReportReq): Res[Unit] = {
    val outcome =
      if r.ok then NodeOutcome.Succeeded
      else
        NodeOutcome.Failed(r.rolledBack, r.message.map(_.trim).filter(_.nonEmpty).getOrElse("理由は報告されませんでした").take(1000))
    for {
      now <- IO.realTimeInstant
      _ <- deploys.heartbeat(node, r.current.map(_.trim).filter(_.nonEmpty), None, now)
      p <- deploys.report(node, r.deployment, outcome, now)
      res <- p match {
        case None => fail[Unit](ErrorCode.AgentNotAssigned)
        case Some(progress) =>
          deploys.deploymentById(r.deployment).flatMap(_.traverse_ { row =>
            activity.audit(
              None,
              "agent",
              if r.ok then "deploy.node" else "deploy.node_failed",
              Some(s"${row.project}/#${row.d.number}"),
              Json.obj("node" -> node.name.asJson, "message" -> r.message.asJson),
              Some(row.d.projectId)
            ) *> IO.whenA(progress.finished)(
              (deploys.targetById(node.targetId), projects.byId(row.d.projectId)).tupled.flatMap {
                case (Some(t), Some(p)) =>
                  val word = progress.status match {
                    case DeployState.Succeeded => "成功"
                    case DeployState.RolledBack => "切り戻し済み"
                    case _ => "失敗"
                  }
                  announce(
                    p,
                    t,
                    row,
                    s"$word: r${row.release.number} を ${t.name} へ${row.message.fold("")(m => s"（$m）")}"
                  ) *>
                    advance(t)
                case _ => IO.unit
              }
            )
          }).as(Right(()))
      }
    } yield res
  }

  /** agent が配布物を取り出す（このノードの番の指示にあるリリースだけ）. */
  def download(node: Node, releaseId: UUID): Res[(Release, Resource[IO, Option[InputStream]])] =
    deploys.assignedRelease(node, releaseId).flatMap {
      case false => fail(ErrorCode.AgentReleaseForbidden)
      case true =>
        deploys.releaseById(releaseId).map {
          case None => Left(AppError(ErrorCode.ReleaseNotFound))
          case Some(r) if r.purgedAt.isDefined => Left(AppError(ErrorCode.ReleasePurged))
          case Some(r) => Right((r, releases.open(r)))
        }
    }

  /** agent のトークンからノード. */
  def nodeOf(token: String): IO[Option[Node]] =
    if AgentTokens.looksLike(token) then deploys.nodeByToken(Crypto.sha256(token)) else IO.pure(None)
}
