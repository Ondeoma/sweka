package sweka.app

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import doobie.implicits.*
import org.http4s.*
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import sbirds.http.ServerTls.buildWithTls
import sweka.api.*
import sbirds.auth.{IdpDirectory, OidcClient, OidcConfig}
import sweka.auth.SecretBox
import sweka.core.ErrorCode
import sbirds.http.{Errors, Health, JdkWebSocket, Spa, UserEventRoutes, UserReconciler}
import sweka.db.*
import sbirds.observe.{HttpClientTelemetry, HttpTelemetry, Metrics, RumRoutes, Telemetry}

import scala.concurrent.duration.*

final case class AppConfig(port: Int,
                           db: DbConfig,
                           oidc: Option[OidcConfig],
                           api: ApiConfig,
                           staticDir: Option[String],
                           preview: PreviewConfig,
                           release: ReleaseConfig,
                           outbound: sbirds.net.NetGuard.Policy,
                           podman: List[String],
                           nodeId: String,
                           bindHost: com.comcast.ip4s.Host,
                           appSecret: String)

object Main extends IOApp.Simple {

  // ログにトレースの ID・操作したユーザーを載せるため、IOLocal の文脈を Java のライブラリから見えるようにする
  // （IORuntime を作る前に設定する必要がある. オブジェクトの初期化は main より先に動く）
  Telemetry.prepare()

  private val version =
    Option(getClass.getPackage.getImplementationVersion).orElse(sys.env.get("APP_VERSION")).getOrElse("dev")

  private given org.typelevel.log4cats.LoggerFactory[IO] = org.typelevel.log4cats.slf4j.Slf4jFactory.create[IO]

