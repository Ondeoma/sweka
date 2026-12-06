package sweka.agent

import io.circe.{Decoder, Encoder}
import io.circe.syntax.*
import sweka.shared.*

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/** sweka の agent の API（テストでは偽物に差し替える）. 失敗は例外（Left にせず、次の問い合わせでやり直す）. */
trait SwekaClient {
  def poll(r: AgentPollReq): AgentAssignmentDto
  def report(r: AgentReportReq): Unit

  /** リリースの配布物を to に書く（maxBytes を超えたら止めて例外）. */
  def download(release: UUID, to: Path, maxBytes: Long): Unit
}

/** JDK の HttpClient で sweka の /api/agent を呼ぶ（トークンは Authorization: Bearer）. */
final class HttpSwekaClient(base: String, token: String, userAgent: String) extends SwekaClient {

  private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
    .followRedirects(HttpClient.Redirect.NEVER).build()

  private def request(path: String, timeout: Duration) =
    HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout)
      .header("Authorization", s"Bearer $token").header("User-Agent", userAgent)

  private def post[A: Encoder](path: String, body: A): HttpResponse[String] =
    http.send(
      request(path, Duration.ofSeconds(30)).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body.asJson.noSpaces)).build(),
      HttpResponse.BodyHandlers.ofString()
    )

  private def check(r: HttpResponse[?], what: String, body: => String): Unit =
    if r.statusCode / 100 != 2 then
      throw new IllegalStateException(s"$what: HTTP ${r.statusCode} ${body.take(300).replaceAll("\\s+", " ")}")

  private def decode[A: Decoder](r: HttpResponse[String]): A =
    io.circe.parser.decode[A](r.body).fold(e => throw new IllegalStateException(s"応答を読めません: ${e.getMessage}"), identity)

  def poll(r: AgentPollReq): AgentAssignmentDto = {
    val res = post("/api/agent/poll", r)
    check(res, "問い合わせ", res.body)
    decode[AgentAssignmentDto](res)
  }

  def report(r: AgentReportReq): Unit = {
    val res = post("/api/agent/report", r)
    check(res, "報告", res.body)
  }

  def download(release: UUID, to: Path, maxBytes: Long): Unit = {
    val res = http.send(
      request(s"/api/agent/releases/$release", Duration.ofMinutes(30)).GET().build(),
      HttpResponse.BodyHandlers.ofInputStream()
    )
    val in = res.body()
    try {
      if res.statusCode / 100 != 2 then check(res, "配布物の取り出し", new String(in.readNBytes(300), "UTF-8"))
      else {
        // 示された大きさを信じず、上限を超えたら書くのをやめる（ディスクを使い切らせない）
        val out = java.nio.file.Files.newOutputStream(to)
        try {
          val buf = new Array[Byte](64 * 1024)
          var total = 0L
          var n = in.read(buf)
          while (n >= 0) {
            total += n
            if total > maxBytes then throw new IllegalStateException(s"配布物が上限（${maxBytes / 1024 / 1024}MB）を超えました")
            out.write(buf, 0, n)
            n = in.read(buf)
          }
        } finally out.close()
      }
    } finally in.close()
  }
}
