package sweka.api

import cats.effect.*
import cats.syntax.all.*
import sweka.core.*

import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import scala.concurrent.duration.*

/**
 * 環境の pod の組み立て: pod・PostgreSQL・中継・アプリのコンテナを作り直し、health を待つ. 版のファイル・ボリュームの片付けも.
 * probe は <PODMAN_ADDR>:<ポート><パス> に GET して HTTP の状態を返す（つながらなければ None. 3 つ目は中継の乱数. Relay）.
 */
final class EnvRuntime(podman: Podman,
                       buckets: Buckets,
                       cfg: PreviewConfig,
                       probe: (Int, String, String) => IO[Option[Int]]) {

  val envsDir: Path = cfg.workDir.resolve("envs")
  val uploadsDir: Path = cfg.workDir.resolve("uploads")

  /** 環境に渡す truststore の置き場所（PREVIEW_CA_FILE があるとき. PreviewTrust）. */
  val trustDir: Path = cfg.workDir.resolve("trust")

  /** 環境の版のディレクトリ（WORK_DIR/envs/<ID>/<版>）. */
  def versionDir(id: UUID, version: String): Path = envsDir.resolve(id.toString).resolve(version)

  /** アプリに渡す環境変数（deploy.yml の env と、sweka が渡すもの）. */
  def appEnv(p: Project, env: Env, spec: DeploySpec): Either[String, Map[String, String]] = {
    val url = cfg.url(env.name, p.name)
    DeploySpec.appEnv(spec, Map("public_url" -> url, "random" -> env.secret, "env" -> env.name)).map { m =>
      m ++ Map("PUBLIC_URL" -> url, "HTTP_PORT" -> spec.port.toString, "DEPLOY_ENV" -> DeploySpec.PreviewEnv) ++
        Option.when(spec.static)("STATIC_DIR" -> "/app/static") ++
        (if spec.preview.postgres then
           Map(
             "DATABASE_URL" -> s"jdbc:postgresql://localhost:${DeploySpec.PostgresPort}/${EnvNames.PgUser}",
             "DATABASE_USER" -> EnvNames.PgUser,
             "DATABASE_PASSWORD" -> EnvNames.pgPassword(env.secret)
           )
         else Map.empty) ++
        (if spec.preview.s3 then
           // 環境用の鍵（バケットのポリシーで、このバケットだけを許す）. sweka の鍵は PREVIEW_S3_SHARE_KEY=true のときだけ
           cfg.appS3Key.fold(Map.empty[String, String])((a, k) =>
             Map(
               "S3_ENDPOINT" -> cfg.s3PublicEndpoint.getOrElse(""),
               "S3_BUCKET" -> EnvNames.bucket(env.id),
               "S3_ACCESS_KEY" -> a,
               "S3_SECRET_KEY" -> k
             )
           )
         else Map.empty)
    }
  }

  /** 配布物を受け付けられるか（S3 の設定）. Left は利用者に見せる理由. */
  def acceptable(spec: DeploySpec): Either[String, Unit] =
    if spec.preview.s3 && !buckets.configured then
      Left("deploy.yml に preview.s3: true がありますが、sweka に S3 が設定されていません")
    else if spec.preview.s3 && cfg.appS3Key.isEmpty then Left(ErrorCode.PreviewS3KeyMissing.message)
    else if spec.image.exists(i => !DeploySpec.imageAllowed(i, cfg.appImage :: cfg.appImages)) then
      Left(
        s"${ErrorCode.DeploySpecInvalid.message}: image に ${spec.image.getOrElse("")} は使えません" +
          s"（使えるのは ${(cfg.appImage :: cfg.appImages).mkString("・")}. sweka の APP_IMAGES で足せます）"
      )
    else Right(())

  /** 資源の上限（どのコンテナにも付ける. メモリは別に指定する）. */
  private def limits(pids: Int): List[String] =
    List("--pids-limit", pids.toString) ++
      Option.when(cfg.app.cpus > 0)(List("--cpus", cfg.app.cpus.toString)).toList.flatten

  /** 配布したコードを動かすコンテナ（root でなく、書き込みは tmpfs だけ. 権限はすべて落とす）. */
  private val confined: List[String] =
    List("--cap-drop", "all", "--security-opt", "no-new-privileges", "--read-only") ++
      cfg.app.user.toList.flatMap(u => List("--user", u))

  /** 中継の乱数（呼び出し元が env.relaySecret に入れておく. 無ければ中継を確かめずに作ることになるので、誤りにする）. */
  private def relaySecret(env: Env): IO[String] =
    IO.fromOption(env.relaySecret)(new IllegalStateException(s"環境の中継の乱数がありません（${env.id}）"))

  /** pod を用意してアプリを入れ替え、health を待つ. Left は利用者に見せる理由. env.relaySecret が要る. */
  def start(p: Project, env: Env, spec: DeploySpec, dir: Path, version: String, reset: Boolean)
    : IO[Either[String, Unit]] =
    (acceptable(spec), appEnv(p, env, spec).left.map(m => s"${ErrorCode.DeploySpecInvalid.message}: $m")).tupled match {
      case Left(m) => IO.pure(Left(m))
      case Right((_, vars)) =>
        relaySecret(env).flatMap(relay =>
          assemble(env, spec, dir, version, reset, EnvRuntime.trustEnv(spec, vars, cfg.app.caFile.isDefined), relay)
        )
    }

  /** pod・PostgreSQL・中継・アプリのコンテナを作り直し、health を待つ（relay は中継の乱数）. */
  private def assemble(env: Env,
                       spec: DeploySpec,
                       dir: Path,
                       version: String,
                       reset: Boolean,
                       vars: Map[String, String],
                       relay: String): IO[Either[String, Unit]] = {
    val pod = EnvNames.pod(env.id)
    val envDir = envsDir.resolve(env.id.toString)
    for {
      _ <- IO.whenA(reset)(podman.removePod(pod) *> podman.removeVolume(EnvNames.pgVolume(env.id)) *>
        IO.whenA(buckets.configured)(buckets.delete(EnvNames.bucket(env.id))))
      exists <- podman.podExists(pod)
      _ <- IO.unlessA(exists)(podman.createPod(
        pod,
        cfg.upstreamHost,
        env.hostPort,
        DeploySpec.RelayPort,
        cfg.egress.network
      ))
      _ <- podman.removeContainer(EnvNames.app(env.id)) *> podman.removeContainer(EnvNames.relay(env.id))
      pg <-
        if spec.preview.postgres then startPostgres(env)
        else
          podman.removeContainer(EnvNames.pg(env.id)) *>
            podman.removeVolume(EnvNames.pgVolume(env.id)).as(Right(()))
      r <- pg match {
        case Left(m) => IO.pure(Left(m))
        case Right(_) =>
          for {
            _ <- IO.whenA(spec.preview.s3)(buckets.ensure(EnvNames.bucket(env.id)) *>
              cfg.previewKey.traverse_(k => buckets.allow(EnvNames.bucket(env.id), k._1)))
            file <- writeEnvFile(envDir.resolve("app.env"), vars)
            relayFile <- writeEnvFile(envDir.resolve("relay.env"), Map(Relay.DigestVar -> Relay.digest(relay)))
            app <- appMount(env, dir, version)
            trust <- trustMount
            // 入口からの中継: pod の RelayPort で受けて、入口だけが知る値（Relay）を確かめ、アプリのポート（127.0.0.1 でも）へつなぐ
            // （開発用のログインのアプリは 127.0.0.1 だけで待ち受け、pod の外に出したポートから直接は届かないため）
            _ <- podman.run(ContainerSpec(
              EnvNames.relay(env.id),
              pod,
              cfg.relayImage,
              Relay.command(spec.port),
              envFile = Some(relayFile),
              memoryMb = Some(64),
              extra = limits(1024) ++ confined
            ))
            _ <- podman.run(ContainerSpec(
              EnvNames.app(env.id),
              pod,
              spec.image.getOrElse(cfg.appImage),
              EnvRuntime.command(spec, trust.isDefined),
              envFile = Some(file),
              mounts = s"$app:/app:ro" :: trust.map(t => s"$t:${PreviewTrust.MountDir}:ro").toList,
              memoryMb = Some(spec.memory),
              extra = List("--workdir", "/app") ++ limits(1024) ++ confined
            ))
            h <- waitHealthy(env, spec, relay)
          } yield h
      }
    } yield r
  }

  /**
   * アプリに読み込み専用で載せる配布物（-v の左側）. 手元の podman なら展開したディレクトリ.
   * ほかの機械の podman（PODMAN_REMOTE）ならディレクトリを渡せないので、確かめた中身を固め直して版ごとのボリュームに入れる.
   */
  private def appMount(env: Env, dir: Path, version: String): IO[String] =
    if !cfg.remote then IO.pure(dir.toString)
    else {
      val vol = EnvNames.distVolume(env.id, version)
      Resource.make(IO.blocking(Archive.tempFile(uploadsDir, "pack-", ".tar.gz")))(f =>
        IO.blocking(Files.deleteIfExists(f)).void
      ).use(f => IO.blocking(Archive.pack(dir, f)) *> podman.removeVolume(vol) *> podman.importVolume(vol, f)).as(vol)
    }

  /**
   * 内部の CA を足した truststore を作り、アプリに載せるもの（-v の左側）を返す（PREVIEW_CA_FILE が無ければ None. 今までどおり）.
   * 手元の podman ならディレクトリ、ほかの機械の podman なら中身の印を名前にしたボリューム（同じ中身なら作り直さない）.
   */
  private def trustMount: IO[Option[String]] =
    cfg.app.caFile.traverse { ca =>
      PreviewTrust.write(ca, trustDir).flatMap { (d, mark) =>
        if !cfg.remote then IO.pure(d.toString)
        else {
          val vol = EnvNames.TrustVolumePrefix + mark
          podman.volumes(EnvNames.TrustVolumePrefix).flatMap(vs =>
            if vs.contains(vol) then IO.pure(vol)
            else
              Resource.make(IO.blocking(Archive.tempFile(uploadsDir, "trust-", ".tar.gz")))(f =>
                IO.blocking(Files.deleteIfExists(f)).void
              ).use(f => IO.blocking(Archive.pack(d, f)) *> podman.importVolume(vol, f))
                // 途中で失敗したボリュームを残すと、次から「ある」とみなして中身の無いものを載せてしまう
                .onError { case _ => podman.removeVolume(vol).attempt.void }.as(vol)
          )
        }
      }
    }

  /** PostgreSQL を（動いていなければ）起こし、TCP で受け付けるまで待つ. 読み取り専用のロールも用意する. */
  private def startPostgres(env: Env): IO[Either[String, Unit]] = {
    val name = EnvNames.pg(env.id)
    val pass = EnvNames.pgPassword(env.secret)
    def ready: IO[Boolean] =
      podman.exec(name, List("pg_isready", "-q", "-h", "127.0.0.1", "-U", EnvNames.PgUser), timeout = 10.seconds)
        .map(_.code == 0)
    def waitReady(left: Int): IO[Boolean] =
      ready.flatMap(ok => if ok || left <= 0 then IO.pure(ok) else IO.sleep(1.second) *> waitReady(left - 1))
    for {
      running <- podman.isRunning(name)
      _ <- IO.unlessA(running)(
        podman.removeContainer(name) *> podman.ensureVolume(EnvNames.pgVolume(env.id)) *>
          writeEnvFile(
            envsDir.resolve(env.id.toString).resolve("pg.env"),
            Map("POSTGRES_USER" -> EnvNames.PgUser, "POSTGRES_PASSWORD" -> pass, "POSTGRES_DB" -> EnvNames.PgUser)
          ).flatMap(f =>
            podman.run(ContainerSpec(
              name,
              EnvNames.pod(env.id),
              cfg.pgImage,
              List("postgres", "-c", "shared_buffers=32MB", "-c", "max_connections=40"),
              envFile = Some(f),
              mounts = List(s"${EnvNames.pgVolume(env.id)}:/var/lib/postgresql/data"),
              memoryMb = Some(256),
              extra = limits(256)
            ))
          )
      )
      ok <- waitReady(90)
      r <-
        if !ok then podman.logs(name, 20).map(l => Left(s"PostgreSQL が起動しませんでした: ${l.takeRight(800)}"))
        else
          podman.exec(
            name,
            List("psql", "-X", "-q", "-v", "ON_ERROR_STOP=1", "-U", EnvNames.PgUser, "-d", EnvNames.PgUser),
            stdin = Some(EnvSql.readOnlyRole)
          ).map(x =>
            if x.code == 0 then Right(()) else Left(s"PostgreSQL の読み取り専用のロールを作れませんでした: ${x.out.take(500)}")
          )
    } yield r
  }

  /** 環境変数のファイル（本人だけが読める. 値をコマンドラインに出さないため）. */
  private def writeEnvFile(f: Path, vars: Map[String, String]): IO[Path] = IO.blocking {
    Files.createDirectories(f.getParent)
    Files.deleteIfExists(f)
    Files.createFile(f, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    Files.writeString(f, vars.toList.sortBy(_._1).map((k, v) => s"$k=$v").mkString("", "\n", "\n"))
    f
  }

  /** health が 2xx・3xx を返すまで待つ. アプリが止まったら、すぐに失敗にする. */
  private def waitHealthy(env: Env, spec: DeploySpec, relay: String): IO[Either[String, Unit]] = {
    val deadline = cfg.healthTimeout.toSeconds.toInt
    def loop(i: Int): IO[Either[String, Unit]] =
      probe(env.hostPort, spec.health, relay).flatMap {
        case Some(s) if s >= 200 && s < 400 => IO.pure(Right(()))
        case last =>
          podman.isRunning(EnvNames.app(env.id)).flatMap { running =>
            if !running then IO.pure(Left("アプリが止まりました（ログを見てください）"))
            else if i >= deadline then
              IO.pure(Left(s"${deadline} 秒待っても ${spec.health} が通りませんでした${last.fold("")(s => s"（HTTP $s）")}"))
            else IO.sleep(1.second) *> loop(i + 1)
          }
      }
    IO.sleep(1.second) *> loop(1)
  }

  /**
   * 版（展開したディレクトリ・配布物・ほかの機械の podman なら版のボリューム）を消す. keep の版だけを残す（None ならすべて消す）.
   * only を指定すると、その版だけを消す（失敗した配布の後片付け）.
   */
  def removeVersions(id: UUID, keep: Option[String], only: Option[String] = None): IO[Unit] = {
    def target(version: String) = only.forall(_ == version) && !keep.contains(version)
    IO.blocking(Archive.children(envsDir.resolve(id.toString)).filter { p =>
      val n = p.getFileName.toString
      if Files.isDirectory(p) then target(n) else n.endsWith(".tar.gz") && target(n.stripSuffix(".tar.gz"))
    }).flatMap(_.traverse_(p => IO.blocking(Archive.removeTree(p)))) *>
      IO.whenA(cfg.remote)(podman.volumes(EnvNames.distVolumePrefix(id)).flatMap(
        _.filter(v => target(v.stripPrefix(EnvNames.distVolumePrefix(id)))).traverse_(podman.removeVolume)
      ))
  }

  /** 環境の pod・ボリューム・バケット・展開したファイルを消す（DB の行は呼び出し元が消す）. */
  def destroy(id: UUID): IO[Unit] =
    podman.removePod(EnvNames.pod(id)) *> podman.removeVolume(EnvNames.pgVolume(id)) *>
      podman.volumes(EnvNames.distVolumePrefix(id)).flatMap(_.traverse_(podman.removeVolume)) *>
      IO.whenA(buckets.configured)(buckets.delete(EnvNames.bucket(id))) *>
      IO.blocking(Archive.removeTree(envsDir.resolve(id.toString)))
}

object EnvRuntime {

  /**
   * アプリのコンテナで動かすコマンド（main なら java で、command ならそのまま. どちらもシェルを通さない）.
   * trust なら java に内部の CA を足した truststore を渡す（PreviewTrust）.
   */
  def command(spec: DeploySpec, trust: Boolean = false): List[String] =
    if spec.jvm then
      List("java", "-XX:MaxRAMPercentage=60", "--sun-misc-unsafe-memory-access=allow") ++
        (if trust then PreviewTrust.jvmOptions else Nil) ++ List("-cp", "/app/lib/*", spec.main)
    else spec.command

  /**
   * command のアプリの環境変数: trust なら、中で動く JVM にも truststore を渡す（JAVA_TOOL_OPTIONS の頭に足す.
   * deploy.yml の値は後ろに残すので、同じ設定があればそちらが勝つ）. main のアプリは java の引数で渡す.
   */
  def trustEnv(spec: DeploySpec, vars: Map[String, String], trust: Boolean): Map[String, String] =
    if !trust || spec.jvm then vars
    else
      vars.updated(
        "JAVA_TOOL_OPTIONS",
        (PreviewTrust.jvmOptions ++ vars.get("JAVA_TOOL_OPTIONS").filter(_.trim.nonEmpty).toList).mkString(" ")
      )
}
