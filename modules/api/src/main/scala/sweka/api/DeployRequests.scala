package sweka.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import sweka.core.*
import sweka.db.*
import sweka.shared.*

import Res.fail

import java.util.UUID

/** デプロイの依頼・承認・取り消しと、一覧・詳細（画面・API に返す形）. */
private[api] final class DeployRequests(projects: ProjectService,
                                        deploys: DeployStore,
                                        activity: ActivityStore,
                                        progress: DeployProgress) {

  import progress.{announce, launch, advance}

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
}
