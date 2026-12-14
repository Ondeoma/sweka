package sweka.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import org.apache.commons.compress.archivers.tar.{TarArchiveEntry, TarArchiveOutputStream}
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.http4s.*
import org.http4s.client.Client
import org.http4s.client.websocket.WSClient
import org.http4s.headers.Authorization
import sbirds.auth.Crypto
import sbirds.links.StuiMessage
import sweka.auth.{ApiKeys, DeployTokens}
import sweka.core.*
import sweka.db.*

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, InputStream}
import java.nio.file.{Files, Path}
import java.util.UUID
import scala.concurrent.duration.*

/**
 * podman の偽物: 作った pod・コンテナ・ボリュームを覚える. failApp なら、アプリはすぐ止まる.
 * reach は外向きの通信の確かめの結果（既定はつながらない = 絞ってある）.
 */
final class FakePodman(failApp: Boolean = false, var reach: Option[Boolean] = Some(false)) extends Podman {
  val pods = new java.util.concurrent.ConcurrentHashMap[String, Int]()
  val containers = new java.util.concurrent.ConcurrentHashMap[String, ContainerSpec]()
  val removedVolumes = new java.util.concurrent.ConcurrentLinkedQueue[String]()
  val imported = new java.util.concurrent.ConcurrentHashMap[String, Path]()
  val execs = new java.util.concurrent.ConcurrentLinkedQueue[(List[String], Option[String])]()
  val volumesMade = new java.util.concurrent.ConcurrentHashMap[String, Unit]()
  val podNetworks = new java.util.concurrent.ConcurrentHashMap[String, String]()
  val probes = new java.util.concurrent.ConcurrentLinkedQueue[(String, Int)]()

  def podExists(pod: String) = IO(pods.containsKey(pod))
  def createPod(pod: String, addr: String, hostPort: Int, podPort: Int, network: Option[String]) = IO {
    pods.put(pod, hostPort)
    network.foreach(podNetworks.put(pod, _))
  }.void
  def removePod(pod: String) = IO {
    pods.remove(pod)
    containers.keySet.removeIf(_.startsWith(pod))
  }.void
  def run(c: ContainerSpec) = IO(containers.put(c.name, c)).void
  def removeContainer(name: String) = IO(containers.remove(name)).void
  def isRunning(name: String) = IO(containers.containsKey(name) && !(failApp && name.endsWith("-app")))
  def exec(name: String,
           cmd: List[String],
           env: Map[String, String],
           stdin: Option[String],
           maxBytes: Int,
           timeout: FiniteDuration) =
    IO(execs.add(cmd -> stdin)).as(
      ExecResult(0, if cmd.contains("--csv") then "id,name\n1,a\n2,b\n3,c\n" else "", truncated = false)
    )
  def logs(name: String, lines: Int) = IO.pure(s"started $name")
  def removeVolume(name: String) = IO { removedVolumes.add(name); imported.remove(name); volumesMade.remove(name) }.void
  def ensureVolume(name: String) = IO(volumesMade.put(name, ())).void
  def importVolume(name: String, archive: Path) = IO(imported.put(name, archive)).void
  def pods(prefix: String) = IO(pods.keySet.toArray.toList.map(_.toString).filter(_.startsWith(prefix)))
  def volumes(prefix: String) = IO(
    (imported.keySet.toArray.toList ++ volumesMade.keySet.toArray.toList).map(_.toString).filter(_.startsWith(prefix))
  )
  def reachable(image: String, network: Option[String], host: String, port: Int) =
    IO(probes.add((host, port))).as(reach)
  def pruneImages = IO.unit
}

/** S3 の偽物（バケットの名前と、オブジェクトの中身を覚える）. */
final class FakeBuckets extends Buckets {
  val names = new java.util.concurrent.ConcurrentHashMap[String, Unit]()
  val objects = new java.util.concurrent.ConcurrentHashMap[String, Array[Byte]]()
  val allowed = new java.util.concurrent.ConcurrentHashMap[String, String]()
  def configured = true
  def ensure(name: String) = IO(names.put(name, ())).void
  def allow(name: String, keyId: String) = IO(allowed.put(name, keyId)).void
  def delete(name: String) = IO(names.remove(name)).void
  def list(prefix: String) = IO(names.keySet.toArray.toList.map(_.toString).filter(_.startsWith(prefix)))
  def putObject(bucket: String, key: String, file: Path) =
    IO(objects.put(s"$bucket/$key", Files.readAllBytes(file))).void
  def getObject(bucket: String, key: String) =
    Resource.pure[IO, Option[InputStream]](Option(objects.get(s"$bucket/$key")).map(new ByteArrayInputStream(_)))
  def deleteObjects(bucket: String, prefix: String) = IO(objects.keySet.removeIf(_.startsWith(s"$bucket/$prefix"))).void
}

