package sweka.api

import cats.effect.*
import munit.CatsEffectSuite
import sweka.core.*

import java.nio.file.{Files, Path}
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.UUID
import scala.jdk.CollectionConverters.*

/** 環境のアプリに内部の CA を信じさせる truststore（PREVIEW_CA_FILE. DB は使わない）. */
class PreviewTrustSpec extends CatsEffectSuite {

  /** 試験の CA（keytool で作り、PEM で書き出す. 鍵は捨てる）. */
  private def testCa(dir: Path): Path = {
    val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString
    val ks = dir.resolve("ca.p12")
    val pem = dir.resolve("ca.pem")
    def run(args: String*): Unit = {
      val p = new ProcessBuilder((keytool +: args).asJava).redirectErrorStream(true).start()
      val out = new String(p.getInputStream.readAllBytes())
      assertEquals(p.waitFor(), 0, out)
    }
    run(
      "-genkeypair",
      "-keystore",
      ks.toString,
      "-storepass",
      "changeit",
      "-alias",
      "ca",
      "-keyalg",
      "EC",
      "-dname",
      "CN=sweka test internal CA",
      "-ext",
      "bc:c",
      "-validity",
      "3650"
    )
    run(
      "-exportcert",
      "-rfc",
      "-keystore",
      ks.toString,
      "-storepass",
      "changeit",
      "-alias",
      "ca",
      "-file",
      pem.toString
    )
    pem
  }

  private def load(p: Path): KeyStore = {
    val ks = KeyStore.getInstance("PKCS12")
    val in = Files.newInputStream(p)
    try ks.load(in, PreviewTrust.Password.toCharArray)
    finally in.close()
    ks
  }

  private def certs(ks: KeyStore): List[X509Certificate] =
    ks.aliases.asScala.toList.map(ks.getCertificate).collect { case c: X509Certificate => c }