  def run: IO[Unit] =
    for {
      loaded <- Config.load
      cfg = loaded.copy(api = loaded.api.copy(version = version))
      n <- Database.migrateWithRetry(cfg.db)
      _ <- sbirds.observe.Log.println(s"[sweka] database migrated ($n migration(s) applied); node ${cfg.nodeId}")
      _ <- (for {
        _ <- Telemetry.resource("sweka", version, runtime)
        xa <- Database.transactor(cfg.db)
        _ <- gauges(xa)
        http <- EmberClientBuilder.default[IO].withTimeout(30.seconds).build.map(HttpClientTelemetry(_))
        // 入口の中継（長く続く応答〈SSE など〉を切らないよう、要求全体の時間は区切らない）と health の確認
        relay <- EmberClientBuilder.default[IO].withTimeout(Duration.Inf).withMaxTotal(512).withMaxPerKey(_ => 128)
          .build
        ws <- JdkWebSocket.client(5.seconds)
        // stui の受信 Webhook へ送る（宛先は送るたびに確かめる. 内部のアドレスは OUTBOUND_ALLOW_HOSTS などで許したものだけ）
        outHttp <- sbirds.net.NetGuard.client(cfg.outbound).map(HttpClientTelemetry(_))
        buckets <- cfg.preview.s3.fold(Resource.pure[IO, Buckets](Buckets.none))(Buckets.s3)
        users = new UserStore(xa)
        box = SecretBox(cfg.appSecret, sbirds.auth.SecretBox.previous(sys.env.get("APP_SECRET_PREVIOUS")))
        projects = new ProjectStore(xa, box)
        deployStore = new DeployStore(xa, box)
        activity = new ActivityStore(xa)
        lock = new JobLock(xa, cfg.nodeId)
        // 保存した秘密の値を今の形にする（平文の値を暗号化して移し、前の形式・前の鍵の値を書き直す. 1 台だけ）
        _ <- StoredSecrets.run(xa, lock, box).background
        oidc <- Resource.eval(cfg.oidc.traverse(OidcClient.create(_, http)))
        sess = new SessionAuth(users, projects, cfg.api)
        locks <- Resource.eval(EnvLocks.create)
        podman = new PodmanCli(cfg.podman)
        envSvc =
          new EnvService(
            projects,
            activity,
            podman,
            buckets,
            cfg.preview,
            locks,
            probe(relay, cfg.preview.upstreamHost)
          )
        cleanup = new EnvCleanup(projects, podman, buckets, cfg.preview, envSvc, envSvc.runtime)
        releaseSvc = new ReleaseService(deployStore, envSvc, activity, buckets, cfg.release, cfg.preview.workDir)
        projectSvc = new ProjectService(projects, activity, cfg.api.publicUrl, releaseSvc.removeProject)
        deploySvc =
          new DeployService(projectSvc, deployStore, releaseSvc, activity, Notifier.stui(outHttp), cfg.api.publicUrl)
        gateway <- Resource.eval(Gateway.create(cfg.preview, cfg.api, projects, users, sess, relay, ws))
        hooks <- Resource.eval(HookRoutes.create(projects, envSvc))
        _ <- Resource.eval(startup(cleanup, cfg))
        _ <- purgeLoop(users, projects, activity, cleanup, releaseSvc, lock).background
        // DB に無い pod などの残骸と、使っていないイメージ（起動時にも片付けるので、間隔は長くてよい）
        _ <- Periodic.run(1.hour, 1.hour, ErrorCode.CleanupFailed)(lock.exclusive("orphans", 50.minutes)(
          cleanup.removeOrphans(startup = false) *> cleanup.pruneImages
        ).void).background
        // 承認済みで待っているデプロイを始める（agent の問い合わせでも始める. 取りこぼしの手当て）
        _ <- Periodic.run(30.seconds, 30.seconds, ErrorCode.Unexpected)(lock.exclusive("deploy", 25.seconds)(
          deploySvc.advanceAll
        ).void).background
        // IdP（sruru）で使えなくなった利用者を止める・戻す（知らせの受け口と、取りこぼしの保険の 1 日 1 回の照らし合わせ. OIDC を使うときだけ）
        idpEvents = new IdpUserEvents(users)
        _ <- UserReconciler.optional(oidc, http, lock, idpEvents)(users.idpSubs).background
        rest =
          // ロードバランサー用のヘルスチェック。DB（プライマリ）に書けない状態なら 503
          // （例外の文〈接続先のホストなど〉は外に出さず、ログにだけ残す）
          Health.routes(
            Database.isPrimary(xa),
            s"ok ${cfg.nodeId}",
            e => sbirds.observe.Log.report(ErrorCode.HealthCheckFailed, e.toString)
          ) <+>
            new AuthRoutes(oidc, users, activity, sess, cfg.api).routes <+>
            gateway.routes <+>
            new UserRoutes(users, activity, new IdpDirectory(http, cfg.oidc), sess).routes <+>
            new ProjectRoutes(projectSvc, sess).routes <+>
            new EnvRoutes(projectSvc, envSvc, sess).routes <+>
            new DeployRoutes(projectSvc, envSvc, releaseSvc, deploySvc, sess).routes <+>
            new AgentRoutes(deploySvc, sess).routes <+>
            hooks.routes <+>
            RumRoutes.routes
        withMcp = UserEventRoutes.optional(oidc, idpEvents) <+> rest <+> new McpRoutes(rest, sess).routes
        all <-
          Resource.eval(cfg.staticDir.traverse(spa(_, cfg.oidc.map(_.issuer), sess.appNames))).map(_.fold(withMcp)(
            withMcp <+> _
          ))
        httpApp <- HttpTelemetry(
          Guards.recovered(Guards(RateLimits(all, cfg.api.rateLimit), cfg.api, cfg.preview.maxDistBytes).orNotFound),
          List("/api", "/auth", "/mcp"),
          sbirds.http.RateLimit.clientIp(_, cfg.api.rateLimit.trustedProxies)
        )
        _ <- EmberServerBuilder.default[IO]
          // 開発用のログイン（名前だけで入れる）のときは、同じ LAN からも入れないよう、この機械の中だけで待ち受ける
          .withHost(cfg.bindHost)
          .withPort(Port.fromInt(cfg.port).getOrElse(port"8080"))
          .withShutdownTimeout(5.seconds)
          // 入口（環境のホスト宛て）は Guards の外に置く（環境のアプリの応答・本文の大きさに手を加えない）
          .withHttpWebSocketApp(wsb => Guards.recovered(gateway.app(httpApp, wsb)))
          // HTTP_TLS_CERT_FILE・HTTP_TLS_KEY_FILE があれば TLS で待ち受ける（sbirds-lib の ServerTls. 無ければ build と同じ）
          .buildWithTls
        _ <- Resource.eval(sbirds.observe.Log.println(
          s"[sweka] listening on :${cfg.port} (${cfg.api.publicUrl}; 環境は ${cfg.preview.url("<環境>", "<プロジェクト>")})"
        ))
      } yield ()).useForever
    } yield ()

