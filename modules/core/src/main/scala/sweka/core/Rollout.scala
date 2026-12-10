package sweka.core

import sweka.shared.{AgentAction, DeployState, StepState}

import java.time.Instant
import java.util.UUID

/**
 * リリース（配置先へ置く配布物）. number はプロジェクトの中の番号. sha256・size は配布物の SHA-256 と大きさ.
 * createdLabel は作った人（ユーザー名・「トークン: 名前」）. purgedAt は配布物を片付けた時刻.
 */
final case class Release(id: UUID,
                         projectId: UUID,
                         number: Int,
                         sha: Option[String],
                         ref: Option[String],
                         sha256: String,
                         size: Long,
                         spec: Option[DeploySpec],
                         sourceEnv: Option[String],
                         note: Option[String],
                         createdLabel: String,
                         createdAt: Instant,
                         purgedAt: Option[Instant])

/** 配置先. stuiHook は stui の受信 Webhook の URL（鍵なので画面には出さない）. */
final case class Target(id: UUID,
                        projectId: UUID,
                        name: String,
                        requiresApproval: Boolean,
                        twoPerson: Boolean,
                        stuiHook: Option[String],
                        createdAt: Instant)

/** 配置先のノード（agent が 1 つ動く機械）. */
final case class Node(id: UUID, targetId: UUID, projectId: UUID, name: String)

/** デプロイ. requestedBy は依頼した人（トークンなら None）. rollback は前のノードを戻している途中か. */
final case class Deployment(id: UUID,
                            projectId: UUID,
                            number: Int,
                            targetId: UUID,
                            releaseId: UUID,
                            status: String,
                            rollback: Boolean,
                            needsApproval: Boolean,
                            requestedBy: Option[UUID],
                            requestedLabel: String)

/** デプロイの中の 1 つのノードの進み具合. previous は始めたときにノードに置かれていた版（戻す先）. */
final case class Step(nodeId: UUID,
                      position: Int,
                      status: String,
                      previous: Option[UUID],
                      message: Option[String] = None)

/** agent への指示（置く版と、デプロイ）. */
final case class Assignment(action: String, deployment: UUID, release: UUID)

/** agent の報告の中身. */
enum NodeOutcome {
  case Succeeded

  /** 置けなかった. rolledBack はノードを前の版に戻せたか. */
  case Failed(rolledBack: Boolean, message: String)
}

/** 報告を当てはめた結果. status はデプロイの新しい状態、steps はノードごとの新しい状態. */
final case class Progress(status: String, rollback: Boolean, steps: List[Step], message: Option[String]) {
  def finished: Boolean = DeployState.finished(status)
}

/**
 * デプロイの進め方（DB を使わない決まり. テストしやすいようにここにまとめる）.
 *  - ノードは 1 台ずつ、位置の順に置く（前のノードが成功してから次. ロードバランサーの後ろで 1 台ずつ入れ替える）.
 *  - あるノードで失敗したら、残りのノードは飛ばし、すでに置いたノードは前の版へ逆の順に 1 台ずつ戻す.
 *  - すべてを前の版に戻せたら「切り戻し済み」、戻せないノードがあれば「失敗」.
 */
object Rollout {

  private val active = Set(StepState.Waiting, StepState.Running)

  /** 今動くべきノードの手順（置く・戻す）. 無ければ None. */
  def current(rollback: Boolean, steps: List[Step]): Option[Step] =
    if rollback then steps.sortBy(-_.position).find(_.status == StepState.Reverting)
    else steps.sortBy(_.position).find(s => active(s.status))

  /** ノードへの指示. 実行中のデプロイで、そのノードの番のときだけ. */
  def assignment(d: Deployment, steps: List[Step], node: UUID): Option[Assignment] =
    if d.status != DeployState.Running then None
    else
      current(d.rollback, steps).filter(_.nodeId == node).flatMap { s =>
        if d.rollback then s.previous.map(Assignment(AgentAction.Revert, d.id, _))
        else Some(Assignment(AgentAction.Deploy, d.id, d.releaseId))
      }

  /** 始めるときの手順（ノードの位置の順. previous は今ノードに置かれている版）. */
  def start(nodes: List[(UUID, Option[UUID])]): List[Step] =
    nodes.zipWithIndex.map { case ((id, cur), i) => Step(id, i + 1, StepState.Waiting, cur) }

