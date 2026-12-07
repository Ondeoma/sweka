package sweka.agent

import org.apache.commons.compress.archivers.tar.{TarArchiveEntry, TarArchiveOutputStream}
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import sweka.core.Archive
import sweka.shared.*

import java.io.ByteArrayOutputStream
import java.nio.file.{Files, Path}
import java.util.UUID
import scala.collection.mutable
import scala.concurrent.duration.*

/** agent の入れ替えと切り戻し（一時ディレクトリで. sweka・RESTART_CMD・health は偽物）. */
class AgentSpec extends munit.FunSuite {

  private def tgz(files: (String, String)*): Array[Byte] = {
    val bytes = new ByteArrayOutputStream()
    val out = new TarArchiveOutputStream(new GzipCompressorOutputStream(bytes))
    files.foreach { (name, body) =>
      val b = body.getBytes("UTF-8")
      val e = new TarArchiveEntry(name)
      e.setSize(b.length.toLong)
      out.putArchiveEntry(e)
      out.write(b)
      out.closeArchiveEntry()
    }
    out.close()
    bytes.toByteArray
  }

  private def dist(tag: String) =
    tgz(".sbirds/deploy.yml" -> "main: skea.app.Main\nport: 8090\n", "lib/app.jar" -> tag, "static/index.html" -> tag)

  /** sweka の偽物: 次に返す指示と、届いた報告・問い合わせを覚える. */
  private final class FakeSweka extends SwekaClient {
    val blobs = mutable.Map.empty[UUID, Array[Byte]]
    var next: AgentAssignmentDto = AgentAssignmentDto(AgentAction.Idle, None, None)
    val reports = mutable.ListBuffer.empty[AgentReportReq]
    val polls = mutable.ListBuffer.empty[AgentPollReq]
    def poll(r: AgentPollReq) = { polls += r; val a = next; next = AgentAssignmentDto(AgentAction.Idle, None, None); a }
    def report(r: AgentReportReq) = reports += r
    def download(release: UUID, to: Path, maxBytes: Long) = Files.write(to, blobs(release))

    /** リリースを用意して、それを置く（戻す）指示にする. tamper なら中身を書き換える（SHA-256 が合わない）. */
    def assign(action: String, bytes: Array[Byte], id: UUID = UUID.randomUUID(), tamper: Boolean = false): UUID = {
      val f = Files.createTempFile("rel", ".tgz")
      Files.write(f, bytes)
      val digest = Archive.sha256(f)
      blobs(id) = if tamper then bytes.reverse else bytes
      next =
        AgentAssignmentDto(action, Some(UUID.randomUUID()), Some(AgentReleaseDto(id, 1, digest, bytes.length, None)))
      id
    }
  }

  /** RESTART_CMD と health の偽物: 動かした版を覚え、broken の版は health が通らない. */
  private final class FakeApp extends Restarter with HealthCheck {
    val restarts = mutable.ListBuffer.empty[String]
    val broken = mutable.Set.empty[String]
    def restart(env: Map[String, String]) = { restarts += env("SWEKA_RELEASE"); Right(()) }
    def await(url: String, timeout: FiniteDuration) =
      if restarts.lastOption.exists(broken) then Left("HTTP 500") else Right(())
  }

  private def setup(keep: Int = 3) = {
    val dir = Files.createTempDirectory("sweka-agent-test")
    val cfg = AgentConfig("http://sweka", "sweka_ag_x", dir, "true", Some("http://app/healthz"), keep = keep)
    val sweka = new FakeSweka
    val app = new FakeApp
    (new Agent(cfg, sweka, app, app, "test"), sweka, app, dir)
  }

