package sweka.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import doobie.postgres.circe.jsonb.implicits.*
import io.circe.Json
import io.circe.syntax.*
import sweka.core.*
import sweka.shared.*

import java.time.Instant
import java.util.UUID

/** デプロイの一覧・詳細の行（DTO を作るための、配置先の名前・リリースの番号つき）. */
final case class DeploymentRow(d: Deployment,
                               project: String,
                               target: String,
                               release: ReleaseRef,
                               requestedVia: String,
                               approvedLabel: Option[String],
                               approvedAt: Option[Instant],
                               cancelledLabel: Option[String],
                               message: Option[String],
                               note: Option[String],
                               createdAt: Instant,
                               startedAt: Option[Instant],
                               finishedAt: Option[Instant])

/** 手順の行（ノードの名前・時刻つき）. */
final case class StepRow(step: Step, node: String, startedAt: Option[Instant], finishedAt: Option[Instant])

/** リリース・配置先・ノード・デプロイ（デプロイの窓口）. 配置先の stui の受信 Webhook の URL は box で暗号化して持つ（[[Secrets]]）. */
final class DeployStore(xa: Transactor[IO], box: sbirds.auth.SecretBox) extends TxStore(xa) {

  // ---------------------------------------------------------------- リリース

  private val releaseCols =
    fr"""r.id, r.project_id, r.number, r.sha, r.ref, r.sha256, r.size, r.spec, r.source_env, r.note, r.created_label,
         r.created_at, r.purged_at"""

  private type ReleaseRow = (
    UUID,
    UUID,
    Int,
    Option[String],
    Option[String],
    String,
    Long,
    Json,
    Option[String],
    Option[String],
    String,
    Instant,
    Option[Instant]
  )

  private def toRelease(r: ReleaseRow): Release =
    Release(r._1, r._2, r._3, r._4, r._5, r._6, r._7, r._8.as[DeploySpec].toOption, r._9, r._10, r._11, r._12, r._13)

  private def releaseQuery(where: Fragment): Query0[Release] =
    (fr"select" ++ releaseCols ++ fr"from release r" ++ where).query[ReleaseRow].map(toRelease)

  /** リリースを記録する（番号はプロジェクトの中で 1 つずつ増やす）. */
  def createRelease(id: UUID,
                    projectId: UUID,
                    sha: Option[String],
                    ref: Option[String],
                    sha256: String,
                    size: Long,
                    spec: DeploySpec,
                    sourceEnv: Option[String],
                    note: Option[String],
                    by: Option[UUID],
                    label: String,
                    via: String): IO[Release] = tx {
    for {
      n <- sql"update project set release_seq = release_seq + 1 where id = $projectId returning release_seq".query[Int]
        .unique
      _ <-
        sql"""insert into release (id, project_id, number, sha, ref, sha256, size, spec, source_env, note, created_by,
                   created_label, created_via)
                 values ($id, $projectId, $n, $sha, $ref, $sha256, $size, ${spec.asJson}, $sourceEnv, $note, $by, $label, $via)""".update.run
      r <- releaseQuery(fr"where r.id = $id").unique
    } yield r
  }

  /** 同じ中身（SHA-256）の、片付けていないリリース（同じ版を二度リリースにしない）. */
  def releaseBySha256(projectId: UUID, sha256: String): IO[Option[Release]] =
    tx(releaseQuery(
      fr"where r.project_id = $projectId and r.sha256 = $sha256 and r.purged_at is null order by r.number desc limit 1"
    ).option)

  def release(projectId: UUID, number: Int): IO[Option[Release]] =
    tx(releaseQuery(fr"where r.project_id = $projectId and r.number = $number").option)

  def releaseById(id: UUID): IO[Option[Release]] = tx(releaseQuery(fr"where r.id = $id").option)

  def releases(projectId: UUID, limit: Int): IO[List[Release]] =
    tx(releaseQuery(fr"where r.project_id = $projectId order by r.number desc limit $limit").to[List])