  /** 環境のアプリの health を確かめる（<PODMAN_ADDR>:<ポート><パス> に GET. つながらなければ None）. */
  /** health の確認（中継が確かめる値〈Relay〉を付ける）. */
  private def probe(client: Client[IO], host: String)(port: Int, path: String, relay: String): IO[Option[Int]] =
    Uri.fromString(s"http://$host:$port$path").toOption.fold(IO.pure(Option.empty[Int]))(u =>
      client.run(Request[IO](Method.GET, u, headers = Relay.headers(relay))).use(r => IO.pure(Some(r.status.code)))
        .timeout(5.seconds)
        .handleError(_ => None)
    )

  /** 起動したとき: 途中で止まった配布を失敗にし、DB に無い pod などを片付ける（podman が使えなくても起動は続ける）. */
  private def startup(envs: EnvCleanup, cfg: AppConfig): IO[Unit] =
    IO.whenA(cfg.oidc.isEmpty)(
      sbirds.observe.Log.println("[sweka] WARNING: OIDC が未設定です。開発用のログイン（DEV_LOGIN）を使います。本番では使わないでください")
    ) *> envs.recoverInterrupted.flatMap(n =>
      IO.whenA(n > 0)(sbirds.observe.Log.println(s"[sweka] 途中で止まった配布 $n 件を失敗にしました"))
    ) *> envs.removeOrphans(startup = true).void.handleErrorWith(e =>
      sbirds.observe.Log.report(ErrorCode.CleanupFailed, e.getMessage)
    )

  /** DB から定期的に読むメトリクス（skorimako のダッシュボード・アラート用）。 */
  private def gauges(xa: doobie.Transactor[IO]): Resource[IO, Unit] = {
    def q(sqlText: doobie.Fragment): IO[Long] = sqlText.query[Long].unique.transact(xa)
    List(
      Metrics.gauge(
        "sweka.users.total",
        "有効なユーザーの数"
      )(q(sql"select count(*) from app_user where not disabled and idp_revoked_at is null")),
      Metrics.gauge("sweka.projects.total", "プロジェクトの数")(q(sql"select count(*) from project")),
      Metrics.gauge("sweka.envs.total", "環境の数")(q(sql"select count(*) from env")),
      Metrics.gauge("sweka.envs.failed", "失敗している環境の数")(q(sql"select count(*) from env where status = 'failed'"))
    ).sequence_
  }

  /**
   * 定期処理（1 ノードだけ）: 期限切れのセッション・入口の短命のトークン・監査ログ（2 年後）を消し、使われない環境（IDLE_DAYS）と、
   * 古いリリースの配布物を片付ける.
   */
  private def purgeLoop(users: UserStore,
                        projects: ProjectStore,
                        activity: ActivityStore,
                        envs: EnvCleanup,
                        releases: ReleaseService,
                        lock: JobLock): IO[Unit] =
    Periodic.run(10.minutes, 10.minutes, ErrorCode.PurgeFailed)(lock.exclusive("purge", 9.minutes)(
      IO.realTimeInstant.flatMap(now => users.purgeExpired(now) *> projects.purgeExpiredTokens(now)) *>
        activity.purgeAudit(730).void *>
        envs.purgeIdle.flatMap(n => IO.whenA(n > 0)(sbirds.observe.Log.println(s"[sweka] 使われない環境 $n 個を消しました"))) *>
        releases.purge.flatMap(n => IO.whenA(n > 0)(sbirds.observe.Log.println(s"[sweka] 古いリリース $n 件の配布物を片付けました")))
    ).void)

  /** ビルド済みの画面の配信。存在しないパスは index.html（SPA）。CSP は index.html の中身（インラインのスクリプトのハッシュ）から起動時に作る。 */
  private def spa(dir: String, idp: Option[String], names: Request[IO] => IO[Map[String, String]]): IO[HttpRoutes[IO]] =
    Spa.indexHtml(dir).map { html =>
      val csp = Guards.pageCsp(html, RumRoutes.origin, idp)
      Spa.routes(
        dir,
        Spa.startsWith("api", "auth", "mcp"),
        notFound = Errors.respond(ErrorCode.PageNotFound),
        finish = (_, r) => r.putHeaders("Content-Security-Policy" -> csp),
        appNames = names
      )
    }
}
