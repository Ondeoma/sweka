package sweka.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import sweka.core.*
import sweka.shared.*

import java.time.Instant
import java.util.UUID

/**
 * ユーザー・グループ・セッション・ログイン途中の状態・APIキー。
 * 読み出した User.disabled は「使えない人か」（管理者が無効にした、または IdP〈sruru〉で止めた. UserStore.usable）。
 */
final class UserStore(xa: Transactor[IO]) extends TxStore(xa) {

  private val userCols =
    fr"u.id, u.sub, u.name, u.email, u.avatar_url, u.is_admin, not" ++ UserStore.usable("u") ++ fr", u.timezone"

  // ---------------------------------------------------------------- ユーザー

  /**
   * ログイン時に作成・更新する。アイコン（avatar）は IdP（sruru）で登録したもの（picture）をそのまま写す。IdP で外されていたら（None）こちらも外す。
   * timezone は新しく作るときだけ使う。
   * IdP で止めた印も外す（ログインできたのは、IdP が使ってよいと判断したため. 管理者の disabled は変えない）。
   */
  def upsert(sub: String,
             name: String,
             email: Option[String],
             avatar: Option[String],
             timezone: String = "Asia/Tokyo"): IO[Option[User]] = tx(
    sql"""insert into app_user (id, sub, name, email, avatar_url, timezone, last_login_at)
          values (${UUID.randomUUID()}, $sub, $name, $email, $avatar, $timezone, now())
          on conflict (sub) do update set name = excluded.name, email = excluded.email, avatar_url = excluded.avatar_url,
            last_login_at = now(), idp_revoked_at = null, idp_revoked_reason = null
          returning id, sub, name, email, avatar_url, is_admin, disabled, timezone""".query[User].option
  )

  /**
   * まだログインしたことのない IdP の利用者を、プロジェクトの管理者の候補に出せるよう先に登録する（すでにあれば何もしない）。
   * ログインしたときに upsert が名前・アイコン・最後のログインを入れる。
   */
  def preRegister(sub: String, name: String, email: Option[String]): IO[Unit] = tx(
    sql"""insert into app_user (id, sub, name, email) values (${UUID.randomUUID()}, $sub, $name, $email)
          on conflict (sub) do nothing""".update.run
  ).void

  def find(id: UUID): IO[Option[User]] = tx(findC(id))

  def findC(id: UUID): ConnectionIO[Option[User]] =
    (fr"select" ++ userCols ++ fr"from app_user u where u.id = $id").query[User].option

  /** ログイン時に IdP の groups クレームで所属を置き換える。 */
  def syncGroups(userId: UUID, names: List[String]): IO[Unit] = tx {
    val ns = names.map(_.trim).filter(_.nonEmpty).distinct
    for {
      ids <- ns.traverse(n =>
        sql"""insert into user_group (id, name) values (${UUID.randomUUID()}, $n)
              on conflict (name) do update set name = excluded.name returning id""".query[UUID].unique
      )
      _ <- sql"delete from group_member where user_id = $userId".update.run
      _ <- ids.traverse_(g =>
        sql"insert into group_member (group_id, user_id) values ($g, $userId) on conflict do nothing".update.run
      )
    } yield ()
  }

  /** 一覧（管理画面・編集できる人の候補）。q で名前・メールアドレスを絞る。 */
  def list(q: Option[String], includeDisabled: Boolean, limit: Int = 500): IO[List[UserDto]] = tx {
    val where = List(
      q.map(_.trim).filter(_.nonEmpty).map(s =>
        fr"(u.name ilike ${Sql.containing(s)} or u.email ilike ${Sql.containing(s)})"
      ),
      Option.when(!includeDisabled)(UserStore.usable("u"))
    ).flatten
    (fr"""select u.id, u.name, u.email, u.avatar_url, u.is_admin, u.disabled, u.last_login_at,
                 coalesce((select array_agg(g.name order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}'),
                 u.idp_revoked_at is not null
          from app_user u""" ++ Sql.whereAnd(where) ++ fr"order by u.name limit $limit")
      .query[(UUID, String, Option[String], Option[String], Boolean, Boolean, Option[Instant], List[String], Boolean)]
      .map((id, n, e, a, ad, d, l, g, ir) => UserDto(id, n, e, a, ad, d, l, g, ir)).to[List]
  }