  /**
   * 片付けてよいリリース: プロジェクトごとに新しい keep 個より古く、どのノードにも置かれておらず、
   * 終わっていないデプロイ（承認待ち・承認済み・実行中）にも、実行中のデプロイの戻す先にも使われていないもの.
   */
  def purgeCandidates(keep: Int): IO[List[Release]] = tx(
    releaseQuery(fr"""where r.purged_at is null
        and r.number <= (select max(x.number) from release x where x.project_id = r.project_id) - $keep
        and not exists (select 1 from deploy_node n where n.current_release = r.id)
        and not exists (select 1 from deployment d where d.release_id = r.id
                          and d.status in ('pending', 'approved', 'running'))
        and not exists (select 1 from deployment_step s join deployment d on d.id = s.deployment_id
                          where s.previous_release = r.id and d.status = 'running')
        order by r.project_id, r.number""").to[List]
  )

  def markPurged(id: UUID, now: Instant): IO[Unit] =
    tx(sql"update release set purged_at = $now where id = $id".update.run.void)

  // ---------------------------------------------------------------- 配置先

  private val targetCols =
    fr"t.id, t.project_id, t.name, t.requires_approval, t.two_person, t.stui_hook, t.stui_hook_enc, t.created_at"

  private type TargetRow = (UUID, UUID, String, Boolean, Boolean, Option[String], Option[String], Instant)

  /** stui の受信 Webhook の URL は開いて渡す（開けなければ無いものとする. 起動のときの書き直しが SBL-9601 で知らせる）. */
  private def toTarget(r: TargetRow): Target =
    Target(r._1, r._2, r._3, r._4, r._5, box.reveal(r._7, r._6, Secrets.TargetHook.context(r._1)), r._8)

  private def hookEnc(id: UUID, hook: Option[String]): Option[String] =
    hook.map(box.encrypt(_, Secrets.TargetHook.context(id)))

  def createTarget(projectId: UUID, name: String, approval: Boolean, twoPerson: Boolean, hook: Option[String])
    : IO[Option[Target]] = {
    val id = UUID.randomUUID()
    tx(
      sql"""insert into deploy_target (id, project_id, name, requires_approval, two_person, stui_hook_enc)
            values ($id, $projectId, $name, $approval, $twoPerson, ${hookEnc(id, hook)})
            on conflict (project_id, name) do nothing
            returning id, project_id, name, requires_approval, two_person, stui_hook, stui_hook_enc, created_at"""
        .query[TargetRow].map(toTarget).option
    )
  }

  def updateTarget(id: UUID, approval: Boolean, twoPerson: Boolean, hook: Option[String]): IO[Unit] = tx(
    sql"""update deploy_target set requires_approval = $approval, two_person = $twoPerson, stui_hook = null,
          stui_hook_enc = ${hookEnc(id, hook)} where id = $id""".update.run.void
  )

  /** 消す（終わっていないデプロイがあれば false）. */
  def deleteTarget(id: UUID): IO[Boolean] = tx(
    sql"""select exists (select 1 from deployment where target_id = $id and status in ('pending', 'approved', 'running'))"""
      .query[Boolean].unique.flatMap {
        case true => false.pure[ConnectionIO]
        case false => sql"delete from deploy_target where id = $id".update.run.map(_ > 0)
      }
  )

  def target(projectId: UUID, name: String): IO[Option[Target]] =
    tx((fr"select" ++ targetCols ++ fr"from deploy_target t where t.project_id = $projectId and t.name = $name")
      .query[TargetRow].map(toTarget).option)

  def targetById(id: UUID): IO[Option[Target]] =
    tx((fr"select" ++ targetCols ++ fr"from deploy_target t where t.id = $id").query[TargetRow].map(toTarget).option)

  /** ID の配置先（まとめて読む）. */
  def targetsById(ids: List[UUID]): IO[Map[UUID, Target]] =
    ids.distinct.toNel.fold(IO.pure(Map.empty[UUID, Target]))(nel =>
      tx((fr"select" ++ targetCols ++ fr"from deploy_target t where" ++ Fragments.in(fr"t.id", nel))
        .query[TargetRow].map(toTarget).to[List].map(_.map(t => t.id -> t).toMap))
    )

  def targets(projectId: UUID): IO[List[Target]] =
    tx((fr"select" ++ targetCols ++ fr"from deploy_target t where t.project_id = $projectId order by t.name")
      .query[TargetRow].map(toTarget).to[List])

