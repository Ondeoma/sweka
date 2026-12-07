package sweka.api

import cats.effect.*
import cats.syntax.all.*
import fs2.Stream
import io.circe.Json
import io.circe.syntax.*
import sbirds.auth.Crypto
import sbirds.observe.Log
import sbirds.shared.AppError
import sweka.core.*
import sweka.db.*
import sweka.shared.*

import Res.fail

import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import scala.concurrent.duration.*

/** 配布の指定（?sha=&ref=&reset=&wait=）. */
final case class DeployOpts(sha: Option[String], ref: Option[String], reset: Boolean, await: Boolean)

/** 配布の結果. accepted は wait=false で受け付けだけしたとき. */
final case class DeployOutcome(result: DeployResultDto, accepted: Boolean)

/**
 * 環境の操作: 配布物を受け取って展開し、podman の pod（アプリ＋PostgreSQL＋中継）を作る・入れ替え、health を待つ.
 * probe は 127.0.0.1:<ポート><パス> に GET して HTTP の状態を返す（つながらなければ None）.
 */
final class EnvService(projects: ProjectStore,
                       activity: ActivityStore,
                       podman: Podman,
                       buckets: Buckets,
                       cfg: PreviewConfig,
                       locks: EnvLocks,
                       probe: (Int, String) => IO[Option[Int]]) {

  private val envsDir = cfg.workDir.resolve("envs")
  private val uploadsDir = cfg.workDir.resolve("uploads")

  def dto(e: Env): EnvDto = EnvDto(
    e.id,
    e.project,
    e.name,
    e.status,
    cfg.url(e.name, e.project),
    e.version,
    e.sha,
    e.ref,
    e.message,
    e.spec.map(_.launch),
    e.spec.exists(_.preview.postgres),
    e.spec.exists(_.preview.s3),
    e.createdAt,
    e.deployedAt,
    e.lastAccessAt
  )

  def all: IO[List[EnvDto]] = projects.envs(None).map(_.map(dto))

  /** プロジェクトの環境. */
  def ofProject(id: UUID): IO[List[EnvDto]] = projects.envs(Some(id)).map(_.map(dto))

  def get(p: Project, name: String): Res[Env] =
    projects.env(p.id, name).map(_.toRight(AppError(ErrorCode.EnvNotFound)))

  // ---------------------------------------------------------------- 配布

  /** 配布物を受け取り、環境を作る・入れ替える. body は tar.gz. */
  def deploy(p: Project, c: Caller, name: String, body: Stream[IO, Byte], opts: DeployOpts): Res[DeployOutcome] =
    if !Rules.envName(name) then fail(ErrorCode.EnvNameInvalid)
    else
      saveUpload(body).flatMap { upload =>
        val job = locks.run((p.id, name))(fail[DeployOutcome](ErrorCode.DeploySuperseded))(
          prepare(p, c, name, opts).flatMap {
            case Left(e) => IO.pure(Left(e))
            case Right(env) =>
              val run = install(p, env, upload, opts, c).guarantee(IO.blocking(Files.deleteIfExists(upload)).void)
              if opts.await then run.map(r => Right(DeployOutcome(r, accepted = false)))
              else
                // 受け付けだけして、残りは裏で続ける（ロックは裏の処理が終わるまで持つ）
                Deferred[IO, Unit].flatMap { started =>
                  (started.complete(()) *> run).void.handleErrorWith(e =>
                    Log.report(ErrorCode.DeployFailed, e.toString)
                  ).start *> started.get.as(Right(DeployOutcome(DeployResultDto(dto(env), ""), accepted = true)))
                }
          }
        )
        // 受け取った配布物は、処理が終われば消す（準備ができたら版の配布物として残す. install を参照）
        job.flatTap(r => IO.whenA(r.isLeft)(IO.blocking(Files.deleteIfExists(upload)).void))
      }

  /** 受け取った本文を一時ファイルに書く（本文の上限は Guards の BodyLimit が掛ける）. */
  private def saveUpload(body: Stream[IO, Byte]): IO[Path] =
    IO.blocking {
      Files.createDirectories(uploadsDir)
      Files.createTempFile(uploadsDir, "dist-", ".tar.gz")
    }.flatMap(f =>
      body.through(fs2.io.file.Files[IO].writeAll(fs2.io.file.Path.fromNioPath(f))).compile.drain.as(f)
        .onError(_ => IO.blocking(Files.deleteIfExists(f)).void)
    )

  /** 環境の行を用意する（無ければ上限を確かめて作る）. 状態は deploying にする. */
  private def prepare(p: Project, c: Caller, name: String, opts: DeployOpts): Res[Env] =
    projects.env(p.id, name).flatMap {
      case Some(e) => projects.markDeploying(e.id, opts.sha, opts.ref) *> projects.envById(e.id).map(_.toRight(
          AppError(ErrorCode.EnvNotFound)
        ))
      case None =>
        projects.countEnvs.flatMap {
          case n if n >= cfg.maxEnvs => fail(ErrorCode.EnvLimit, s"同時に置ける環境は ${cfg.maxEnvs} 個までです。使っていない環境を消してください")
          case _ =>
            for {
              port <- freePort
              id <- projects.createEnv(p.id, name, port, Crypto.randomToken(24), c.label)
              _ <- id.traverse_(i => projects.markDeploying(i, opts.sha, opts.ref))
              e <- id.flatTraverse(projects.envById)
              _ <- e.traverse_(x =>
                activity.audit(
                  c.userId,
                  c.via,
                  "env.create",
                  Some(s"${p.name}/$name"),
                  Json.obj("by" -> c.label.asJson),
                  Some(p.id)
                )
              )
            } yield e.toRight(AppError(ErrorCode.EnvNotFound))
        }
    }

  /**
   * pod のアプリを出すポート（ほかの環境が使っておらず、今あいているもの）.
   * podman がほかの機械（PODMAN_REMOTE）なら、この機械では空きを確かめない（重なれば pod を作るときに失敗する）.
   */
  private def freePort: IO[Int] = projects.usedPorts.flatMap { used =>
    IO.blocking {
      val rnd = new java.util.Random()
      Iterator.continually(20000 + rnd.nextInt(10000)).take(200).find { p =>
        !used.contains(p) &&
        (cfg.remote || scala.util.Try {
          val s = new java.net.ServerSocket(p, 1, java.net.InetAddress.getLoopbackAddress)
          s.close()
        }.isSuccess)
      }.getOrElse(throw new IllegalStateException("あいているポートが見つかりません"))
    }
  }

  private val versionFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

  /** 版の配布物（受け取った tar.gz. 準備ができた版だけ残す. リリースにするときに使う）. */
  def archiveOf(env: Env): Option[Path] =
    env.version.map(v => envsDir.resolve(env.id.toString).resolve(s"$v.tar.gz"))

  /** 展開して pod を作り、health を待つ. 失敗は環境を failed にして結果に入れる（例外にしない）. */
  private def install(p: Project, env: Env, upload: Path, opts: DeployOpts, c: Caller): IO[DeployResultDto] =
    IO.realTimeInstant.flatMap { now =>
      val version = versionFormat.format(now) + opts.sha.fold("")(s => "-" + s.filter(_.isLetterOrDigit).take(12))
      val dir = envsDir.resolve(env.id.toString).resolve(version)
      def failed(msg: String, spec: Option[DeploySpec]): IO[DeployResultDto] =
        for {
          logs <- podman.logs(EnvNames.app(env.id), 100).handleError(_ => "")
          t <- IO.realTimeInstant
          _ <- projects.markFailed(env.id, msg.take(2000), Some(version), spec, t)
          _ <- activity.audit(
            c.userId,
            c.via,
            "env.failed",
            Some(s"${p.name}/${env.name}"),
            Json.obj("version" -> version.asJson),
            Some(p.id)
          )
          e <- projects.envById(env.id)
        } yield DeployResultDto(dto(e.getOrElse(env)), logs)

      val steps: IO[DeployResultDto] =
        IO.blocking(Archive.extract(upload, dir, Archive.Limits.forDist(cfg.maxDistBytes))).flatMap {
          case Left(m) => failed(s"${ErrorCode.DistInvalid.message}: $m", None)
          case Right(_) =>
            IO.blocking(Archive.readSpec(dir)).flatMap {
              case Left(m) => failed(m, None)
              case Right(spec) if spec.preview.s3 && !buckets.configured =>
                failed("deploy.yml に preview.s3: true がありますが、sweka に S3 が設定されていません", Some(spec))
              case Right(spec) =>
                start(p, env, spec, dir, version, opts.reset).flatMap {
                  case Left(m) => failed(m, Some(spec))
                  case Right(_) =>
                    for {
                      t <- IO.realTimeInstant
                      // 受け取った配布物を版の配布物として残す（「この版をリリースにする」で、確かめたものと同じものを使う）
                      _ <- IO.blocking(Files.move(
                        upload,
                        dir.resolveSibling(s"$version.tar.gz"),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING
                      ))
                      _ <- projects.markReady(env.id, version, spec, t)
                      _ <- activity.audit(
                        c.userId,
                        c.via,
                        "env.deploy",
                        Some(s"${p.name}/${env.name}"),
                        Json.obj("version" -> version.asJson, "sha" -> opts.sha.asJson, "reset" -> opts.reset.asJson),
                        Some(p.id)
                      )
                      _ <- removeOldVersions(env.id, version)
                      logs <- podman.logs(EnvNames.app(env.id), 30).handleError(_ => "")
                      e <- projects.envById(env.id)
                    } yield DeployResultDto(dto(e.getOrElse(env)), logs)
                }
            }
        }
      steps.handleErrorWith { e =>
        Log.report(ErrorCode.DeployFailed, s"${p.name}/${env.name}: ${e.getMessage}") *>
          failed(
            s"${ErrorCode.DeployFailed.message}（${ErrorCode.DeployFailed.code}）: ${String.valueOf(e.getMessage).take(500)}",
            None
          )
      }
    }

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
           Map(
             "S3_ENDPOINT" -> cfg.s3PublicEndpoint.getOrElse(""),
             "S3_BUCKET" -> EnvNames.bucket(env.id),
             // 環境用の鍵があればそれを（バケットのポリシーで、このバケットだけを許す）. 無ければ sweka の鍵
             "S3_ACCESS_KEY" -> cfg.previewKey.map(_._1).orElse(cfg.s3.map(_.accessKey)).getOrElse(""),
             "S3_SECRET_KEY" -> cfg.previewKey.map(_._2).orElse(cfg.s3.map(_.secretKey)).getOrElse("")
           )
         else Map.empty)
    }
  }

  /** pod を用意してアプリを入れ替え、health を待つ. Left は利用者に見せる理由. */
  private def start(p: Project, env: Env, spec: DeploySpec, dir: Path, version: String, reset: Boolean)
    : IO[Either[String, Unit]] =
    appEnv(p, env, spec) match {
      case Left(m) => IO.pure(Left(s"${ErrorCode.DeploySpecInvalid.message}: $m"))
      case Right(_) if spec.image.exists(i => !DeploySpec.imageAllowed(i, cfg.appImage :: cfg.appImages)) =>
        IO.pure(Left(
          s"${ErrorCode.DeploySpecInvalid.message}: image に ${spec.image.getOrElse("")} は使えません" +
            s"（使えるのは ${(cfg.appImage :: cfg.appImages).mkString("・")}. sweka の APP_IMAGES で足せます）"
        ))
      case Right(vars) =>
        val pod = EnvNames.pod(env.id)
        val envDir = envsDir.resolve(env.id.toString)
        for {
          _ <- IO.whenA(reset)(podman.removePod(pod) *> podman.removeVolume(EnvNames.pgVolume(env.id)) *>
            IO.whenA(buckets.configured)(buckets.delete(EnvNames.bucket(env.id))))
          exists <- podman.podExists(pod)
          _ <- IO.unlessA(exists)(podman.createPod(pod, cfg.upstreamHost, env.hostPort, DeploySpec.RelayPort))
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
                app <- appMount(env, dir, version)
                // 入口からの中継: pod の RelayPort で受けて、アプリのポート（127.0.0.1 でも）へつなぐ
                // （開発用のログインのアプリは 127.0.0.1 だけで待ち受け、pod の外に出したポートから直接は届かないため）
                _ <- podman.run(ContainerSpec(
                  EnvNames.relay(env.id),
                  pod,
                  cfg.relayImage,
                  List(
                    "tcpsvd",
                    "-c",
                    "200",
                    "0.0.0.0",
                    DeploySpec.RelayPort.toString,
                    "nc",
                    "127.0.0.1",
                    spec.port.toString
                  ),
                  memoryMb = Some(32),
                  extra = List("--cap-drop", "all")
                ))
                _ <- podman.run(ContainerSpec(
                  EnvNames.app(env.id),
                  pod,
                  spec.image.getOrElse(cfg.appImage),
                  EnvService.command(spec),
                  envFile = Some(file),
                  mounts = List(s"$app:/app:ro"),
                  memoryMb = Some(spec.memory),
                  extra = List("--workdir", "/app", "--cap-drop", "all", "--security-opt", "no-new-privileges")
                ))
                h <- waitHealthy(env, spec)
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
      Resource.make(IO.blocking(Files.createTempFile(uploadsDir, "pack-", ".tar.gz")))(f =>
        IO.blocking(Files.deleteIfExists(f)).void
      ).use(f => IO.blocking(Archive.pack(dir, f)) *> podman.removeVolume(vol) *> podman.importVolume(vol, f)).as(vol)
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
        podman.removeContainer(name) *>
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
              memoryMb = Some(256)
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
            stdin = Some(
              s"""do $$$$ begin
                 |  if not exists (select from pg_roles where rolname = '${EnvNames.PgReadOnly}') then
                 |    create role ${EnvNames.PgReadOnly} login;
                 |  end if;
                 |end $$$$;
                 |grant pg_read_all_data to ${EnvNames.PgReadOnly};
                 |alter role ${EnvNames.PgReadOnly} nosuperuser nocreatedb nocreaterole noinherit connection limit 3;
                 |alter role ${EnvNames.PgReadOnly} set default_transaction_read_only = on;
                 |alter role ${EnvNames.PgReadOnly} set statement_timeout = '10s';
                 |alter role ${EnvNames.PgReadOnly} set idle_in_transaction_session_timeout = '10s';
                 |revoke temporary on database ${EnvNames.PgUser} from public;
                 |""".stripMargin
            )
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
  private def waitHealthy(env: Env, spec: DeploySpec): IO[Either[String, Unit]] = {
    val deadline = cfg.healthTimeout.toSeconds.toInt
    def loop(i: Int): IO[Either[String, Unit]] =
      probe(env.hostPort, spec.health).flatMap {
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

  /** 古い版（展開したディレクトリ・配布物・ほかの機械の podman なら版のボリューム）を消す. */
  private def removeOldVersions(id: UUID, keep: String): IO[Unit] = IO.blocking {
    val d = envsDir.resolve(id.toString)
    if Files.isDirectory(d) then {
      val s = Files.list(d)
      try s.toArray.toList.map(_.asInstanceOf[Path]).filter { p =>
          val n = p.getFileName.toString
          (Files.isDirectory(p) && n != keep) || (n.endsWith(".tar.gz") && n != s"$keep.tar.gz")
        }
      finally s.close()
    } else Nil
  }.flatMap(_.traverse_(p => IO.blocking(Archive.removeTree(p)))) *>
    IO.whenA(cfg.remote)(podman.volumes(EnvNames.distVolumePrefix(id)).flatMap(
      _.filterNot(_ == EnvNames.distVolume(id, keep)).traverse_(podman.removeVolume)
    ))

  // ---------------------------------------------------------------- 参照・削除

  def logs(env: Env, lines: Int): IO[String] = podman.logs(EnvNames.app(env.id), lines)

  /** 環境を消す（pod・ボリューム・バケット・展開したファイル・DB の行）. */
  def delete(p: Project, env: Env, c: Caller, reason: String): Res[Unit] =
    deleteAs(p, env, c.userId, c.via, reason)

  /** 消す（actor・via は監査ログに残す操作した人と経路. 後始末は None・system）. */
  def deleteAs(p: Project, env: Env, actor: Option[UUID], via: String, reason: String): Res[Unit] =
    locks.run((p.id, env.name))(fail[Unit](ErrorCode.DeploySuperseded))(
      destroy(env).attempt.flatMap {
        case Left(e) =>
          fail[Unit](ErrorCode.CleanupFailed, s"${p.name}/${env.name}: ${String.valueOf(e.getMessage).take(500)}")
        case Right(_) =>
          activity.audit(
            actor,
            via,
            "env.delete",
            Some(s"${p.name}/${env.name}"),
            Json.obj("reason" -> reason.asJson),
            Some(p.id)
          ).as(Right(()))
      }
    )

  private def destroy(env: Env): IO[Unit] =
    podman.removePod(EnvNames.pod(env.id)) *> podman.removeVolume(EnvNames.pgVolume(env.id)) *>
      podman.volumes(EnvNames.distVolumePrefix(env.id)).flatMap(_.traverse_(podman.removeVolume)) *>
      IO.whenA(buckets.configured)(buckets.delete(EnvNames.bucket(env.id))) *>
      IO.blocking(Archive.removeTree(envsDir.resolve(env.id.toString))) *> projects.deleteEnv(env.id)

  /**
   * 環境の DB に読み取り専用で SQL を流す（CSV. 行数の上限つき）.
   * psql には -c で 1 つの文字列として渡す（標準入力で渡すと `\!` ・`\c` などの psql のコマンドが効き、コンテナの中のシェルや
   * ほかのロールに抜けられるため. -c の文字列は、先頭が `\` でなければそのまま DB に送られる）.
   * 読み取り専用のロール（pg_read_all_data だけ）で、読み取り専用のトランザクション・10 秒・同時接続 3 の上限付き（ロールの既定値でも掛ける）.
   */
  def sql(env: Env, query: String, maxRows: Int): Res[SqlResultDto] =
    if query.trim.isEmpty || query.length > 10000 then fail(ErrorCode.EnvSqlInvalid)
    else if query.trim.startsWith("\\") then fail(ErrorCode.EnvSqlInvalid, "psql のコマンド（\\ で始まるもの）は使えません。SQL だけを書いてください")
    else if !env.spec.exists(_.preview.postgres) then fail(ErrorCode.EnvSqlUnavailable)
    else
      podman.isRunning(EnvNames.pg(env.id)).flatMap {
        case false => fail(ErrorCode.EnvSqlUnavailable)
        case true =>
          podman.exec(
            EnvNames.pg(env.id),
            List("psql", "-X", "-q", "--csv", "-U", EnvNames.PgReadOnly, "-d", EnvNames.PgUser, "-c", query),
            env = Map("PGOPTIONS" -> "-c default_transaction_read_only=on -c statement_timeout=10000"),
            maxBytes = 1 << 20,
            timeout = 20.seconds
          ).map { r =>
            if r.code != 0 then Left(AppError(ErrorCode.EnvSqlFailed, Some(r.out.take(1000).trim)))
            else {
              val lines = r.out.linesIterator.take(maxRows + 2).toList
              val rows = (lines.size - 1).max(0)
              Right(SqlResultDto(
                lines.take(maxRows + 1).mkString("\n"),
                rows.min(maxRows),
                rows > maxRows || r.truncated
              ))
            }
          }
      }

  // ---------------------------------------------------------------- 後始末

  /** 起動したとき: 途中で止まった配布を失敗にする. */
  def recoverInterrupted: IO[Int] = projects.failInterrupted("sweka が止まったため、配布が途中で終わりました。配布し直してください")

  /** IDLE_DAYS 日、配布も入口の利用も無い環境を消す. */
  def purgeIdle: IO[Int] =
    IO.realTimeInstant.flatMap(now => projects.idleEnvs(cfg.idleDays, now)).flatMap(_.traverse { e =>
      projects.findById(e.projectId).flatMap(_.traverse_(p =>
        deleteAs(p, e, None, "system", s"${cfg.idleDays} 日使われなかった")
      ))
    }.map(_.size))

  /**
   * DB に無い pod・ボリューム・展開したファイル・バケットを消す（sweka が落ちた跡の片付け）.
   * startup なら、受け取りの途中で落ちた配布物も消す（動いている間は、受け取り中のものがあるので消さない）.
   */
  def removeOrphans(startup: Boolean): IO[Int] =
    for {
      // 先に今あるものを数えてから DB を読む（読んだあとに作られた環境の pod などを、残骸と見誤らないように）
      pods <- podman.pods(EnvNames.Prefix)
      vols <- podman.volumes(EnvNames.Prefix)
      dirs <- IO.blocking {
        if Files.isDirectory(envsDir) then {
          val s = Files.list(envsDir)
          try s.toArray.toList.map(_.asInstanceOf[Path])
          finally s.close()
        } else Nil
      }
      bs <- if buckets.configured then buckets.list(EnvNames.BucketPrefix) else IO.pure(Nil)
      ids <- projects.envs(None).map(_.map(_.id).toSet)
      orphanPods = pods.filter(n => EnvNames.idOf(n).forall(i => !ids(i)))
      orphanVols = vols.filter(n => EnvNames.idOf(n).forall(i => !ids(i)))
      orphanDirs = dirs.filter(d => uuidOpt(d.getFileName.toString).forall(i => !ids(i)))
      orphanBuckets = bs.filter(n => EnvNames.idOfBucket(n).exists(i => !ids(i)))
      _ <- orphanPods.traverse_(podman.removePod)
      _ <- orphanVols.traverse_(podman.removeVolume)
      _ <- orphanDirs.traverse_(d => IO.blocking(Archive.removeTree(d)))
      _ <- orphanBuckets.traverse_(buckets.delete)
      // 受け取りの途中で落ちた配布物
      _ <- IO.whenA(startup)(IO.blocking(Archive.removeTree(uploadsDir)))
      n = orphanPods.size + orphanVols.size + orphanDirs.size + orphanBuckets.size
      _ <- IO.whenA(n > 0)(Log.println(
        s"[sweka] 残っていたものを片付けました: pod ${orphanPods.size}・ボリューム ${orphanVols.size}・展開したファイル ${orphanDirs.size}・バケット ${orphanBuckets.size}"
      ))
    } yield n
}

object EnvService {

  /** アプリのコンテナで動かすコマンド（main なら java で、command ならそのまま. どちらもシェルを通さない）. */
  def command(spec: DeploySpec): List[String] =
    if spec.jvm then
      List("java", "-XX:MaxRAMPercentage=60", "--sun-misc-unsafe-memory-access=allow", "-cp", "/app/lib/*", spec.main)
    else spec.command
}