/** 通知の偽物（送った文を覚える）. */
final class FakeNotifier extends Notifier {
  val sent = new java.util.concurrent.ConcurrentLinkedQueue[String]()
  def send(hook: String, m: StuiMessage) = IO(sent.add(m.title)).void
}

/** 配布物（tar.gz）を作る. */
object Tgz {
  def apply(files: (String, String)*): Array[Byte] = {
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

  val spec =
    "main: skea.app.Main\nport: 8090\npreview:\n  postgres: true\n  s3: true\n  env:\n    APP_SECRET: ${random}\n"
  def dist(spec: String = spec, tag: String = "jar"): Array[Byte] =
    apply(".sbirds/deploy.yml" -> spec, "lib/app.jar" -> tag, "static/index.html" -> "<p>")
}

/** ルートを通して確かめるテストの共通部分（DB が要る. podman・S3・通知は偽物）. */
trait ApiFixtures extends DbSuite {

  protected val cfg = ApiConfig(Set.empty, cookieSecure = false, "https://sweka.example.com")

  protected final case class TestEnv(app: HttpApp[IO],
                                     users: UserStore,
                                     projects: ProjectStore,
                                     deploys: DeployStore,
                                     podman: FakePodman,
                                     buckets: FakeBuckets,
                                     notifier: FakeNotifier,
                                     gateway: Gateway,
                                     upstream: Ref[IO, List[Request[IO]]],
                                     probed: Ref[IO, List[String]])

  protected def env(xa: doobie.Transactor[IO],
                    failApp: Boolean = false,
                    remote: Boolean = false,
                    previewKey: Option[(String, String)] = Some(("preview-key", "preview-secret")),
                    shareS3Key: Boolean = false,
                    reach: Option[Boolean] = Some(false)): IO[TestEnv] = {
    val users = new UserStore(xa); val projects = new ProjectStore(xa, testBox); val activity = new ActivityStore(xa)
    val deploys = new DeployStore(xa, testBox)
    val sess = new SessionAuth(users, projects, cfg)
    val podman = new FakePodman(failApp, reach); val buckets = new FakeBuckets; val notifier = new FakeNotifier
    val work = Files.createTempDirectory("sweka-test")
    val pv = PreviewConfig(
      "pv.example.com",
      workDir = work,
      maxEnvs = 100000,
      healthTimeout = 3.seconds,
      s3 = Some(S3Settings("http://s3", "sweka-key", "sweka-secret")),
      s3PublicEndpoint = Some("http://s3"),
      previewKey = previewKey,
      shareS3Key = shareS3Key,
      remote = remote,
      egress = PreviewEgress(probes = List(("10.0.0.5", 5432)))
    )
    for {
      locks <- EnvLocks.create
      upstream <- Ref.of[IO, List[Request[IO]]](Nil)
      probed <- Ref.of[IO, List[String]](Nil)
      // 環境のアプリの代わり: 受け取った要求を覚えて 200 を返す（入口の Cookie を置こうとする Set-Cookie も返す）
      client = Client.fromHttpApp(HttpApp[IO](r =>
        upstream.update(_ :+ r).as(Response[IO](Status.Ok).withEntity("from app").putHeaders(
          Header.Raw(org.typelevel.ci.CIString("Set-Cookie"), "__Host-sweka_gw=planted; Path=/"),
          Header.Raw(org.typelevel.ci.CIString("Set-Cookie"), "app=1; Path=/")
        ))
      ))
      ws = WSClient[IO](respondToPings = false)(_ =>
        Resource.raiseError[IO, Nothing, Throwable](new RuntimeException("ws"))
      )
      gateway <- Gateway.create(pv, cfg, projects, users, sess, client, ws)
      esvc =
        new EnvService(
          projects,
          activity,
          podman,
          buckets,
          pv,
          locks,
          (_, _, relay) => probed.update(_ :+ relay).as(Option.unless(failApp)(200))
        )
      rsvc = new ReleaseService(deploys, esvc, activity, buckets, ReleaseConfig(keep = 2), work)
      psvc = new ProjectService(projects, activity, cfg.publicUrl, rsvc.removeProject)
      dsvc = new DeployService(psvc, deploys, rsvc, activity, notifier, cfg.publicUrl)
      hooks <- HookRoutes.create(projects, esvc)
      rest = new UserRoutes(users, activity, sbirds.auth.IdpDirectory.none, sess).routes <+>
        new ProjectRoutes(psvc, sess).routes <+>
        new EnvRoutes(psvc, esvc, sess).routes <+> new DeployRoutes(psvc, esvc, rsvc, dsvc, sess).routes <+>
        new AgentRoutes(dsvc, sess).routes <+> hooks.routes <+> gateway.routes
      main = Guards(rest <+> new McpRoutes(rest, sess).routes, cfg).orNotFound
    } yield TestEnv(main, users, projects, deploys, podman, buckets, notifier, gateway, upstream, probed)
  }

