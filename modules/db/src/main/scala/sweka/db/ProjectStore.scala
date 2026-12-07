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

/** プロジェクト・管理者・デプロイトークン・環境. */
final class ProjectStore(xa: Transactor[IO]) extends TxStore(xa) {

  // ---------------------------------------------------------------- プロジェクト

  private val projectCols = fr"p.id, p.name, p.repo, p.hook_secret, p.created_at"

  def create(name: String, repo: String, creator: UUID): IO[Option[Project]] = tx {
    val id = UUID.randomUUID()
    sql"""insert into project (id, name, repo, created_by) values ($id, $name, $repo, $creator)
          on conflict (name) do nothing returning id, name, repo, hook_secret, created_at""".query[Project].option
      .flatTap(_.traverse_(_ => sql"insert into project_admin (project_id, user_id) values ($id, $creator)".update.run))
  }

  def find(name: String): IO[Option[Project]] =
    tx((fr"select" ++ projectCols ++ fr"from project p where p.name = $name").query[Project].option)

  def findById(id: UUID): IO[Option[Project]] =
    tx((fr"select" ++ projectCols ++ fr"from project p where p.id = $id").query[Project].option)

  /** 一覧（名前の順）. 見ている人が管理者か・環境の数・承認待ちのデプロイの数も. */
  def list(viewer: UUID): IO[List[(Project, Boolean, Int, Int)]] = tx(
    (fr"select" ++ projectCols ++
      fr""", exists (select 1 from project_admin a where a.project_id = p.id and a.user_id = $viewer),
           (select count(*)::int from env e where e.project_id = p.id),
           (select count(*)::int from deployment d where d.project_id = p.id and d.status = 'pending')
          from project p order by p.name""").query[(Project, Boolean, Int, Int)].to[List]
  )

  def setRepo(id: UUID, repo: String): IO[Unit] =
    tx(sql"update project set repo = $repo where id = $id".update.run.void)

  def setHookSecret(id: UUID, secret: Option[String]): IO[Unit] =
    tx(sql"update project set hook_secret = $secret where id = $id".update.run.void)

  /** 消す（環境が残っていれば false）. */
  def delete(id: UUID): IO[Boolean] = tx(
    sql"select count(*) from env where project_id = $id".query[Long].unique.flatMap {
      case 0 => sql"delete from project where id = $id".update.run.map(_ > 0)
      case _ => false.pure[ConnectionIO]
    }
  )

  // ---------------------------------------------------------------- 管理者

  def isAdmin(projectId: UUID, userId: UUID): IO[Boolean] = tx(
    sql"select exists (select 1 from project_admin where project_id = $projectId and user_id = $userId)".query[Boolean]
      .unique
  )

  def admins(projectId: UUID): IO[List[UserBrief]] = tx(
    sql"""select u.id, u.name, u.avatar_url from project_admin a join app_user u on u.id = a.user_id
          where a.project_id = $projectId order by u.name""".query[UserBrief].to[List]
  )

  /** 管理者を置き換える. 知らないユーザーが含まれていれば false（変えない）. */
  def setAdmins(projectId: UUID, userIds: List[UUID]): IO[Boolean] = tx {
    val ids = userIds.distinct
    ids.traverse(u => sql"select exists (select 1 from app_user where id = $u and not disabled)".query[Boolean].unique)
      .flatMap { found =>
        if !found.forall(identity) then false.pure[ConnectionIO]
        else
          sql"delete from project_admin where project_id = $projectId".update.run *>
            ids.traverse_(u =>
              sql"insert into project_admin (project_id, user_id) values ($projectId, $u)".update.run
            ).as(true)
      }
  }

  // ---------------------------------------------------------------- デプロイトークン

  def createToken(projectId: UUID, name: String, prefix: String, hash: Array[Byte], by: UUID): IO[DeployTokenDto] =
    tx(
      sql"""insert into deploy_token (id, project_id, name, prefix, token_hash, created_by)
          values (${UUID.randomUUID()}, $projectId, $name, $prefix, $hash, $by) returning id""".query[UUID].unique
        .flatMap(id => tokensC(projectId).map(_.find(_.id == id).get))
    )

  private def tokensC(projectId: UUID): ConnectionIO[List[DeployTokenDto]] =
    sql"""select t.id, t.name, t.prefix, t.created_at, u.id, u.name, u.avatar_url, t.last_used_at
          from deploy_token t left join app_user u on u.id = t.created_by
          where t.project_id = $projectId and t.revoked_at is null order by t.created_at desc"""
      .query[(UUID, String, String, Instant, Option[UUID], Option[String], Option[String], Option[Instant])]
      .map((id, n, p, c, ui, un, ua, l) => DeployTokenDto(id, n, p, c, (ui, un).mapN(UserBrief(_, _, ua)), l)).to[List]

  def tokens(projectId: UUID): IO[List[DeployTokenDto]] = tx(tokensC(projectId))

  def countTokens(projectId: UUID): IO[Int] =
    tx(
      sql"select count(*)::int from deploy_token where project_id = $projectId and revoked_at is null".query[Int].unique
    )

  def revokeToken(projectId: UUID, id: UUID): IO[Boolean] = tx(
    sql"update deploy_token set revoked_at = now() where id = $id and project_id = $projectId and revoked_at is null"
      .update.run.map(_ > 0)
  )

