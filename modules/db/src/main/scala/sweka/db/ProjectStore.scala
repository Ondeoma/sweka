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
import sbirds.auth.Crypto
import sweka.core.*
import sweka.shared.*

import java.time.Instant
import java.util.UUID

/** 環境を作るときに当たった上限. */
enum EnvLimitHit {
  case Total, Project
}

/**
 * プロジェクト・管理者・デプロイトークン・環境. 秘密の値（Webhook の秘密・環境の乱数）は box で暗号化して持つ（[[Secrets]]）.
 */
final class ProjectStore(xa: Transactor[IO], box: sbirds.auth.SecretBox) extends TxStore(xa) {

  // ---------------------------------------------------------------- プロジェクト

  private val projectCols = fr"p.id, p.name, p.repo, p.hook_secret, p.hook_secret_enc, p.created_at"

  private type ProjectRow = (UUID, String, String, Option[String], Option[String], Instant)

  /** Webhook の秘密は開いて渡す（開けなければ無いものとする. 起動のときの書き直しが SBL-9601 で知らせる）. */
  private def toProject(r: ProjectRow): Project =
    Project(r._1, r._2, r._3, box.reveal(r._5, r._4, Secrets.ProjectHook.context(r._1)), r._6)

  def create(name: String, repo: String, creator: UUID): IO[Option[Project]] = tx {
    val id = UUID.randomUUID()
    sql"""insert into project (id, name, repo, created_by) values ($id, $name, $repo, $creator)
          on conflict (name) do nothing returning id, name, repo, hook_secret, hook_secret_enc, created_at"""
      .query[ProjectRow].map(toProject).option
      .flatTap(_.traverse_(_ => sql"insert into project_admin (project_id, user_id) values ($id, $creator)".update.run))
  }

  def find(name: String): IO[Option[Project]] =
    tx((fr"select" ++ projectCols ++ fr"from project p where p.name = $name").query[ProjectRow].map(toProject).option)

  def findById(id: UUID): IO[Option[Project]] =
    tx((fr"select" ++ projectCols ++ fr"from project p where p.id = $id").query[ProjectRow].map(toProject).option)

  /** 一覧（名前の順）. 見ている人が管理者か・環境の数・承認待ちのデプロイの数も. */
  def list(viewer: UUID): IO[List[(Project, Boolean, Int, Int)]] = tx(
    (fr"select" ++ projectCols ++
      fr""", exists (select 1 from project_admin a where a.project_id = p.id and a.user_id = $viewer),
           (select count(*)::int from env e where e.project_id = p.id),
           (select count(*)::int from deployment d where d.project_id = p.id and d.status = 'pending')
          from project p order by p.name""").query[(ProjectRow, Boolean, Int, Int)]
      .map((p, a, e, d) => (toProject(p), a, e, d)).to[List]
  )

  def setRepo(id: UUID, repo: String): IO[Unit] =
    tx(sql"update project set repo = $repo where id = $id".update.run.void)

  /** Webhook の秘密を変える（暗号化して持つ. None で消す）. */
  def setHookSecret(id: UUID, secret: Option[String]): IO[Unit] = {
    val enc = secret.map(box.encrypt(_, Secrets.ProjectHook.context(id)))
    tx(sql"update project set hook_secret = null, hook_secret_enc = $enc where id = $id".update.run.void)
  }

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

  /** その人が管理者のプロジェクト. */
  def adminOf(userId: UUID): IO[Set[UUID]] =
    tx(sql"select project_id from project_admin where user_id = $userId".query[UUID].to[Set])

  def admins(projectId: UUID): IO[List[UserBrief]] = tx(
    sql"""select u.id, u.name, u.avatar_url from project_admin a join app_user u on u.id = a.user_id
          where a.project_id = $projectId order by u.name""".query[UserBrief].to[List]
  )