  test("APP_COMMAND: command の引数を sh で読める 1 行にする（空白・引用符・$ をそのまま渡す）") {
    val args = List("node", "server.js", "--name", "it's a $HOME `x`")
    val line = Agent.shellQuote(args)
    val p =
      new ProcessBuilder("sh", "-c", s"""eval "set -- $$APP_COMMAND"; for a in "$$@"; do printf '%s\\n' "$$a"; done""")
    p.environment().put("APP_COMMAND", line)
    val proc = p.start()
    val out = new String(proc.getInputStream.readAllBytes(), "UTF-8")
    proc.waitFor()
    assertEquals(out.linesIterator.toList, args)
  }

  test("置く: 取り出して確かめ、展開し、current を差し替えて動かし直す. 成功を報告する") {
    val (agent, sweka, app, dir) = setup()
    assert(!agent.tick(), "指示が無ければ何もしない")
    val r1 = sweka.assign(AgentAction.Deploy, dist("v1"))
    assert(agent.tick())
    assertEquals(agent.current, Some(r1.toString))
    assertEquals(Files.readString(dir.resolve("current/lib/app.jar")), "v1")
    assertEquals(app.restarts.toList, List(r1.toString))
    assertEquals(sweka.reports.map(r => (r.ok, r.current)).toList, List((true, Some(r1.toString))))
    // 次の問い合わせで今の版を知らせる
    agent.tick()
    assertEquals(sweka.polls.last.current, Some(r1.toString))
  }

  test("置けないとき（current が手で置いたディレクトリなど）も、例外で止まらずに失敗を報告する") {
    val (agent, sweka, app, dir) = setup()
    Files.createDirectories(dir.resolve("current"))
    sweka.assign(AgentAction.Deploy, dist("v1"))
    assert(agent.tick())
    val last = sweka.reports.last
    assert(!last.ok && last.message.exists(_.contains("リンクではありません")), last.toString)
    assert(app.restarts.isEmpty)
  }

  test("取り出し: 示された大きさと違う配布物は展開しない") {
    val (agent, sweka, app, _) = setup()
    val id = sweka.assign(AgentAction.Deploy, dist("v1"))
    sweka.blobs(id) = sweka.blobs(id) ++ Array[Byte](0)
    agent.tick()
    assert(!sweka.reports.last.ok && sweka.reports.last.message.exists(_.contains("大きさ")), sweka.reports.last.toString)
    assertEquals(agent.current, None)
  }

  test("切り戻し: health が通らなければ前の版に戻して動かし直し、切り戻したと報告する") {
    val (agent, sweka, app, dir) = setup()
    val r1 = sweka.assign(AgentAction.Deploy, dist("v1"))
    agent.tick()
    val r2 = UUID.randomUUID()
    app.broken += r2.toString
    sweka.assign(AgentAction.Deploy, dist("v2"), r2)
    agent.tick()
    assertEquals(agent.current, Some(r1.toString))
    assertEquals(Files.readString(dir.resolve("current/lib/app.jar")), "v1")
    assertEquals(app.restarts.toList, List(r1, r2, r1).map(_.toString))
    val last = sweka.reports.last
    assertEquals((last.ok, last.rolledBack, last.current), (false, true, Some(r1.toString)))
    assert(last.message.exists(_.contains("HTTP 500")), last.message)
  }

  test("前の版が無いときの失敗は、切り戻せなかったと報告する") {
    val (agent, sweka, app, _) = setup()
    val r1 = UUID.randomUUID()
    app.broken += r1.toString
    sweka.assign(AgentAction.Deploy, dist("v1"), r1)
    agent.tick()
    val last = sweka.reports.last
    assertEquals((last.ok, last.rolledBack), (false, false))
  }

  test("SHA-256 が合わない配布物は置かない（今の版のまま）") {
    val (agent, sweka, app, dir) = setup()
    val r1 = sweka.assign(AgentAction.Deploy, dist("v1"))
    agent.tick()
    val r2 = sweka.assign(AgentAction.Deploy, dist("v2"), tamper = true)
    agent.tick()
    assertEquals(agent.current, Some(r1.toString))
    assert(!Files.exists(dir.resolve(s"releases/$r2")))
    assertEquals(app.restarts.size, 1)
    val last = sweka.reports.last
    assertEquals((last.ok, last.rolledBack), (false, true))
    assert(last.message.exists(_.contains("SHA-256")), last.message)
  }