  def countTargets(projectId: UUID): IO[Int] =
    tx(sql"select count(*)::int from deploy_target where project_id = $projectId".query[Int].unique)

  /** 配置先ごとの、最後に成功したデプロイのリリース. */
  def currentReleases(projectId: UUID): IO[Map[UUID, ReleaseRef]] = tx(
    sql"""select distinct on (d.target_id) d.target_id, r.id, r.number, r.sha
          from deployment d join release r on r.id = d.release_id
          where d.project_id = $projectId and d.status = 'succeeded'
          order by d.target_id, d.finished_at desc""".query[(UUID, UUID, Int, Option[String])].to[List]
      .map(_.map((t, i, n, s) => t -> ReleaseRef(i, n, s)).toMap)
  )

  // ---------------------------------------------------------------- ノード

  def createNode(targetId: UUID, name: String, prefix: String, hash: Array[Byte]): IO[Option[UUID]] = tx(
    sql"""insert into deploy_node (id, target_id, name, token_prefix, token_hash)
          values (${UUID.randomUUID()}, $targetId, $name, $prefix, $hash)
          on conflict (target_id, name) do nothing returning id""".query[UUID].option
  )

  def setNodeToken(targetId: UUID, name: String, prefix: String, hash: Array[Byte]): IO[Boolean] = tx(
    sql"""update deploy_node set token_prefix = $prefix, token_hash = $hash where target_id = $targetId and name = $name"""
      .update.run.map(_ > 0)
  )

  def deleteNode(targetId: UUID, name: String): IO[Boolean] =
    tx(sql"delete from deploy_node where target_id = $targetId and name = $name".update.run.map(_ > 0))

  def countNodes(targetId: UUID): IO[Int] =
    tx(sql"select count(*)::int from deploy_node where target_id = $targetId".query[Int].unique)

  /** 配置先のノード（名前の順. 入れ替える順）. */
  def nodes(targetIds: List[UUID]): IO[Map[UUID, List[NodeDto]]] =
    targetIds.toNel.fold(IO.pure(Map.empty[UUID, List[NodeDto]]))(ids =>
      tx(
        (fr"""select n.target_id, n.id, n.name, n.token_prefix, r.id, r.number, r.sha, n.current_label, n.agent_version,
                     n.last_seen_at
              from deploy_node n left join release r on r.id = n.current_release
              where""" ++ Fragments.in(fr"n.target_id", ids) ++ fr"order by n.name")
          .query[(
            UUID,
            UUID,
            String,
            String,
            Option[UUID],
            Option[Int],
            Option[String],
            Option[String],
            Option[String],
            Option[Instant]
          )]
          .to[List].map(_.groupMap(_._1)(r =>
            NodeDto(
              r._2,
              r._3,
              Some(r._4),
              (r._5, r._6).mapN(ReleaseRef(_, _, r._7)),
              r._8,
              r._9,
              r._10
            )
          ))
      )
    )

  /** トークンのハッシュからノード（agent の認証）. */
  def nodeByToken(hash: Array[Byte]): IO[Option[Node]] = tx(
    sql"""select n.id, n.target_id, t.project_id, n.name from deploy_node n join deploy_target t on t.id = n.target_id
          where n.token_hash = $hash""".query[Node].option
  )

  /**
   * ハートビート: 最後に見えた時刻（1分単位）・agent の版・今の版を記録する.
   * 今の版が、このノードに置く指示を出したことのあるリリース（か、すでに結び付けているもの）なら、そのリリースに結び付ける
   * （結び付けた版は「戻す先」になり、agent が取り出せるので、ほかのリリースの ID を名乗らせない）.
   */
  def heartbeat(node: Node, current: Option[String], version: Option[String], now: Instant): IO[Unit] = tx {
    val rel = current.flatMap(uuidOpt)
    for {
      known <- rel.flatTraverse(r =>
        sql"""select r.id from release r where r.id = $r and r.project_id = ${node.projectId} and (
                exists (select 1 from deployment_step s join deployment d on d.id = s.deployment_id
                        where s.node_id = ${node.id} and d.release_id = r.id)
                or exists (select 1 from deploy_node n where n.id = ${node.id} and n.current_release = r.id))"""
          .query[UUID].option
      )
      _ <- sql"""update deploy_node set current_release = $known, current_label = ${current.map(_.take(100))},
                   agent_version = coalesce(${version.map(_.take(50))}, agent_version),
                   last_seen_at = case when last_seen_at is null or last_seen_at < $now - interval '1 minute' then $now
                                  else last_seen_at end
                 where id = ${node.id}""".update.run
    } yield ()
  }