  /** 管理者を置き換える. 知らないユーザー（無効にした人を含む）が含まれていれば false（変えない）. */
  def setAdmins(projectId: UUID, userIds: List[UUID]): IO[Boolean] = tx {
    val ids = userIds.distinct
    (fr"select count(*)::int from app_user u where id = any(${ids.toArray}) and" ++ UserStore.usable("u")).query[
      Int
    ].unique.flatMap {
      found =>
        if found != ids.size then false.pure[ConnectionIO]
        else
          sql"delete from project_admin where project_id = $projectId".update.run *>
            sql"""insert into project_admin (project_id, user_id) select $projectId, u from unnest(${ids.toArray}) as u"""
              .update.run.as(true)
    }
  }

  // ---------------------------------------------------------------- デプロイトークン

  /**
   * 発行する. scopes は範囲（preview・release・deploy・deploy:<配置先>・gateway）、envPrefix は扱える環境の名前の頭.
   * envName・expires は入口の短命のトークン（1 つの環境だけ・期限付き. 一覧には出さない）.
   */
  def createToken(projectId: UUID,
                  name: String,
                  prefix: String,
                  hash: Array[Byte],
                  by: Option[UUID],
                  scopes: List[String],
                  envPrefix: Option[String] = None,
                  envName: Option[String] = None,
                  expires: Option[Instant] = None): IO[DeployTokenDto] =
    tx(
      sql"""insert into deploy_token (id, project_id, name, prefix, token_hash, created_by, scopes, env_prefix, env_name,
              expires_at)
          values (${UUID.randomUUID()}, $projectId, $name, $prefix, $hash, $by, ${scopes.toArray}, $envPrefix, $envName, $expires)
          returning id""".query[UUID].unique.flatMap(id => tokensC(fr"t.id = $id").map(_.head))
    )

  private def tokensC(where: Fragment): ConnectionIO[List[DeployTokenDto]] =
    (fr"""select t.id, t.name, t.prefix, t.created_at, u.id, u.name, u.avatar_url, t.last_used_at, t.scopes, t.env_prefix
          from deploy_token t left join app_user u on u.id = t.created_by where""" ++ where ++
      fr"order by t.created_at desc")
      .query[(
        UUID,
        String,
        String,
        Instant,
        Option[UUID],
        Option[String],
        Option[String],
        Option[Instant],
        List[String],
        Option[String]
      )]
      .map((id, n, p, c, ui, un, ua, l, sc, ep) =>
        DeployTokenDto(id, n, p, c, (ui, un).mapN(UserBrief(_, _, ua)), l, sc, ep)
      ).to[List]

  /** 発行済みのトークン（入口の短命のトークンは除く）. */
  def tokens(projectId: UUID): IO[List[DeployTokenDto]] =
    tx(tokensC(fr"t.project_id = $projectId and t.revoked_at is null and t.env_name is null"))

  def countTokens(projectId: UUID): IO[Int] =
    tx(
      sql"""select count(*)::int from deploy_token where project_id = $projectId and revoked_at is null
            and env_name is null""".query[Int].unique
    )

  def revokeToken(projectId: UUID, id: UUID): IO[Boolean] = tx(
    sql"update deploy_token set revoked_at = now() where id = $id and project_id = $projectId and revoked_at is null"
      .update.run.map(_ > 0)
  )

  /** 期限の切れたトークン（入口の短命のトークン）を消す. */
  def purgeExpiredTokens(now: Instant): IO[Int] =
    tx(sql"delete from deploy_token where expires_at < $now".update.run)

  /** 有効なトークン（失効・期限切れでないもの）. 最終使用日時は1分単位で記録する. 読めない範囲は無視する. */
  def findToken(hash: Array[Byte], now: Instant): IO[Option[DeployToken]] = tx(
    sql"""select id, project_id, name, scopes, env_prefix, env_name, created_by from deploy_token
          where token_hash = $hash and revoked_at is null and (expires_at is null or expires_at > $now)"""
      .query[(UUID, UUID, String, List[String], Option[String], Option[String], Option[UUID])]
      .map((id, p, n, sc, ep, en, by) => DeployToken(id, p, n, sc.flatMap(DeployScope.parse).toSet, ep, en, by))
      .option.flatTap(_.traverse_(t =>
        sql"""update deploy_token set last_used_at = $now
              where id = ${t.id} and (last_used_at is null or last_used_at < $now - interval '1 minute')""".update.run
      ))
  )

