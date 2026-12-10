package sweka.api

import cats.data.Kleisli
import cats.effect.*
import org.http4s.*
import sbirds.http.{BodyLimit, Csrf, Errors, SecurityHeaders, Spa}
import sbirds.shared.AppError
import sweka.core.ErrorCode

/**
 * すべての要求に共通の守り:
 *  - 本文の大きさの上限（2MB。配布物の PUT だけは MAX_DIST_MB）。大きすぎる本文でメモリを使い切らせない。
 *  - セキュリティのヘッダー（iframe の禁止・nosniff・Referrer・https なら HSTS）。
 *  - API（/api/…）の応答は、ブラウザ・中継のキャッシュに残さない（Cache-Control: no-store. トークンを返すため）。
 *  - Cookie のセッションで状態を変える要求は、画面が付ける X-Sweka ヘッダーがあり、Origin（なければ Referer）と Sec-Fetch-Site が
 *    自分のサイトのものだけを受け付ける（同じ登録ドメインの別のサービスからの CSRF も防ぐ. ヘッダーの無い curl などの要求も断る）。
 */
object Guards {

  private val JsonLimit: Long = 2L * 1024 * 1024

  /** 画面（sbirds.web.Fetch.extraHeaders）が付ける CSRF 対策のヘッダー. ほかのサイトのフォーム・fetch からは付けられない. */
  val CsrfHeader = "X-Sweka"

  /** 状態を変えない要求のメソッド（CSRF の確認・参照専用のキーの確認で使う）。 */
  val SafeMethods: Set[Method] = Set(Method.GET, Method.HEAD, Method.OPTIONS)

  /** 配布物を受け取る要求（PUT /api/projects/<p>/envs/<環境>・PUT /api/projects/<p>/releases）. 本文の上限を MAX_DIST_MB にする. */
  def isDistUpload(req: Request[IO]): Boolean =
    req.method == Method.PUT &&
      (req.pathInfo.segments.map(_.decoded()).toList match {
        case "api" :: "projects" :: _ :: "envs" :: _ :: Nil => true
        case "api" :: "projects" :: _ :: "releases" :: Nil => true
        case _ => false
      })

  def apply(app: HttpRoutes[IO], cfg: ApiConfig, maxDistBytes: Long = 512L * 1024 * 1024): HttpRoutes[IO] = {
    val https = cfg.publicUrl.startsWith("https://")
    // 画面の専用のヘッダーと、Origin（なければ Referer）・Sec-Fetch-Site を確かめる. "null"（サンドボックスの iframe など）も別のサイトとして扱う
    val csrf = Csrf.Policy(cfg.publicUrl, devLocalhost = cfg.devLogin).copy(safeMethods = Csrf.SafeWithOptions)
      .withHeader(CsrfHeader)
    // すべての応答に付けるセキュリティのヘッダー（応答が自分で付けたものは残す）。iframe に入れさせない（クリックジャッキング）
    val policy = SecurityHeaders.Policy(
      hsts = SecurityHeaders.hsts(https),
      referrer = Some("same-origin"),
      csp = Some(SecurityHeaders.FrameCsp),
      keepExisting = true
    )
    val limited = BodyLimit(
      req => Some(if isDistUpload(req) then maxDistBytes else JsonLimit),
      (req, _) => AppError(if isDistUpload(req) then ErrorCode.DistTooLarge else ErrorCode.BodyTooLarge)
    )(app)
    noStore(SecurityHeaders.routesWith(_ => policy)(
      Csrf.routes(csrf, Csrf.cookieAuth(cfg.sessionCookieName), ErrorCode.CrossSiteRequest)(limited)
    ))
  }

  /** /api/… の応答に Cache-Control: no-store を付ける。 */
  def noStore(app: HttpRoutes[IO]): HttpRoutes[IO] = Kleisli { req =>
    val api = req.pathInfo.segments.headOption.exists(_.decoded() == "api")
    if api then app(req).map(_.putHeaders(org.http4s.headers.`Cache-Control`(CacheDirective.`no-store`)))
    else app(req)
  }

  /**
   * 処理の中で起きた例外の応答。本文が読めない・形が違う（MessageFailure）は 400（パーサーの文は返さない）、
   * それ以外は Errors.handle で 500（例外の文は返さず、コード付きでログにだけ残す）。HttpApp の一番外側に付ける。
   */
  def recovered(app: HttpApp[IO]): HttpApp[IO] = Errors.handle(
    Kleisli(req =>
      app.run(req).handleErrorWith {
        case e: MessageFailure => Errors.respond(AppError(ErrorCode.RequestBodyInvalid, None, Some(e)))
        case e => IO.raiseError(e)
      }
    ),
    ErrorCode.Unexpected
  )

  /**
   * 画面（index.html）の CSP。スクリプトは自分のサイトのものと、index.html に直接書いたもの（テーマの読み込み。ハッシュで許す）だけ。
   * skorimako のブラウザの観測（RUM）が設定されていれば、その rum.js の読み込みと送信も許す（rum はそのオリジン）。
   * スタイルは画面の部品の scoped な style のため 'unsafe-inline'。画像はアイコン（IdP の画像は外部の https）のため広めにする。
   * ヘッダーのロゴは IdP（sruru）の別のオリジンから来るので、http の開発環境でも出るよう IdP のオリジン（idp）も足す。
   */
  def pageCsp(indexHtml: String, rum: Option[String], idp: Option[String] = None): String = {
    val idpOrigin = idp.flatMap(u => scala.util.Try(java.net.URI.create(u)).toOption)
      .filter(u => u.getScheme != null && u.getAuthority != null).map(u => s"${u.getScheme}://${u.getAuthority}")
    val inline = Spa.inlineScriptHashes(indexHtml)
    List(
      "default-src 'self'",
      ("script-src 'self'" :: inline ++ rum.toList).mkString(" "),
      "style-src 'self' 'unsafe-inline'",
      ("img-src 'self' data: blob: https:" :: idpOrigin.toList).mkString(" "),
      ("connect-src 'self'" :: rum.toList ++ sbirds.http.SecurityHeaders.ssoOrigin.toList).mkString(" "),
      "object-src 'none'",
      "base-uri 'self'",
      "form-action 'self'",
      "frame-ancestors 'none'"
    ).mkString("; ")
  }
}