  def update(id: UUID, isAdmin: Option[Boolean], disabled: Option[Boolean]): IO[Boolean] = tx {
    val sets = List(isAdmin.map(v => fr"is_admin = $v"), disabled.map(v => fr"disabled = $v")).flatten
    if sets.isEmpty then findC(id).map(_.isDefined)
    else
      for {
        n <- (fr"update app_user" ++ Sql.set(sets) ++ fr"where id = $id").update.run
        _ <- if disabled.contains(true) then sql"delete from session where user_id = $id".update.run
        else 0.pure[ConnectionIO]
      } yield n > 0
  }

  // ---------------------------------------------------------------- IdP（sruru）で止める・戻す

  /** IdP で止める・戻す SQL（sbirds-lib の IdpRevokeSql）. */
  private val idp = IdpRevokeSql()

  /**
   * IdP で止める: 印を付け（付いていれば時刻は変えない）、画面と入口のセッションを消す. 人の API キーは消さず、使うたびに印を見て断る.
   * 何度呼んでも同じ結果になる. 知らない sub は何もしない.
   */
  def idpRevoke(sub: String, reason: String): IO[Unit] = tx(idp.revoke(sub, reason)).void

  /** IdP で止めた印だけを外す（管理者の disabled は変えない）. */
  def idpRestore(sub: String): IO[Unit] = tx(idp.restore(sub)).void

  /** IdP（sruru）の利用者の sub の一覧（照らし合わせ用. 止めた人も含める. 開発用のログインの人は除く）. */
  def idpSubs: IO[List[String]] = tx(idp.subs())

  // ---------------------------------------------------------------- セッション

  /** セッションを作る. gateway は入口のセッション（環境のホストの Cookie）. */
  def createSession(hash: Array[Byte],
                    userId: UUID,
                    expires: Instant,
                    idToken: Option[String] = None,
                    gateway: Boolean = false): IO[Unit] = tx(
    sql"""insert into session (token_hash, user_id, expires_at, id_token, gateway)
          values ($hash, $userId, $expires, $idToken, $gateway)""".update.run.void
  )

  /** ユーザーと所属するグループを1回で読む列（u は app_user。グループは名前の順）。 */
  private val userWithGroups = userCols ++
    fr""",
    coalesce((select array_agg(g.id order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}'),
    coalesce((select array_agg(g.name order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}')"""

  private def withGroups(u: User, ids: List[UUID], names: List[String]): (User, List[Group]) =
    (u, ids.zip(names).map(Group(_, _)))

  /** 有効なセッションの持ち主・グループと、作った時刻（ログインした時刻）. gateway は入口のセッションを探すか. */
  def findSession(hash: Array[Byte], now: Instant, gateway: Boolean = false)
    : IO[Option[(User, List[Group], Instant)]] = tx(
    (fr"select" ++ userWithGroups ++ fr""", s.created_at from session s join app_user u on u.id = s.user_id
      where s.token_hash = $hash and s.expires_at > $now and s.gateway = $gateway and""" ++ UserStore.usable("u"))
      .query[(User, List[UUID], List[String], Instant)].option.map(_.map { (u, ids, names, at) =>
        val (user, gs) = withGroups(u, ids, names)
        (user, gs, at)
      })
  )

  /** セッションの id_token（OIDC でログインしたとき）. */
  def sessionIdToken(hash: Array[Byte]): IO[Option[String]] =
    tx(sql"select id_token from session where token_hash = $hash".query[Option[String]].option.map(_.flatten))

  /**
   * セッションを消し、IdP からログアウトするための id_token を返す.
   * その人の入口のセッション（環境のホストの Cookie）もまとめて消す（本体でログアウトしたら、環境も開けなくなるように）.
   */
  def deleteSession(hash: Array[Byte]): IO[Option[String]] = tx(
    sql"delete from session where token_hash = $hash and not gateway returning user_id, id_token"
      .query[(UUID, Option[String])].option.flatMap {
        case None => none[String].pure[ConnectionIO]
        case Some((uid, idToken)) =>
          sql"delete from session where user_id = $uid and gateway".update.run.as(idToken)
      }
  )