  // ---------------------------------------------------------------- 環境

  private val envCols =
    fr"""e.id, e.project_id, p.name, e.name, e.status, e.host_port, e.secret, e.secret_enc, e.version, e.sha, e.ref,
    e.message, e.spec, e.created_at, e.deployed_at, e.last_access_at, e.relay_secret_enc"""

  private type EnvRow = (
    UUID,
    UUID,
    String,
    String,
    String,
    Int,
    Option[String],
    Option[String],
    Option[String],
    Option[String],
    Option[String],
    Option[String],
    Option[Json],
    Instant,
    Option[Instant],
    Option[Instant],
    Option[String]
  )

  /** 環境の乱数は開いて渡す（開けなければ環境を扱えないので失敗にする. 起動のときの書き直しも SBL-9601 で知らせる）. */
  private def toEnv(r: EnvRow): Env =
    Env(
      r._1,
      r._2,
      r._3,
      r._4,
      r._5,
      r._6,
      box.reveal(r._8, r._7, Secrets.EnvSecret.context(r._1)).getOrElse(
        throw new IllegalStateException(s"環境の乱数を読めません（env.secret_enc:${r._1}. APP_SECRET を確かめてください）")
      ),
      r._9,
      r._10,
      r._11,
      r._12,
      r._13.flatMap(_.as[DeploySpec].toOption),
      r._14,
      r._15,
      r._16,
      r._17.map(openRelay(r._1, _))
    )

  private def openRelay(id: UUID, enc: String): String =
    box.decrypt(enc, Secrets.envRelay(id)).getOrElse(
      throw new IllegalStateException(s"環境の中継の乱数を読めません（env.relay_secret_enc:$id. APP_SECRET を確かめてください）")
    )

  /**
   * 環境の中継の乱数（無ければ作って持つ. 古い版で作った環境は、次の配布のときにここで作る）.
   * 同時に呼ばれても、先に書いたほうの値を返す（入口と中継で値が食い違わない）.
   */
  def ensureRelaySecret(id: UUID): IO[String] = {
    val fresh = box.encrypt(Crypto.randomToken(32), Secrets.envRelay(id))
    tx(
      sql"""update env set relay_secret_enc = coalesce(relay_secret_enc, $fresh) where id = $id
            returning relay_secret_enc""".query[String].unique
    ).map(openRelay(id, _))
  }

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

  /** 使っている host_port. */
  def usedPorts: IO[Set[Int]] = tx(sql"select host_port from env".query[Int].to[Set])

  /**
   * 環境を作る（状態は deploying）. 全体で maxTotal 個・プロジェクトで maxPerProject 個を超えるなら Left（どちらの上限か）.
   * 数えてから作るまでのあいだに、ほかの要求が割り込まないよう、トランザクションのロックで順に行う.
   * 同じ名前があれば Right(None). host_port が重なったら（同時に選んだとき）例外.
   */
  def createEnv(projectId: UUID,
                name: String,
                hostPort: Int,
                secret: String,
                by: String,
                maxTotal: Int,
                maxPerProject: Int): IO[Either[EnvLimitHit, Option[UUID]]] = tx(
    sql"select 1 from pg_advisory_xact_lock(hashtext('sweka.env.create'))".query[Int].unique *>
      sql"select count(*)::int, count(*) filter (where project_id = $projectId)::int from env".query[(Int, Int)].unique
        .flatMap {
          case (all, _) if all >= maxTotal => EnvLimitHit.Total.asLeft[Option[UUID]].pure[ConnectionIO]
          case (_, mine) if mine >= maxPerProject => EnvLimitHit.Project.asLeft[Option[UUID]].pure[ConnectionIO]
          case _ =>
            val id = UUID.randomUUID()
            val enc = box.encrypt(secret, Secrets.EnvSecret.context(id))
            sql"""insert into env (id, project_id, name, status, host_port, secret_enc, created_by)
                values ($id, $projectId, $name, ${EnvStatus.Deploying}, $hostPort, $enc, $by)
                on conflict (project_id, name) do nothing returning id""".query[UUID].option.map(_.asRight)
        }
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
