package sweka.api

import cats.data.Kleisli
import cats.effect.*
import cats.syntax.all.*
import fs2.{Pipe, Stream}
import org.http4s.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.client.websocket.{WSClient, WSFrame, WSRequest}
import org.http4s.headers.Host
import org.http4s.server.websocket.WebSocketBuilder
import org.http4s.websocket.WebSocketFrame
import org.typelevel.ci.CIString
import sbirds.auth.{Crypto, TtlCache}
import sbirds.http.{Cookies, Csrf, Errors, HttpParts}
import sbirds.shared.{AppError, SafePath}
import sweka.core.*
import sweka.db.*
import sweka.shared.{EnvStatus, Rules}

import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.*

/** 入口を通すかの判定の結果. */
enum Pass {
  case Allowed

  /** ログインしていない（画面の移動なら sweka 本体のログインへ送る）. */
  case Login

  /** トークンはあるが、この環境には使えない（ほかのプロジェクト・範囲の外のデプロイトークン）. */
  case Forbidden
}

object Pass {

  /**
   * 通すか: 人（入口の Cookie・APIキー）ならどの環境も. デプロイトークンなら自分のプロジェクトの環境のうち、
   * 範囲（preview か、入口だけの gateway）と環境の名前の絞り込みに合うものだけ.
   */
  def decide(caller: Option[Caller], env: Env): Pass = caller match {
    case None => Login
    case Some(Caller.Person(_)) => Allowed
    case Some(Caller.Token(t)) => if t.projectId == env.projectId && t.canPass(env.name) then Allowed else Forbidden
  }
}

/**
 * 入口: `<環境>--<プロジェクト>.<PREVIEW_DOMAIN>` への要求を、その環境の pod へ中継する（WebSocket も）.
 * 通すのは、入口の Cookie（sweka 本体でログインした人に、環境のホストごとに発行する）か、`X-Sweka-Token` に APIキー・デプロイトークンを付けた要求.
 * どちらも環境のアプリには中継しない（アプリの Cookie・Authorization はそのまま通す）.
 *
 * 入口の Cookie の受け渡し（sweka 本体と環境はホストが違うため）:
 *   1. 環境を Cookie なしで開く → sweka 本体の /auth/gateway?to=<環境の URL> へ
 *   2. sweka 本体でログインを確かめ、1 回だけ使えるコードを作って、環境の /__sweka/login?code=…&to=<パス> へ
 *   3. 環境のホストでコードを確かめ、入口の Cookie（そのホストだけに効く. https なら __Host- を付ける）を発行して、元のパスへ
 * 入口の Cookie をホストごとにするのは、ほかの環境のアプリ（PR ごとのコード）が親ドメインに同じ名前の Cookie を置いて、
 * ほかの環境の入口のログインを上書き・固定できないようにするため.
 */