  def purgeExpired(now: Instant): IO[Unit] = tx(sql"delete from session where expires_at < $now".update.run *>
    sql"delete from login_state where created_at < now() - interval '1 hour'".update.run *>
    sql"delete from gateway_code where expires_at < $now".update.run.void)

  // ---------------------------------------------------------------- 入口のログインの受け渡し

  def saveGatewayCode(hash: Array[Byte], userId: UUID, host: String, expires: Instant): IO[Unit] = tx(
    sql"insert into gateway_code (code_hash, user_id, host, expires_at) values ($hash, $userId, $host, $expires)".update.run.void
  )

  /** 取り出して消す（1回だけ使える. 発行したときのホストでだけ）. */
  def takeGatewayCode(hash: Array[Byte], host: String, now: Instant): IO[Option[UUID]] = tx(
    sql"delete from gateway_code where code_hash = $hash returning user_id, host, expires_at"
      .query[(UUID, String, Instant)].option.map(_.collect { case (u, h, e) if h == host && e.isAfter(now) => u })
  )

  // ---------------------------------------------------------------- ログイン途中の状態（OIDC）

  def saveLoginState(state: String, verifier: String, nonce: String, returnTo: String): IO[Unit] = tx(
    sql"insert into login_state (state, verifier, nonce, return_to) values ($state, $verifier, $nonce, $returnTo)".update.run.void
  )

  /** 取り出して消す（1回だけ使える）。 */
  def takeLoginState(state: String): IO[Option[(String, String, String)]] = tx(
    sql"""delete from login_state where state = $state and created_at > now() - interval '15 minutes'
          returning verifier, nonce, return_to""".query[(String, String, String)].option
  )

  // ---------------------------------------------------------------- APIキー

  def createKey(userId: UUID,
                name: String,
                prefix: String,
                hash: Array[Byte],
                scopes: List[String],
                expires: Option[Instant]): IO[ApiKeyDto] = tx(
    sql"""insert into api_key (id, user_id, name, prefix, key_hash, scopes, expires_at)
          values (${UUID.randomUUID()}, $userId, $name, $prefix, $hash, ${scopes.toArray}, $expires)
          returning id, name, prefix, scopes, created_at, expires_at, last_used_at""".query[ApiKeyDto].unique
  )

  def keys(userId: UUID): IO[List[ApiKeyDto]] = tx(
    sql"""select id, name, prefix, scopes, created_at, expires_at, last_used_at from api_key
          where user_id = $userId and revoked_at is null order by created_at desc""".query[ApiKeyDto].to[List]
  )

  def revokeKey(userId: UUID, id: UUID): IO[Boolean] = tx(
    sql"update api_key set revoked_at = now() where id = $id and user_id = $userId and revoked_at is null".update.run.map(
      _ > 0
    )
  )

  /** 有効なキー（ユーザー・グループ・キーの ID・スコープ）。最終使用日時は1分単位で記録する。 */
  def findKey(hash: Array[Byte], now: Instant): IO[Option[(User, List[Group], UUID, List[String])]] =
    tx(
      (fr"select k.id, k.scopes," ++ userWithGroups ++
        fr"""from api_key k join app_user u on u.id = k.user_id
      where k.key_hash = $hash and k.revoked_at is null and (k.expires_at is null or k.expires_at > $now) and""" ++
        UserStore.usable("u"))
        .query[(UUID, List[String], User, List[UUID], List[String])].option.flatMap {
          case None => none.pure[ConnectionIO]
          case Some((kid, scopes, u, gids, gnames)) =>
            val (user, gs) = withGroups(u, gids, gnames)
            sql"update api_key set last_used_at = $now where id = $kid and (last_used_at is null or last_used_at < $now - interval '1 minute')"
              .update.run.as(Some((user, gs, kid, scopes)))
        }
    )
}

object UserStore {

  /** 使える利用者か（管理者が無効にしておらず、IdP〈sruru〉でも止めていない）. a は app_user の別名. */
  def usable(a: String): Fragment = Fragment.const(s"(not $a.disabled and $a.idp_revoked_at is null)")
}