  test("リンクや外を指すパスのある配布物は展開しない") {
    val (agent, sweka, _, dir) = setup()
    sweka.assign(
      AgentAction.Deploy,
      tgz(".sbirds/deploy.yml" -> "main: a.B\nport: 8090\n", "lib/x" -> "", "../evil" -> "x")
    )
    agent.tick()
    assert(!sweka.reports.last.ok)
    assert(!Files.exists(dir.resolveSibling("evil")))
  }

  test("戻す指示: 展開済みの前の版に戻す. 古い版は KEEP_RELEASES 個だけ残す") {
    val (agent, sweka, app, dir) = setup(keep = 2)
    val ids = (1 to 4).map { i =>
      val id = sweka.assign(AgentAction.Deploy, dist(s"v$i"))
      agent.tick(); Thread.sleep(20); id
    }
    val left = Files.list(dir.resolve("releases")).toArray.map(_.toString.split('/').last).toSet
    assertEquals(left, ids.takeRight(2).map(_.toString).toSet)
    sweka.blobs.clear() // 展開済みなら取り出さない
    sweka.next = AgentAssignmentDto(
      AgentAction.Revert,
      Some(UUID.randomUUID()),
      Some(AgentReleaseDto(ids(2), 3, "unused", 0, None))
    )
    agent.tick()
    assertEquals(agent.current, Some(ids(2).toString))
    assert(sweka.reports.last.ok)
    assertEquals(app.restarts.last, ids(2).toString)
  }

  test("設定: 必須の項目とトークンの形を確かめる") {
    val ok = Map(
      "SWEKA_URL" -> "https://sweka.example.com/",
      "SWEKA_AGENT_TOKEN" -> "sweka_ag_abc",
      "APP_DIR" -> "/srv/app",
      "RESTART_CMD" -> "systemctl restart app"
    )
    assertEquals(AgentConfig.fromEnv(ok).map(_.swekaUrl), Right("https://sweka.example.com"))
    assert(AgentConfig.fromEnv(ok - "RESTART_CMD").isLeft)
    assert(AgentConfig.fromEnv(ok + ("SWEKA_AGENT_TOKEN" -> "sweka_dt_abc")).isLeft)
    assert(AgentConfig.fromEnv(ok + ("KEEP_RELEASES" -> "1")).isLeft)
    // トークンを平文で送る http は、この機械の中の sweka だけ
    assert(AgentConfig.fromEnv(ok + ("SWEKA_URL" -> "http://sweka.example.com")).isLeft)
    assert(AgentConfig.fromEnv(ok + ("SWEKA_URL" -> "http://127.0.0.1:8132")).isRight)
  }

  test("RESTART_CMD: 環境変数を渡し、失敗は出力の末尾を理由にする") {
    val dir = Files.createTempDirectory("sweka-agent-sh")
    val ok = new ShellRestarter("echo $SWEKA_RELEASE > out.txt", 10.seconds, dir).restart(Map("SWEKA_RELEASE" -> "r9"))
    assertEquals(ok, Right(()))
    assertEquals(Files.readString(dir.resolve("out.txt")).trim, "r9")
    // agent のトークンはコマンドに渡さない
    val noToken = new ShellRestarter("test -z \"$SWEKA_AGENT_TOKEN\"", 10.seconds, dir)
      .restart(Map("SWEKA_AGENT_TOKEN" -> "sweka_ag_x"))
    assertEquals(noToken, Right(()))
    val bad = new ShellRestarter("echo だめでした; exit 3", 10.seconds, dir).restart(Map.empty)
    assert(bad.left.exists(m => m.contains("3") && m.contains("だめでした")), bad)
  }
}
