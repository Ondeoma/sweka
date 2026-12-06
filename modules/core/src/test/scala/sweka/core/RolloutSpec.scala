package sweka.core

import sweka.shared.{AgentAction, DeployState, StepState}

import java.time.Instant
import java.util.UUID

/** デプロイの進め方（1 台ずつ・失敗したら戻す）と承認の決まり. */
class RolloutSpec extends munit.FunSuite {

  private val rel = UUID.randomUUID()
  private val old = UUID.randomUUID()
  private val (n1, n2, n3) = (UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
  private val requester = UUID.randomUUID()

  private def deployment(status: String = DeployState.Running, rollback: Boolean = false) =
    Deployment(
      UUID.randomUUID(),
      UUID.randomUUID(),
      1,
      UUID.randomUUID(),
      rel,
      status,
      rollback,
      false,
      Some(requester),
      "依頼した人"
    )

  private def target(approval: Boolean = true, two: Boolean = false) =
    Target(UUID.randomUUID(), UUID.randomUUID(), "production", approval, two, None, Instant.now())

  private val start = Rollout.start(List(n1 -> Some(old), n2 -> Some(old), n3 -> Some(old)))

  /** 報告を当てはめて、次の状態へ. */
  private def step(d: Deployment, steps: List[Step], node: UUID, o: NodeOutcome): (Deployment, List[Step]) = {
    val p = Rollout.report(d, steps, node, o).getOrElse(fail(s"$node の番ではありません"))
    (d.copy(status = p.status, rollback = p.rollback), p.steps)
  }

  test("ノードは 1 台ずつ、位置の順に置く. 前のノードが成功してから次") {
    val d = deployment()
    assertEquals(Rollout.assignment(d, start, n1).map(_.action), Some(AgentAction.Deploy))
    assertEquals(Rollout.assignment(d, start, n2), None)
    assertEquals(Rollout.report(d, start, n2, NodeOutcome.Succeeded), None, "番でないノードの報告は捨てる")
    val (d1, s1) = step(d, start, n1, NodeOutcome.Succeeded)
    assertEquals(d1.status, DeployState.Running)
    assertEquals(Rollout.assignment(d1, s1, n1), None)
    assertEquals(Rollout.assignment(d1, s1, n2).map(_.release), Some(rel))
    val (d2, s2) = step(d1, s1, n2, NodeOutcome.Succeeded)
    val (d3, s3) = step(d2, s2, n3, NodeOutcome.Succeeded)
    assertEquals(d3.status, DeployState.Succeeded)
    assert(s3.forall(_.status == StepState.Succeeded))
    assertEquals(Rollout.assignment(d3, s3, n3), None, "終わったら指示しない")
  }

  test("途中で失敗したら残りは飛ばし、置き終えたノードを逆の順に前の版へ戻す. 戻し終えたら切り戻し済み") {
    val (d1, s1) = step(deployment(), start, n1, NodeOutcome.Succeeded)
    val (d2, s2) = step(d1, s1, n2, NodeOutcome.Succeeded)
    val (d3, s3) = step(d2, s2, n3, NodeOutcome.Failed(rolledBack = true, "health が通りません"))
    assertEquals((d3.status, d3.rollback), (DeployState.Running, true))
    assertEquals(s3.map(_.status), List(StepState.Reverting, StepState.Reverting, StepState.RolledBack))
    // 後ろのノードから戻す. 戻す先は始めたときの版
    assertEquals(Rollout.assignment(d3, s3, n1), None)
    assertEquals(Rollout.assignment(d3, s3, n2).map(a => (a.action, a.release)), Some((AgentAction.Revert, old)))
    val (d4, s4) = step(d3, s3, n2, NodeOutcome.Succeeded)
    val (d5, s5) = step(d4, s4, n1, NodeOutcome.Succeeded)
    assertEquals(d5.status, DeployState.RolledBack)
    assertEquals(s5.map(_.status), List(StepState.Reverted, StepState.Reverted, StepState.RolledBack))
  }

  test("最初のノードで失敗して戻せたら切り戻し済み. 戻せなければ失敗. 戻す先の無いノードがあれば失敗") {
    val (a, sa) = step(deployment(), start, n1, NodeOutcome.Failed(rolledBack = true, "x"))
    assertEquals(a.status, DeployState.RolledBack)
    assertEquals(sa.map(_.status), List(StepState.RolledBack, StepState.Skipped, StepState.Skipped))
    val (b, _) = step(deployment(), start, n1, NodeOutcome.Failed(rolledBack = false, "x"))
    assertEquals(b.status, DeployState.Failed)
    // はじめてのデプロイ（戻す先が無い）で 2 台目が失敗: 1 台目は戻せない
    val fresh = Rollout.start(List(n1 -> None, n2 -> None))
    val (c1, sc1) = step(deployment(), fresh, n1, NodeOutcome.Succeeded)
    val (c2, sc2) = step(c1, sc1, n2, NodeOutcome.Failed(rolledBack = false, "x"))
    assertEquals(c2.status, DeployState.Failed)
    assertEquals(sc2.head.status, StepState.Succeeded)
  }

  test("戻すのに失敗したら失敗") {
    val (d1, s1) = step(deployment(), start, n1, NodeOutcome.Succeeded)
    val (d2, s2) = step(d1, s1, n2, NodeOutcome.Failed(rolledBack = true, "x"))
    val (d3, s3) = step(d2, s2, n1, NodeOutcome.Failed(rolledBack = false, "y"))
    assertEquals(d3.status, DeployState.Failed)
    assertEquals(s3.head.status, StepState.Failed)
  }

  test("実行中でなければ指示も報告も受け付けない. 取り消すと待っているノードは飛ばす") {
    val d = deployment(DeployState.Cancelled)
    assertEquals(Rollout.assignment(d, start, n1), None)
    assertEquals(Rollout.report(d, start, n1, NodeOutcome.Succeeded), None)
    assertEquals(Rollout.cancel(start).map(_.status).distinct, List(StepState.Skipped))
  }

  test("承認: 画面のセッションから、プロジェクトの管理者だけが、承認待ちのものを. 2 人の目なら依頼した本人は不可") {
    val pending = deployment(DeployState.Pending)
    val other = UUID.randomUUID()
    assertEquals(Rollout.canApprove(pending, target(), other, isSession = true, isManager = true), Right(()))
    assertEquals(
      Rollout.canApprove(pending, target(), other, isSession = false, isManager = true),
      Left(ErrorCode.ApproveSessionOnly)
    )
    assertEquals(
      Rollout.canApprove(pending, target(), other, isSession = true, isManager = false),
      Left(ErrorCode.ProjectForbidden)
    )
    assertEquals(Rollout.canApprove(pending, target(), requester, isSession = true, isManager = true), Right(()))
    assertEquals(
      Rollout.canApprove(pending, target(two = true), requester, isSession = true, isManager = true),
      Left(ErrorCode.SelfApproval)
    )
    assertEquals(
      Rollout.canApprove(deployment(DeployState.Approved), target(), other, isSession = true, isManager = true),
      Left(ErrorCode.DeploymentNotPending)
    )
    assertEquals(Rollout.initial(target(approval = true)), DeployState.Pending)
    assertEquals(Rollout.initial(target(approval = false)), DeployState.Approved)
  }
}