final class Gateway(cfg: PreviewConfig,
                    api: ApiConfig,
                    projects: ProjectStore,
                    users: UserStore,
                    sessions: SessionAuth,
                    http: Client[IO],
                    ws: WSClient[IO],
                    touched: Ref[IO, Map[UUID, Instant]],
                    envCache: TtlCache[(String, String), Option[Env]],
                    sessionCache: TtlCache[String, Option[AuthSession]]) {

  private val LoginPath = "/__sweka/login"
  private val CodeTtl = 2.minutes

  /** 環境のホスト宛ての要求なら（環境, プロジェクト）. */
  def target(req: Request[IO]): Option[(String, String)] =
    req.headers.get[Host].flatMap(h => Rules.parseHost(h.host, cfg.domain))

  /** 環境のホスト宛てなら中継し、そうでなければ main（sweka 本体）. */
  def app(main: HttpApp[IO], wsb: WebSocketBuilder[IO]): HttpApp[IO] = Kleisli { req =>
    target(req) match {
      case Some((env, project)) => serve(req, env, project, wsb)
      case None => main(req)
    }
  }

  // ---------------------------------------------------------------- sweka 本体の側

  /** GET /auth/gateway?to=<環境の URL>: ログインを確かめて、環境のホストへコードを渡す. */
  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] { case req @ GET -> Root / "auth" / "gateway" =>
    getAuthGateway(req)
  }

  private def getAuthGateway(req: Request[IO]): IO[Response[IO]] =
    HttpParts.param(req, "to").flatMap(t => Uri.fromString(t).toOption).filter(u =>
      u.scheme.map(_.value.toString.toLowerCase).contains(cfg.scheme) &&
        u.host.exists(h => Rules.parseHost(h.value, cfg.domain).isDefined) && u.port == cfg.port &&
        u.userInfo.isEmpty
    ) match {
      case None => Errors.respond(AppError(ErrorCode.GatewayTargetInvalid))
      case Some(to) =>
        sessions.fromRequest(req).map(_.filter(_.isSession)).flatMap {
          case None =>
            val back = s"/auth/gateway?to=${enc(to.renderString)}"
            IO.pure(HttpParts.redirect(s"/auth/login?returnTo=${enc(back)}", noStore = true))
          case Some(s) =>
            val code = Crypto.randomToken(32)
            val host = to.host.get.value.toLowerCase
            IO.realTimeInstant.flatMap(now =>
              users.saveGatewayCode(Crypto.sha256(code), s.user.id, host, now.plusSeconds(CodeTtl.toSeconds))
            ).as {
              val back = to.copy(query = Query.empty, fragment = None).withPath(Uri.Path.unsafeFromString(LoginPath))
              val path = to.path.renderString match {
                case "" => "/"
                case p => p
              }
              val dest = back.withQueryParam("code", code).withQueryParam(
                "to",
                path + to.query.renderString.some.filter(_.nonEmpty).fold("")("?" + _)
              )
              HttpParts.redirect(dest.renderString, noStore = true)
            }
        }
    }

  private def enc(s: String): String = RouteSupport.urlEncode(s)

  // ---------------------------------------------------------------- 環境のホストの側

  private def serve(req: Request[IO], env: String, project: String, wsb: WebSocketBuilder[IO]): IO[Response[IO]] =
    if req.pathInfo.renderString == LoginPath then login(req)
    else
      // 環境・入口のセッションは数秒だけ覚える（画面 1 枚で数十の要求が来るため. 状態の変化は数秒で効く）
      envCache.get((project, env))(projects.envByNames(project, env)).flatMap {
        case None => Errors.respond(AppError(ErrorCode.GatewayEnvNotFound))
        case Some(e) =>
          caller(req).flatMap((c, byCookie) =>
            Pass.decide(c, e) match {
              case Pass.Forbidden => Errors.respond(AppError(ErrorCode.GatewayForbidden))
              case Pass.Login if navigation(req) =>
                IO.pure(HttpParts.redirect(
                  s"${api.publicUrl.stripSuffix("/")}/auth/gateway?to=${enc(cfg.url(env, project) + req.uri.renderString)}",
                  noStore = true
                ))
              case Pass.Login => Errors.respond(AppError(ErrorCode.GatewayNotLoggedIn))
              case Pass.Allowed if byCookie && crossOrigin(req, cfg.url(env, project)) =>
                Errors.respond(AppError(ErrorCode.GatewayCrossOrigin), Some(req))
              case Pass.Allowed if e.status != EnvStatus.Ready => Errors.respond(AppError(ErrorCode.GatewayNotReady))
              case Pass.Allowed => touch(e.id) *> (if upgrade(req) then websocket(req, e, wsb) else proxy(req, e))
            }
          )
      }

  /** 入口の Cookie か X-Sweka-Token の持ち主と、入口の Cookie で通したか. */
  private def caller(req: Request[IO]): IO[(Option[Caller], Boolean)] =
    req.headers.get(SessionAuth.TokenHeader).map(_.head.value.trim) match {
      case Some(t) => sessions.byToken(t).map(_ -> false)
      case None =>
        // 同じ名前の Cookie が複数あれば（ほかのものが置いた場合）、確かめられたものを使う
        req.cookies.filter(_.name == cfg.gatewayCookieName).map(_.content).distinct.take(3)
          .collectFirstSomeM(t => sessionCache.get(t)(sessions.gatewaySession(t))).map(s =>
            (s.map(Caller.Person(_)), true)
          )
    }

  /**
   * 入口の Cookie で通す要求のうち、状態を変えるもの・WebSocket が、ほかのオリジン（ほかの環境のページなど）から来たか.
   * 同じ PREVIEW_DOMAIN のほかの環境は同じサイトなので、SameSite=Lax の Cookie が付いてしまう（CSRF・WebSocket の乗っ取り）.
   */
  private def crossOrigin(req: Request[IO], origin: String): Boolean =
    (!Guards.SafeMethods.contains(req.method) || upgrade(req)) && !Csrf.fromOwnScreen(req, Csrf.Policy(origin))

  /** ブラウザの画面の移動か（それならログインへ送る. API の呼び出しなら 401）. */
  private def navigation(req: Request[IO]): Boolean =
    req.method == Method.GET && req.headers.get(CIString("Accept")).exists(_.head.value.contains("text/html"))

  /** /__sweka/login?code=…&to=…: コードを確かめて入口の Cookie を発行する. */
  private def login(req: Request[IO]): IO[Response[IO]] = {
    val host = req.headers.get[Host].map(_.host.toLowerCase).getOrElse("")
    HttpParts.param(req, "code") match {
      case None => Errors.respond(AppError(ErrorCode.GatewayCodeInvalid))
      case Some(code) =>
        IO.realTimeInstant.flatMap(now =>
          users.takeGatewayCode(Crypto.sha256(code), host, now).flatMap {
            case None => Errors.respond(AppError(ErrorCode.GatewayCodeInvalid))
            case Some(uid) =>
              val token = Crypto.randomToken(32)
              users.find(uid).flatMap {
                case Some(u) if !u.disabled =>
                  sessions.issueGateway(token, uid, now.plusSeconds(cfg.gatewayTtl.toSeconds)).as(
                    HttpParts.redirect(
                      SafePath.orElse(HttpParts.param(req, "to")),
                      Some(Cookies.httpOnly(cfg.gatewayCookieName, token, cfg.gatewayTtl.toSeconds, cfg.secure)),
                      noStore = true,
                      lenient = true
                    )
                  )
                case _ => Errors.respond(AppError(ErrorCode.UserDisabled))
              }
          }
        )
    }
  }

  /** 入口の利用を記録する（同じ環境は1分に1回まで DB に書く）. */
  private def touch(id: UUID): IO[Unit] = IO.realTimeInstant.flatMap { now =>
    touched.modify { m =>
      val due = m.get(id).forall(_.isBefore(now.minusSeconds(60)))
      (if due then m.updated(id, now) else m, due)
    }.flatMap(due => IO.whenA(due)(projects.touch(id, now)))
  }

  // ---------------------------------------------------------------- 中継

  /** 中継しないヘッダー（hop-by-hop と、入口のトークン・中継の乱数. 利用者が付けた X-Sweka-Relay は捨てる）. */
  private val Hop: Set[CIString] = Set(
    "Connection",
    "Keep-Alive",
    "Proxy-Authenticate",
    "Proxy-Authorization",
    "Proxy-Connection",
    "TE",
    "Trailer",
    "Transfer-Encoding",
    "Upgrade"
  ).map(CIString(_)) + SessionAuth.TokenHeader + Relay.HeaderName

  private val SetCookie = CIString("Set-Cookie")

  /** sweka が使う Cookie の名前（環境のアプリには渡さず、アプリからは置かせない）. */
  private val ownCookies: Set[String] =
    Set(cfg.gatewayCookie, cfg.gatewayCookieName, api.cookieName, api.sessionCookieName, api.loginStateCookieName)

  /** 置き換えるヘッダー（入口が付け直す）. */
  private val Replaced: Set[CIString] =
    Set("Cookie", "Forwarded", "X-Forwarded-For", "X-Forwarded-Proto", "X-Forwarded-Host").map(CIString(_))

  /** 環境のアプリに渡すヘッダー: 入口のトークン・Cookie を除き、X-Forwarded-* を足す. Host は元のまま. */
  private def forwardHeaders(req: Request[IO], drop: Set[CIString] = Set.empty): Headers = {
    val kept = req.headers.headers.filterNot(h => Hop(h.name) || drop(h.name) || Replaced(h.name))
    val cookies = req.cookies.filterNot(c => ownCookies(c.name))
    val host = req.headers.get[Host].map(h => h.host + h.port.fold("")(p => s":$p")).getOrElse("")
    // 要求の X-Forwarded-For は、信じるプロキシ（TRUSTED_PROXIES）から来たときだけ引き継ぐ（利用者が書いた値を先頭に残さない）
    val trusted = req.remote.exists(a => api.rateLimit.trustedProxies.exists(_.contains(a.host)))
    val xff =
      (req.headers.get(CIString("X-Forwarded-For")).filter(_ => trusted).map(_.head.value).toList ++
        req.remoteAddr.map(_.toString)).mkString(", ")
    Headers(kept) ++ Headers(
      List[Header.ToRaw]("X-Forwarded-Proto" -> cfg.scheme, "X-Forwarded-Host" -> host) ++
        Option.when(xff.nonEmpty)("X-Forwarded-For" -> xff: Header.ToRaw).toList ++
        Option.when(cookies.nonEmpty)(
          "Cookie" -> cookies.map(c => s"${c.name}=${c.content}").mkString("; "): Header.ToRaw
        ).toList
    )
  }

  /** 環境のアプリの応答のヘッダー: hop-by-hop と、sweka の Cookie を置こうとする Set-Cookie を除く. */
  private def backHeaders(h: Headers): Headers = h.transform(_.filterNot(r =>
    Hop(r.name) || (r.name == SetCookie && ownCookies(r.value.takeWhile(_ != '=').trim))
  ))

  private def upstream(e: Env, req: Request[IO], scheme: String): Uri =
    Uri(
      scheme = Some(Uri.Scheme.unsafeFromString(scheme)),
      authority = Some(Uri.Authority(host = Uri.RegName(cfg.upstreamHost), port = Some(e.hostPort))),
      path = req.uri.path,
      query = req.uri.query
    )

  /**
   * 中継（pod の中）へ送る、入口から来たことを示すヘッダー（Relay. 中継で外れ、アプリには届かない）.
   * 乱数の無い環境（古い版で作り、まだ配布し直していない. 中継が確かめない）には付けない（アプリに値が届かないように）.
   */
  private def relayHeaders(e: Env): Headers = e.relaySecret.fold(Headers.empty)(Relay.headers)

  private def proxy(req: Request[IO], e: Env): IO[Response[IO]] = {
    val up =
      Request[IO](
        req.method,
        upstream(e, req, "http"),
        req.httpVersion,
        forwardHeaders(req) ++ relayHeaders(e),
        req.entity
      )
    http.run(up).allocated.map { (r, release) =>
      r.withBodyStream(r.body.onFinalize(release)).transformHeaders(backHeaders)
    }.handleErrorWith(x =>
      Errors.respond(AppError(ErrorCode.GatewayUpstreamFailed, None, Some(x)), Some(req))
    )
  }

  private def upgrade(req: Request[IO]): Boolean =
    req.headers.get(CIString("Upgrade")).exists(_.head.value.equalsIgnoreCase("websocket"))

  /** WebSocket: 環境のアプリとつないでから、ブラウザ側を受け付けて、フレームを両方向に流す. */
  private def websocket(req: Request[IO], e: Env, wsb: WebSocketBuilder[IO]): IO[Response[IO]] = {
    // JDK の WebSocket のクライアントは、ハンドシェイクのヘッダー（Host・Sec-WebSocket-*）を自分で付ける
    val restricted = Set(
      "Host",
      "Content-Length",
      "Sec-WebSocket-Key",
      "Sec-WebSocket-Version",
      "Sec-WebSocket-Extensions",
      "Sec-WebSocket-Protocol",
      "Sec-WebSocket-Accept"
    ).map(CIString(_))
    // WebSocket は 1 本 = 1 回の確かめなので、Connection: close は付けない（JDK のクライアントも付けさせない）
    val relay = Headers(e.relaySecret.toList.map(s => Header.Raw(Relay.HeaderName, s)))
    val wsReq = WSRequest(upstream(e, req, "ws")).withHeaders(forwardHeaders(req, restricted) ++ relay)
    ws.connectHighLevel(wsReq).allocated.timeout(10.seconds).attempt.flatMap {
      case Left(x) =>
        sbirds.http.JdkWebSocket.handshakeStatus(x).flatMap(Status.fromInt(_).toOption) match {
          case Some(st) => IO.pure(Response[IO](st))
          case None => Errors.respond(AppError(ErrorCode.GatewayUpstreamFailed, None, Some(x)), Some(req))
        }
      case Right((conn, release)) =>
        release.memoize.flatMap { rel =>
          val toClient: Stream[IO, WebSocketFrame] = conn.receiveStream.collect {
            case WSFrame.Text(t, last) => WebSocketFrame.Text(t, last)
            case WSFrame.Binary(d, last) => WebSocketFrame.Binary(d, last)
          }.onFinalize(rel)
          val fromClient: Pipe[IO, WebSocketFrame, Unit] = _.evalMap {
            case WebSocketFrame.Text(t, last) => conn.send(WSFrame.Text(t, last))
            case WebSocketFrame.Binary(d, last) => conn.send(WSFrame.Binary(d, last))
            case _ => IO.unit
          }.onFinalize(rel)
          wsb.build(toClient, fromClient)
        }
    }
  }
}

object Gateway {
  def create(cfg: PreviewConfig,
             api: ApiConfig,
             projects: ProjectStore,
             users: UserStore,
             sessions: SessionAuth,
             http: Client[IO],
             ws: WSClient[IO]): IO[Gateway] =
    (
      Ref.of[IO, Map[UUID, Instant]](Map.empty),
      TtlCache.create[(String, String), Option[Env]](3.seconds),
      TtlCache.create[String, Option[AuthSession]](10.seconds)
    ).mapN((touched, envs, gws) =>
      new Gateway(cfg, api, projects, users, sessions, http, ws, touched, envs, gws)
    )
}
