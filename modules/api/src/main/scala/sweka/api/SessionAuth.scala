package sweka.api

import cats.effect.*
import org.http4s.*
import org.http4s.headers.Authorization
import org.typelevel.ci.CIString
import sbirds.auth.Crypto
import sbirds.http.{HttpParts, SessionAuthBase, SessionCookie}
import sweka.auth.{ApiKeys, DeployTokens}
import sweka.core.*
import sweka.db.*

import java.time.Instant

/**
 * 認証: Cookie のセッション、`Authorization: Bearer <人のAPIキー>`、または `Bearer <デプロイトークン>`（骨組みは sbirds-lib の SessionAuthBase）。
 * 入口（Gateway）では、入口の Cookie（sweka_gw）か `X-Sweka-Token: <APIキーかデプロイトークン>`。
 * 人: Authorization があれば人の API キーだけ（ほかのトークン・形の違うものは、Cookie に戻らず None）、無ければ画面の Cookie.
 * Authorization の付いた要求は CSRF の確認（Guards）を通らないので、Cookie のセッションとしては扱わない.
 */
final class SessionAuth(users: UserStore, projects: ProjectStore, cfg: ApiConfig)
  extends SessionAuthBase[AuthSession](
    new SessionCookie(cfg.sessionCookieName, cfg.cookieSecure, cfg.sessionTtl),
    ApiKeys.looksLike,
    strictBearer = true
  ) {

  private def isAdmin(u: User, gs: List[Group]) = u.isAdmin || gs.exists(g => cfg.adminGroups.contains(g.name))

  /** Authorization があれば（Bearer でなくても）キーの要求として扱い、形が違えば断る. */
  override protected def keyOf(req: Request[IO]): Option[String] =
    Option.when(req.headers.get[Authorization].isDefined)(bearer(req).getOrElse(""))

  protected def findKey(hash: Array[Byte], req: Request[IO], now: Instant): IO[Option[AuthSession]] =
    keyOwner(hash, now)

  protected def findSession(hash: Array[Byte], now: Instant): IO[Option[AuthSession]] = bySessionHash(hash, now)

  protected def sessionClaims(hash: Array[Byte]): IO[Option[String]] = users.sessionClaims(hash)

  protected def deleteSession(hash: Array[Byte]): IO[Unit] = users.deleteSession(hash)

  private def keyOwner(hash: Array[Byte], now: Instant): IO[Option[AuthSession]] =
    users.findKey(hash, now).map(_.map {
      (u, gs, kid, scopes) => AuthSession(u, gs, isAdmin(u, gs), AuthVia.ApiKey(kid, scopes.flatMap(Scope.parse).toSet))
    })

  /** 画面のセッション（gateway なら入口のセッション）のハッシュから. */
  private def bySessionHash(hash: Array[Byte], now: Instant, gateway: Boolean = false): IO[Option[AuthSession]] =
    users.findSession(hash, now, gateway).map(_.map((u, gs, at) =>
      AuthSession(u, gs, isAdmin(u, gs), loginAt = Some(at))
    ))

  /**
   * 入口のセッション（環境のホストの Cookie）. 画面のセッションと同じ表に、別の名前空間のハッシュで置く
   * （入口の Cookie の値を sweka 本体のセッションとしては使えず、その逆もできないように）.
   */
  def gatewaySession(token: String): IO[Option[AuthSession]] =
    bySessionHash(SessionAuth.gatewayHash(token), Instant.now(), gateway = true)

  /** 入口のセッションを作る（環境のホストで、一度だけ使えるコードと引き替えに）. */
  def issueGateway(token: String, userId: java.util.UUID, expires: Instant): IO[Unit] =
    users.createSession(SessionAuth.gatewayHash(token), userId, expires, gateway = true)

  /** 呼び出し元: デプロイトークンか、人（セッション・人の APIキー）. */
  def caller(req: Request[IO]): IO[Option[Caller]] =
    HttpParts.bearer(req).filter(DeployTokens.looksLike) match {
      case Some(token) => byToken(token)
      case None => fromRequest(req).map(_.map(Caller.Person(_)))
    }

  /** APIキーかデプロイトークン（入口の X-Sweka-Token・MCP の Bearer）. */
  def byToken(token: String): IO[Option[Caller]] =
    if DeployTokens.looksLike(token) then
      projects.findToken(Crypto.sha256(token), Instant.now()).map(_.map(Caller.Token(_)))
    else if ApiKeys.looksLike(token) then keyOwner(Crypto.sha256(token), Instant.now()).map(_.map(Caller.Person(_)))
    else IO.pure(None)

  /** claims: LoginResult.sessionClaims（OIDC でログインしたとき. ID トークンそのものは持たない）. */
  def issue(user: User, claims: Option[String] = None): IO[ResponseCookie] =
    cookie.issue((hash, expires) => users.createSession(hash, user.id, expires, claims))
}

object SessionAuth {

  /** 入口で受け取るトークンのヘッダー（環境のアプリには中継しない）. */
  val TokenHeader: CIString = CIString("X-Sweka-Token")

  private def gatewayHash(token: String): Array[Byte] = Crypto.sha256(s"gateway:$token")
}