  /** ノードの報告を当てはめる. そのノードの番でなければ None（古い報告・ほかのノードの報告は捨てる）. */
  def report(d: Deployment, steps: List[Step], node: UUID, outcome: NodeOutcome): Option[Progress] =
    if d.status != DeployState.Running then None
    else
      current(d.rollback, steps).filter(_.nodeId == node).map { s =>
        if d.rollback then reverted(steps, s, outcome) else deployed(steps, s, outcome)
      }

  private def replace(steps: List[Step], s: Step): List[Step] = steps.map(x => if x.nodeId == s.nodeId then s else x)

  private def deployed(steps: List[Step], s: Step, outcome: NodeOutcome): Progress = outcome match {
    case NodeOutcome.Succeeded =>
      val next = replace(steps, s.copy(status = StepState.Succeeded, message = None))
      if next.forall(_.status == StepState.Succeeded) then Progress(DeployState.Succeeded, false, next, None)
      else Progress(DeployState.Running, false, next, None)
    case NodeOutcome.Failed(rolledBack, m) =>
      val failed = s.copy(status = if rolledBack then StepState.RolledBack else StepState.Failed, message = Some(m))
      // 残りは飛ばし、置き終えたノードは（戻す先があれば）戻す
      val next = steps.map { x =>
        if x.nodeId == s.nodeId then failed
        else if active(x.status) then x.copy(status = StepState.Skipped)
        else if x.status == StepState.Succeeded && x.previous.isDefined then x.copy(status = StepState.Reverting)
        else x
      }
      val msg = s"ノード ${s.position} 台目で失敗しました: $m"
      if next.exists(_.status == StepState.Reverting) then
        Progress(DeployState.Running, true, next, Some(msg + "。置き終えたノードを前の版に戻しています"))
      else Progress(settle(next), true, next, Some(msg))
  }

  private def reverted(steps: List[Step], s: Step, outcome: NodeOutcome): Progress = {
    val done = outcome match {
      case NodeOutcome.Succeeded => s.copy(status = StepState.Reverted)
      case NodeOutcome.Failed(_, m) => s.copy(status = StepState.Failed, message = Some(s"前の版に戻せませんでした: $m"))
    }
    val next = replace(steps, done)
    if next.exists(_.status == StepState.Reverting) then Progress(DeployState.Running, true, next, None)
    else Progress(settle(next), true, next, None)
  }

  /** 戻し終えたときの状態: 置いたノードがすべて前の版に戻っていれば切り戻し済み、そうでなければ失敗. */
  private def settle(steps: List[Step]): String =
    if steps.forall(s => Set(StepState.RolledBack, StepState.Reverted, StepState.Skipped)(s.status)) then
      DeployState.RolledBack
    else DeployState.Failed

  /** 取り消したときの手順（待っているノードは飛ばす. 動いているノードの報告は、記録だけして状態は変えない）. */
  def cancel(steps: List[Step]): List[Step] =
    steps.map(s => if s.status == StepState.Waiting then s.copy(status = StepState.Skipped) else s)

  // ---------------------------------------------------------------- 承認

  /**
   * 承認できるか. Left は理由. 承認は画面のセッションからだけ（API キー・デプロイトークン・MCP では承認しない）、
   * プロジェクトの管理者だけ、承認待ちのものだけ. 2 人の目の配置先では、依頼した本人は承認できない.
   */
  def canApprove(d: Deployment,
                 target: Target,
                 approver: UUID,
                 isSession: Boolean,
                 isManager: Boolean): Either[ErrorCode, Unit] =
    if !isSession then Left(ErrorCode.ApproveSessionOnly)
    else if !isManager then Left(ErrorCode.ProjectForbidden)
    else if d.status != DeployState.Pending then Left(ErrorCode.DeploymentNotPending)
    else if target.twoPerson && d.requestedBy.contains(approver) then Left(ErrorCode.SelfApproval)
    else Right(())

  /** 配置先の設定の変更が、承認を弱めるか（承認を要らなくする・2 人の目を外す）. */
  def weakens(current: Target, requiresApproval: Boolean, twoPerson: Boolean): Boolean =
    (current.requiresApproval && !requiresApproval) || (current.twoPerson && !twoPerson)

  /** 依頼したときの最初の状態（承認が要る配置先なら承認待ち）. */
  def initial(target: Target): String = if target.requiresApproval then DeployState.Pending else DeployState.Approved
}