  /** 有効なトークン. 最終使用日時は1分単位で記録する. */
  def findToken(hash: Array[Byte], now: Instant): IO[Option[DeployToken]] = tx(
    sql"select id, project_id, name from deploy_token where token_hash = $hash and revoked_at is null"
      .query[DeployToken].option.flatTap(_.traverse_(t =>
        sql"""update deploy_token set last_used_at = $now
              where id = ${t.id} and (last_used_at is null or last_used_at < $now - interval '1 minute')""".update.run
      ))
  )

  // ---------------------------------------------------------------- 環境

  private val envCols =
    fr"""e.id, e.project_id, p.name, e.name, e.status, e.host_port, e.secret, e.version, e.sha, e.ref,
    e.message, e.spec, e.created_at, e.deployed_at, e.last_access_at"""

  private type EnvRow = (
    UUID,
    UUID,
    String,
    String,
    String,
    Int,
    String,
    Option[String],
    Option[String],
    Option[String],
    Option[String],
    Option[Json],
    Instant,
    Option[Instant],
    Option[Instant]
  )

  private def toEnv(r: EnvRow): Env =
    Env(
      r._1,
      r._2,
      r._3,
      r._4,
      r._5,
      r._6,
      r._7,
      r._8,
      r._9,
      r._10,
      r._11,
      r._12.flatMap(_.as[DeploySpec].toOption),
      r._13,
      r._14,
      r._15
    )

  private def envQuery(where: Fragment): Query0[Env] =
    (fr"select" ++ envCols ++ fr"from env e join project p on p.id = e.project_id" ++ where).query[EnvRow].map(toEnv)

  def env(projectId: UUID, name: String): IO[Option[Env]] =
    tx(envQuery(fr"where e.project_id = $projectId and e.name = $name").option)

  /** プロジェクトと環境の名前から（入口で使う）. */
  def envByNames(project: String, name: String): IO[Option[Env]] =
    tx(envQuery(fr"where p.name = $project and e.name = $name").option)

  def envById(id: UUID): IO[Option[Env]] = tx(envQuery(fr"where e.id = $id").option)

  /** 環境の一覧（project を省くとすべて. 名前の順）. */
  def envs(projectId: Option[UUID]): IO[List[Env]] =
    tx(envQuery(projectId.fold(fr"")(p => fr"where e.project_id = $p") ++ fr"order by p.name, e.name").to[List])

  def countEnvs: IO[Int] = tx(sql"select count(*)::int from env".query[Int].unique)

  /** 使っている host_port. */
  def usedPorts: IO[Set[Int]] = tx(sql"select host_port from env".query[Int].to[Set])

  /** 環境を作る（状態は deploying）. 同じ名前があれば None. */
  def createEnv(projectId: UUID, name: String, hostPort: Int, secret: String, by: String): IO[Option[UUID]] = tx(
    sql"""insert into env (id, project_id, name, status, host_port, secret, created_by)
          values (${UUID.randomUUID()}, $projectId, $name, ${EnvStatus.Deploying}, $hostPort, $secret, $by)
          on conflict (project_id, name) do nothing returning id""".query[UUID].option
  )

  def markDeploying(id: UUID, sha: Option[String], ref: Option[String]): IO[Unit] = tx(
    sql"""update env set status = ${EnvStatus.Deploying}, message = null, sha = $sha, ref = $ref where id = $id""".update.run.void
  )

  def markReady(id: UUID, version: String, spec: DeploySpec, now: Instant): IO[Unit] = tx(
    sql"""update env set status = ${EnvStatus.Ready}, message = null, version = $version, spec = ${spec.asJson},
          deployed_at = $now where id = $id""".update.run.void
  )

  /** 失敗にする. spec は読めたときだけ写す（後で DB・S3 の後始末に使う）. */
  def markFailed(id: UUID, message: String, version: Option[String], spec: Option[DeploySpec], now: Instant): IO[Unit] =
    tx(
      sql"""update env set status = ${EnvStatus.Failed}, message = $message, version = coalesce($version, version),
          spec = coalesce(${spec.map(_.asJson)}, spec), deployed_at = $now where id = $id""".update.run.void
    )

  /** 起動したとき、途中で止まった配布（deploying のまま）を失敗にする. */
  def failInterrupted(message: String): IO[Int] = tx(
    sql"update env set status = ${EnvStatus.Failed}, message = $message where status = ${EnvStatus.Deploying}".update.run
  )

  /** 入口の利用を記録する（1分単位）. */
  def touch(id: UUID, now: Instant): IO[Unit] = tx(
    sql"""update env set last_access_at = $now
          where id = $id and (last_access_at is null or last_access_at < $now - interval '1 minute')""".update.run.void
  )

  def deleteEnv(id: UUID): IO[Unit] = tx(sql"delete from env where id = $id".update.run.void)

  /** 最後の配布・利用から days 日を過ぎた環境. */
  def idleEnvs(days: Int, now: Instant): IO[List[Env]] = tx(
    envQuery(
      fr"""where greatest(e.created_at, coalesce(e.deployed_at, e.created_at), coalesce(e.last_access_at, e.created_at))
             < $now - make_interval(days => $days) and e.status <> ${EnvStatus.Deploying}"""
    ).to[List]
  )
}