  // ---------------------------------------------------------------- デプロイ

  private val deploymentCols =
    fr"""d.id, d.project_id, d.number, d.target_id, d.release_id, d.status, d.rollback, d.needs_approval, d.requested_by,
         d.requested_label, p.name, t.name, r.id, r.number, r.sha, d.requested_via, d.approved_label, d.approved_at,
         d.cancelled_label, d.message, d.note, d.created_at, d.started_at, d.finished_at"""

  private def deploymentQuery(where: Fragment): Query0[DeploymentRow] =
    (fr"select" ++ deploymentCols ++
      fr"""from deployment d join project p on p.id = d.project_id join deploy_target t on t.id = d.target_id
           join release r on r.id = d.release_id""" ++ where)
      .query[(
        Deployment,
        String,
        String,
        ReleaseRef,
        String,
        Option[String],
        Option[Instant],
        Option[String],
        Option[String],
        Option[String],
        Instant,
        Option[Instant],
        Option[Instant]
      )].map(DeploymentRow.apply.tupled)

  private def deploymentC(id: UUID): ConnectionIO[Option[Deployment]] =
    sql"""select id, project_id, number, target_id, release_id, status, rollback, needs_approval, requested_by,
                 requested_label from deployment where id = $id for update""".query[Deployment].option

  def createDeployment(projectId: UUID,
                       targetId: UUID,
                       releaseId: UUID,
                       status: String,
                       by: Option[UUID],
                       label: String,
                       via: String,
                       note: Option[String]): IO[DeploymentRow] = tx {
    val id = UUID.randomUUID()
    for {
      n <- sql"update project set deploy_seq = deploy_seq + 1 where id = $projectId returning deploy_seq".query[Int]
        .unique
      _ <- sql"""insert into deployment (id, project_id, number, target_id, release_id, status, needs_approval,
                   requested_by, requested_label, requested_via, note)
                 values ($id, $projectId, $n, $targetId, $releaseId, $status, ${status == DeployState.Pending}, $by,
                   $label, $via, $note)""".update.run
      d <- deploymentQuery(fr"where d.id = $id").unique
    } yield d
  }

  def deployment(projectId: UUID, number: Int): IO[Option[DeploymentRow]] =
    tx(deploymentQuery(fr"where d.project_id = $projectId and d.number = $number").option)

  def deploymentById(id: UUID): IO[Option[DeploymentRow]] = tx(deploymentQuery(fr"where d.id = $id").option)

  /** 一覧（新しい順）. target で配置先を、active で終わっていないものだけに絞る. */
  def deployments(projectId: UUID, target: Option[UUID], active: Boolean, limit: Int): IO[List[DeploymentRow]] = tx(
    deploymentQuery(
      fr"where d.project_id = $projectId" ++ target.fold(Fragment.empty)(t => fr"and d.target_id = $t") ++
        (if active then fr"and d.status in ('pending', 'approved', 'running')" else Fragment.empty) ++
        fr"order by d.number desc limit $limit"
    ).to[List]
  )

  /** すべてのプロジェクトの承認待ち（プロジェクトの名前・番号の順）. */
  def pendingAll: IO[List[DeploymentRow]] =
    tx(deploymentQuery(fr"where d.status = ${DeployState.Pending} order by p.name, d.number").to[List])

  /** 手順（デプロイごと. 位置の順）. */
  def steps(ids: List[UUID]): IO[Map[UUID, List[StepRow]]] =
    ids.toNel.fold(IO.pure(Map.empty[UUID, List[StepRow]]))(nel =>
      tx(
        (fr"""select s.deployment_id, s.node_id, s.position, s.status, s.previous_release, s.message, s.node_name,
                     s.started_at, s.finished_at
              from deployment_step s where""" ++ Fragments.in(fr"s.deployment_id", nel) ++ fr"order by s.position")
          .query[(
            UUID,
            UUID,
            Int,
            String,
            Option[UUID],
            Option[String],
            String,
            Option[Instant],
            Option[Instant]
          )]
          .to[List].map(_.groupMap(_._1)(r => StepRow(Step(r._2, r._3, r._4, r._5, r._6), r._7, r._8, r._9)))
      )
    )

