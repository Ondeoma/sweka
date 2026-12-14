package sweka.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import sbirds.auth.Crypto
import sbirds.shared.AppError
import sweka.auth.AgentTokens
import sweka.core.*
import sweka.db.*
import sweka.shared.*

import Res.fail

import java.io.InputStream
import java.util.UUID

/** agent とのやりとり: 問い合わせ（指示を返す）・報告（手順を進める）・配布物の取り出し・トークンからノード. */
private[api] final class DeployAgent(projects: ProjectService,
                                     deploys: DeployStore,
                                     releases: ReleaseService,
                                     activity: ActivityStore,
                                     progress: DeployProgress) {

  import progress.{announce, advance}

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