  test("truststore: JDK の既定の信頼に内部の CA を足し、誰でも読めるファイルにする") {
    val dir = Files.createTempDirectory("sweka-trust")
    val ca = testCa(dir)
    PreviewTrust.write(ca, dir.resolve("out")).map { (out, mark) =>
      val f = out.resolve(PreviewTrust.FileName)
      val got = certs(load(f))
      val caCert = PreviewTrust.readPem(ca).head
      assert(got.contains(caCert), "内部の CA が入っていない")
      assert(PreviewTrust.defaultAnchors.forall(got.contains), "既定の信頼が欠けている")
      assertEquals(
        java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(f)),
        "rw-r--r--"
      )
      assert(mark.matches("[0-9a-f]{12}"), mark)
      assert(!Files.list(out).iterator.asScala.exists(_.getFileName.toString.endsWith(".tmp")), "作りかけが残っている")
    }
  }

  test("truststore: CA のファイルが証明書でなければ PreviewTrustError") {
    val dir = Files.createTempDirectory("sweka-trust")
    val bad = Files.writeString(dir.resolve("bad.pem"), "not a certificate\n")
    PreviewTrust.write(bad, dir.resolve("out")).attempt.map(r =>
      assert(r.left.exists(_.isInstanceOf[PreviewTrustError]), r.toString)
    ) *>
      PreviewTrust.write(dir.resolve("missing.pem"), dir.resolve("out")).attempt.map(r =>
        assert(r.left.exists(_.isInstanceOf[PreviewTrustError]), r.toString)
      )
  }

  test("JVM の引数: main は java の引数で、command は JAVA_TOOL_OPTIONS の頭に足す（無ければ今までどおり）") {
    val jvm = DeploySpec("app.Main", 8080)
    val cmd = DeploySpec("", 8080, command = List("sh", "-c", "java -jar x.jar"))
    assertEquals(EnvRuntime.command(jvm), EnvRuntime.command(jvm, trust = false))
    assert(!EnvRuntime.command(jvm).exists(_.contains("trustStore")))
    val withTrust = EnvRuntime.command(jvm, trust = true)
    assert(PreviewTrust.jvmOptions.forall(withTrust.contains), withTrust.toString)
    assert(withTrust.indexOf("app.Main") > withTrust.indexOf(PreviewTrust.jvmOptions.head), "main より前に渡す")
    assertEquals(EnvRuntime.command(cmd, trust = true), cmd.command)
    val vars = Map("A" -> "1")
    assertEquals(EnvRuntime.trustEnv(cmd, vars, trust = false), vars)
    assertEquals(EnvRuntime.trustEnv(jvm, vars, trust = true), vars)
    assertEquals(
      EnvRuntime.trustEnv(cmd, vars, trust = true)("JAVA_TOOL_OPTIONS"),
      PreviewTrust.jvmOptions.mkString(" ")
    )
    assertEquals(
      EnvRuntime.trustEnv(cmd, Map("JAVA_TOOL_OPTIONS" -> "-Xmx64m"), trust = true)("JAVA_TOOL_OPTIONS"),
      (PreviewTrust.jvmOptions :+ "-Xmx64m").mkString(" ")
    )
  }

  /** 環境を 1 つ組み立てる（偽の podman. health はすぐ通る）. */
  private def assemble(caFile: Option[Path], remote: Boolean): IO[(FakePodman, Path)] = {
    val work = Files.createTempDirectory("sweka-trust-work")
    val dist = Files.createDirectories(work.resolve("dist"))
    val podman = new FakePodman()
    val cfg = PreviewConfig("pv.example.com", workDir = work, remote = remote, app = PreviewApp(caFile = caFile))
    val rt = new EnvRuntime(podman, new FakeBuckets, cfg, (_, _, _) => IO.pure(Some(200)))
    val p = Project(UUID.randomUUID(), "app", "repo", None, Instant.now)
    val env = Env(
      UUID.randomUUID(),
      p.id,
      p.name,
      "pr-1",
      "ready",
      20001,
      "secret",
      None,
      None,
      None,
      None,
      None,
      Instant.now,
      None,
      None,
      relaySecret = Some("relay")
    )
    rt.start(p, env, DeploySpec("app.Main", 8080), dist, "v1", reset = false).map { r =>
      assertEquals(r, Right(()))
      (podman, work)
    }
  }

  private def appOf(podman: FakePodman): ContainerSpec =
    podman.containers.values.asScala.find(_.name.endsWith("-app")).get

  test("pod: PREVIEW_CA_FILE が無ければ、今までどおり（truststore を作らず、載せない）") {
    assemble(None, remote = false).map { (podman, work) =>
      val app = appOf(podman)
      assertEquals(app.mounts.size, 1)
      assert(!app.command.exists(_.contains("trustStore")))
      assert(!Files.exists(work.resolve("trust")))
    }
  }

  test("pod: PREVIEW_CA_FILE があれば、truststore を読むだけで載せ、java に渡す") {
    val ca = testCa(Files.createTempDirectory("sweka-trust"))
    assemble(Some(ca), remote = false).map { (podman, work) =>
      val app = appOf(podman)
      assert(app.mounts.contains(s"${work.resolve("trust")}:${PreviewTrust.MountDir}:ro"), app.mounts.toString)
      assert(PreviewTrust.jvmOptions.forall(app.command.contains), app.command.toString)
      assert(Files.isRegularFile(work.resolve("trust").resolve(PreviewTrust.FileName)))
    }
  }

  test("pod: ほかの機械の podman なら、truststore をボリュームで渡す") {
    val ca = testCa(Files.createTempDirectory("sweka-trust"))
    assemble(Some(ca), remote = true).map { (podman, _) =>
      val vols = podman.imported.keySet.asScala.filter(_.startsWith(EnvNames.TrustVolumePrefix)).toList
      assertEquals(vols.size, 1, vols.toString)
      assert(EnvNames.idOf(vols.head).isEmpty, "環境の ID に見えると、残骸として消される")
      assert(appOf(podman).mounts.contains(s"${vols.head}:${PreviewTrust.MountDir}:ro"))
    }
  }
}