  protected def key(e: TestEnv, u: User, scopes: List[String] = List("read", "write")): IO[String] = {
    val (k, prefix) = ApiKeys.generate()
    e.users.createKey(u.id, "test", prefix, Crypto.sha256(k), scopes, None).as(k)
  }

  /** 画面のセッション（Cookie の値）. */
  protected def session(e: TestEnv, u: User): IO[String] = {
    val token = Crypto.randomToken()
    e.users.createSession(Crypto.sha256(token), u.id, java.time.Instant.now().plusSeconds(3600)).as(token)
  }

  protected def admin(e: TestEnv, name: String): IO[User] =
    newUser(e.users, name).flatTap(u => e.users.update(u.id, Some(true), None)).map(_.copy(isAdmin = true))

  protected def call(e: TestEnv, method: Method, path: String, key: String, body: Option[Json] = None)
    : IO[(Status, Json)] =
    run(
      e,
      Request[IO](
        method,
        Uri.unsafeFromString(path)
      ).putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, key)))
        .pipe(r => body.fold(r)(r.withEntity(_)(using org.http4s.circe.jsonEncoder)))
    )

  /** 画面のセッション（Cookie）で呼ぶ（画面からの要求として Origin と X-Sweka を付ける）. */
  protected def callAsSession(e: TestEnv, method: Method, path: String, cookie: String, body: Option[Json] = None)
    : IO[(Status, Json)] =
    run(
      e,
      Request[IO](method, Uri.unsafeFromString(path))
        .putHeaders(
          "Cookie" -> s"${cfg.sessionCookieName}=$cookie",
          "Origin" -> cfg.publicUrl,
          Guards.CsrfHeader -> "1"
        )
        .pipe(r => body.fold(r)(r.withEntity(_)(using org.http4s.circe.jsonEncoder)))
    )

  protected def run(e: TestEnv, req: Request[IO]): IO[(Status, Json)] =
    e.app.run(req).flatMap(r =>
      r.bodyText.compile.string.map(s => r.status -> io.circe.parser.parse(s).getOrElse(Json.fromString(s)))
    )

  protected def put(e: TestEnv, path: String, key: String, bytes: Array[Byte]): IO[(Status, Json)] =
    run(
      e,
      Request[IO](Method.PUT, Uri.unsafeFromString(path))
        .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, key)))
        .withBodyStream(fs2.Stream.emits(bytes.toSeq))
    )

  extension [A](a: A) protected def pipe[B](f: A => B): B = f(a)

  protected def str(j: Json, path: String*): String =
    path.foldLeft(
      j.hcursor: io.circe.ACursor
    )(_.downField(_)).as[String].getOrElse(fail(s"${path.mkString(".")} がありません: ${j.noSpaces}"))

  protected def projectName = s"t${UUID.randomUUID().toString.take(8)}"

  /**
   * プロジェクトを作り、デプロイトークンを発行する（トークンは画面のセッションからだけ発行できるので、ストアで直接作る）.
   * 範囲は、これまでのトークンと同じ preview・release・deploy.
   */
  protected def setup(e: TestEnv, owner: User): IO[(String, String)] = {
    val p = projectName
    for {
      created <- e.projects.create(p, "ondeoma/test", owner.id).map(_.get)
      (token, prefix) = DeployTokens.generate()
      _ <- e.projects.createToken(
        created.id,
        "ci",
        prefix,
        Crypto.sha256(token),
        Some(owner.id),
        List("preview", "release", "deploy")
      )
    } yield (p, token)
  }
}