  /** 承認する（承認待ちのときだけ. 承認したら true）. */
  def approve(id: UUID, by: UUID, label: String, now: Instant): IO[Boolean] = tx(
    sql"""update deployment set status = ${DeployState.Approved}, approved_by = $by, approved_label = $label,
          approved_at = $now where id = $id and status = ${DeployState.Pending}""".update.run.map(_ > 0)
  )

  /** 同じ配置先で、承認済みのまま待っている古いデプロイを取り消す（新しいデプロイに置き換える）. */
  def supersede(targetId: UUID, newer: UUID, number: Int, now: Instant): IO[List[UUID]] = tx(
    sql"""update deployment set status = ${DeployState.Cancelled}, finished_at = $now,
          message = ${s"新しいデプロイ（#$number）に置き換えたため取り消しました"}
          where target_id = $targetId and id <> $newer and status = ${DeployState.Approved}
            and created_at < (select created_at from deployment where id = $newer)
          returning id""".query[UUID].to[List]
  )

  /**
   * 配置先で次のデプロイを始める: 動いているものが無ければ、いちばん古い承認済みのものを実行中にし、ノードごとの手順を作る.
   * ノードが無ければ失敗にする. 始めた（か失敗にした）デプロイを返す.
   */
  def startNext(targetId: UUID, now: Instant): IO[Option[UUID]] = tx {
    // 配置先の行を押さえて、同じ配置先で同時に 2 つ始めない
    sql"select id from deploy_target where id = $targetId for update".query[UUID].option.flatMap {
      case None => none[UUID].pure[ConnectionIO]
      case Some(_) =>
        sql"select exists (select 1 from deployment where target_id = $targetId and status = ${DeployState.Running})"
          .query[Boolean].unique.flatMap {
            case true => none[UUID].pure[ConnectionIO]
            case false =>
              sql"""select id from deployment where target_id = $targetId and status = ${DeployState.Approved}
                    order by created_at limit 1""".query[UUID].option.flatMap {
                case None => none[UUID].pure[ConnectionIO]
                case Some(id) =>
                  sql"select id, name, current_release from deploy_node where target_id = $targetId order by name"
                    .query[(UUID, String, Option[UUID])].to[List].flatMap {
                      case Nil =>
                        sql"""update deployment set status = ${DeployState.Failed}, started_at = $now, finished_at = $now,
                              message = ${ErrorCode.TargetNoNodes.message} where id = $id""".update.run.as(Some(id))
                      case nodes =>
                        val names = nodes.map(n => n._1 -> n._2).toMap
                        val steps = Rollout.start(nodes.map(n => (n._1, n._3)))
                        steps.traverse_(s =>
                          sql"""insert into deployment_step (deployment_id, node_id, position, node_name, status, previous_release)
                                values ($id, ${s.nodeId}, ${s.position}, ${names(
                              s.nodeId
                            )}, ${s.status}, ${s.previous})""".update.run
                        ) *> sql"""update deployment set status = ${DeployState.Running}, started_at = $now
                                   where id = $id""".update.run.as(Some(id))
                    }
              }
          }
    }
  }

  /** 実行中のデプロイで、このノードの番なら指示を返す（置く手順は「実行中」にする）. */
  def assignment(node: Node, now: Instant): IO[Option[Assignment]] = tx(
    sql"""select id from deployment where target_id = ${node.targetId} and status = ${DeployState.Running}"""
      .query[UUID].option.flatMap {
        case None => none[Assignment].pure[ConnectionIO]
        case Some(id) =>
          deploymentC(id).flatMap {
            case None => none[Assignment].pure[ConnectionIO]
            case Some(d) =>
              stepsC(id).flatMap { steps =>
                Rollout.assignment(d, steps, node.id).traverse { a =>
                  sql"""update deployment_step set status = ${StepState.Running}, started_at = $now
                        where deployment_id = $id and node_id = ${node.id} and status = ${StepState.Waiting}""".update.run
                    .as(a)
                }
              }
          }
      }
  )

