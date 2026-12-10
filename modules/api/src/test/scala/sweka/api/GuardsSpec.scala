package sweka.api

import sbirds.http.{RateLimit, RateLimitConfig}
import cats.effect.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.implicits.*
import org.typelevel.ci.CIString

import scala.concurrent.duration.*

/** 共通の守り（セキュリティのヘッダー・CSRF）と、IP ごとの回数の制限。DB は使わない。 */
class GuardsSpec extends CatsEffectSuite {

  private val cfg = ApiConfig(Set.empty, cookieSecure = true, "https://sweka.example.com")
  private val ok = HttpRoutes.of[IO] { case _ => Ok("ok") }

  private def header(r: Response[IO], k: String): Option[String] = r.headers.get(CIString(k)).map(_.head.value)

  test("ヘッダー: iframe を禁じ、API の応答はキャッシュさせない") {
    val app = Guards(ok, cfg).orNotFound
    for {
      top <- app.run(Request[IO](Method.GET, uri"/v/infra"))
      api <- app.run(Request[IO](Method.GET, uri"/api/projects/skea/envs/main"))
    } yield {
      assertEquals(header(top, "X-Frame-Options"), Some("DENY"))
      assert(header(top, "Content-Security-Policy").exists(_.contains("frame-ancestors 'none'")))
      assertEquals(header(top, "Strict-Transport-Security"), Some("max-age=31536000"))
      assertEquals(header(top, "Cache-Control"), None)
      assertEquals(header(api, "Cache-Control"), Some("no-store"))
      assertEquals(header(api, "X-Frame-Options"), Some("DENY"))
    }
  }

  test("CSRF: Cookie のセッションの更新は、画面のヘッダーがあり、自分のサイトからのものだけ受け付ける") {
    val app = Guards(ok, cfg).orNotFound
    def post(headers: (String, String)*) =
      Request[IO](Method.POST, uri"/api/projects").addCookie(cfg.sessionCookieName, "x").putHeaders(headers.map(h =>
        Header.Raw(CIString(h._1), h._2)
      )*)
    val mark = Guards.CsrfHeader -> "1"
    for {
      evil <- app.run(post("Origin" -> "https://evil.example", mark))
      same <- app.run(post("Origin" -> "https://sweka.example.com", mark))
      nul <- app.run(post("Origin" -> "null", mark))
      // 画面のヘッダーが無いもの（ほかのサイトのフォーム、Origin を付けない curl など）は Cookie だけでは通さない
      noMark <- app.run(post("Origin" -> "https://sweka.example.com"))
      bare <- app.run(post())
      // Authorization の付いた要求は Cookie を使わない（API キーで認証する）ので、ここでは確かめない
      bearer <- app.run(post().putHeaders(Header.Raw(CIString("Authorization"), "Bearer sweka_x")))
    } yield {
      assertEquals(evil.status, Status.Forbidden)
      assertEquals(same.status, Status.Ok)
      assertEquals(nul.status, Status.Forbidden)
      assertEquals(noMark.status, Status.Forbidden)
      assertEquals(bare.status, Status.Forbidden)
      assertEquals(bearer.status, Status.Ok)
    }
  }

  private def from(ip: String, method: Method, path: Uri, xff: Option[String] = None): Request[IO] = {
    val r = Request[IO](method, path).withAttribute(
      Request.Keys.ConnectionInfo,
      Request.Connection(
        SocketAddress(ipv4"10.0.0.2", port"8080"),
        SocketAddress(IpAddress.fromString(ip).get, port"50000"),
        false
      )
    )
    xff.fold(r)(v => r.putHeaders("X-Forwarded-For" -> v))
  }

  test("回数の制限: ログインの入口は IP ごとに1分あたりの上限まで、ログインした人の API には掛けない") {
    val clock = IO.pure(10.minutes)
    val app = RateLimits(ok, RateLimitConfig(authPerMinute = 2, publicPerMinute = 100), clock).orNotFound
    for {
      login <- List.fill(3)(app.run(from("203.0.113.7", Method.GET, uri"/auth/login"))).sequence
      other <- app.run(from("203.0.113.8", Method.GET, uri"/auth/login"))
      api <- List.fill(5)(app.run(from("203.0.113.7", Method.GET, uri"/api/projects"))).sequence
    } yield {
      assertEquals(login.map(_.status), List(Status.Ok, Status.Ok, Status.TooManyRequests))
      assert(header(login.last, "Retry-After").isDefined)
      assertEquals(other.status, Status.Ok) // 別の IP は別に数える
      assert(api.forall(_.status == Status.Ok))
    }
  }

  test("回数の制限: X-Forwarded-For は、信じるプロキシから来たときだけ使う") {
    val proxy = RateLimit.proxy("10.0.0.0/8").toList
    val req = (ip: String, xff: String) => from(ip, Method.GET, uri"/auth/login", Some(xff))
    // プロキシ経由なら、その左の IP（本当の相手）で数える
    assertEquals(RateLimit.clientKey(req("10.1.1.1", "198.51.100.9, 10.2.2.2"), proxy), Some("198.51.100.9"))
    // 直接つないできた相手が勝手に書いた X-Forwarded-For は使わない
    assertEquals(RateLimit.clientKey(req("203.0.113.5", "198.51.100.9"), proxy), Some("203.0.113.5"))
  }

  test("画面の CSP: index.html のインラインのスクリプトはハッシュで許し、RUM のオリジンを足す") {
    val html =
      "<html><head><script>var t = 1</script><script type=\"module\" src=\"/assets/a.js\"></script></head></html>"
    val hash = java.util.Base64.getEncoder.encodeToString(
      java.security.MessageDigest.getInstance("SHA-256").digest("var t = 1".getBytes("UTF-8"))
    )
    val page = Guards.pageCsp(html, Some("https://rum.example.com"))
    assert(page.contains(s"script-src 'self' 'sha256-$hash' https://rum.example.com;"), page)
    assert(page.contains("connect-src 'self' https://rum.example.com;"), page)
    assert(page.contains("frame-ancestors 'none'") && !page.contains("unsafe-eval"), page)
    // ヘッダーのロゴは IdP のオリジンから（http の開発環境でも出す）
    val dev = Guards.pageCsp(html, None, Some("http://localhost:8080/realms/x"))
    assert(dev.contains("img-src 'self' data: blob: https: http://localhost:8080;"), dev)
  }

  test("CSRF: 画面の開発サーバー（localhost）からの要求は、DEV_LOGIN のときだけ通す") {
    def post(c: ApiConfig) = Guards(ok, c).orNotFound.run(
      Request[IO](Method.POST, uri"/api/projects").addCookie(c.sessionCookieName, "x")
        .putHeaders("Origin" -> "http://localhost:5207", Guards.CsrfHeader -> "1")
    )
    val local = cfg.copy(publicUrl = "http://localhost:8128", cookieSecure = false)
    for {
      dev <- post(local.copy(devLogin = true))
      prod <- post(local)
    } yield {
      assertEquals(dev.status, Status.Ok)
      assertEquals(prod.status, Status.Forbidden)
    }
  }
}