  private def stepsC(id: UUID): ConnectionIO[List[Step]] =
    sql"""select node_id, position, status, previous_release, message from deployment_step
          where deployment_id = $id order by position""".query[Step].to[List]

  /**
   * ノードの報告を当てはめる. そのノードの番でなければ None（取り消したあとの報告などは、ノードの今の版だけを記録する）.
   * 置けた（戻せた）ら、ノードの今の版も変える.
   */
  def report(node: Node, deploymentId: UUID, outcome: NodeOutcome, now: Instant): IO[Option[Progress]] = tx(
    // デプロイの行を押さえてから読む（取り消し・ほかの報告と同時に当てはめない）
    sql"select id from deployment where id = $deploymentId for update".query[UUID].option *>
      deploymentC(deploymentId).flatMap {
        case Some(d) if d.projectId == node.projectId && d.targetId == node.targetId =>
          stepsC(deploymentId).flatMap { steps =>
            val action = Rollout.current(d.rollback, steps).filter(_.nodeId == node.id)
            Rollout.report(d, steps, node.id, outcome).traverse { p =>
              val placed = (outcome, action) match {
                case (NodeOutcome.Succeeded, Some(s)) => Some(if d.rollback then s.previous else Some(d.releaseId))
                case _ => None
              }
              for {
                _ <- p.steps.filter(s => steps.find(_.nodeId == s.nodeId).exists(_ != s)).traverse_ { s =>
                  // 終わった手順は終わった時刻を、戻し始めた手順は時刻を消す（戻し終えたときに付け直す）
                  val done = !Set(StepState.Waiting, StepState.Running, StepState.Reverting)(s.status)
                  sql"""update deployment_step set status = ${s.status}, message = ${s.message.map(_.take(2000))},
                      finished_at = ${Option.when(done)(now)}
                      where deployment_id = $deploymentId and node_id = ${s.nodeId}""".update.run
                }
                _ <- sql"""update deployment set status = ${p.status}, rollback = ${p.rollback},
                         message = coalesce(${p.message.map(_.take(2000))}, message),
                         finished_at = case when ${p.finished} then $now else finished_at end
                         where id = $deploymentId""".update.run
                _ <- placed.traverse_(r =>
                  sql"update deploy_node set current_release = $r, current_label = ${r.map(_.toString)} where id = ${node.id}".update.run
                )
              } yield p
            }
          }
        case _ => none[Progress].pure[ConnectionIO]
      }
  )

  /** 取り消す（終わっていないものだけ. 取り消したら true. 待っているノードは飛ばす）. */
  def cancel(id: UUID, label: String, now: Instant): IO[Boolean] = tx(
    deploymentC(id).flatMap {
      case Some(d) if !DeployState.finished(d.status) =>
        sql"""update deployment set status = ${DeployState.Cancelled}, cancelled_label = $label, finished_at = $now,
              message = ${s"$label が取り消しました"} where id = $id""".update.run *>
          sql"""update deployment_step set status = ${StepState.Skipped} where deployment_id = $id
                and status = ${StepState.Waiting}""".update.run.as(true)
      case _ => false.pure[ConnectionIO]
    }
  )

  /** このノードが今取ってよいリリース（実行中のデプロイで、このノードの番の指示にあるもの）. */
  def assignedRelease(node: Node, releaseId: UUID): IO[Boolean] = tx(
    sql"""select id from deployment where target_id = ${node.targetId} and status = ${DeployState.Running}"""
      .query[UUID].option.flatMap {
        case None => false.pure[ConnectionIO]
        case Some(id) =>
          deploymentC(id).flatMap(_.fold(false.pure[ConnectionIO])(d =>
            stepsC(id).map(steps => Rollout.assignment(d, steps, node.id).exists(_.release == releaseId))
          ))
      }
  )

  /** 終わっていないデプロイのある配置先（定期的に次を始める）. */
  def targetsWithApproved: IO[List[UUID]] =
    tx(sql"select distinct target_id from deployment where status = ${DeployState.Approved}".query[UUID].to[List])
}
