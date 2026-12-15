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
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/** 配布の指定（?sha=&ref=&reset=&wait=）. */
final case class DeployOpts(sha: Option[String], ref: Option[String], reset: Boolean, await: Boolean)

/** 配布の結果. accepted は wait=false で受け付けだけしたとき. */
final case class DeployOutcome(result: DeployResultDto, accepted: Boolean)

/**
 * 環境の操作: 配布物を受け取って展開し、pod を作る・入れ替える（組み立ては EnvRuntime）. 参照・削除.
 * probe は <PODMAN_ADDR>:<ポート><パス> に GET して HTTP の状態を返す（つながらなければ None. 3 つ目は中継の乱数）.
 */
final class EnvService(projects: ProjectStore,
                       activity: ActivityStore,
                       podman: Podman,
                       buckets: Buckets,
                       cfg: PreviewConfig,
                       locks: EnvLocks,
                       probe: (Int, String, String) => IO[Option[Int]]) {

  val runtime = new EnvRuntime(podman, buckets, cfg, probe)
  private val sqlRunner = new EnvSql(podman)
  private val egress = EgressGuard(podman, cfg)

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

  /** 配布物を受け取り、環境を作る・入れ替える. body は tar.gz. 環境から内部のアドレスへ届く状態なら断る（EgressGuard）. */
  def deploy(p: Project, c: Caller, name: String, body: Stream[IO, Byte], opts: DeployOpts): Res[DeployOutcome] =
    if !Rules.envName(name) then fail(ErrorCode.EnvNameInvalid)
    else
      egress.check.flatMap {
        case Left(m) => fail(ErrorCode.PreviewEgressOpen, m)
        case Right(_) => receive(p, c, name, body, opts)
      }

  private def receive(p: Project, c: Caller, name: String, body: Stream[IO, Byte], opts: DeployOpts)
    : Res[DeployOutcome] =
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
    IO.blocking(Archive.tempFile(runtime.uploadsDir, "dist-", ".tar.gz")).flatMap(f =>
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
        create(p, name, c, retries = 3).flatMap {
          case Left(EnvLimitHit.Total) =>
            fail(ErrorCode.EnvLimit, s"同時に置ける環境は ${cfg.maxEnvs} 個までです。使っていない環境を消してください")
          case Left(EnvLimitHit.Project) =>
            fail(ErrorCode.EnvProjectLimit, s"このプロジェクトで同時に置ける環境は ${cfg.maxEnvsPerProject} 個までです。使っていない環境を消してください")
          case Right(id) =>
            for {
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

  /** 環境の行を作る（ポートがほかの要求と重なったら、選び直す）. */
  private def create(p: Project, name: String, c: Caller, retries: Int): IO[Either[EnvLimitHit, Option[UUID]]] =
    freePort.flatMap(port =>
      projects.createEnv(p.id, name, port, Crypto.randomToken(24), c.label, cfg.maxEnvs, cfg.maxEnvsPerProject)
    ).recoverWith {
      case e: java.sql.SQLException if e.getSQLState == "23505" && retries > 0 => create(p, name, c, retries - 1)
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
    env.version.map(v => runtime.envsDir.resolve(env.id.toString).resolve(s"$v.tar.gz"))

  /**
   * 展開して pod を作り、health を待つ. 失敗は環境を failed にして結果に入れる（例外にしない）.
   * 失敗した版の展開先は、その場で消す（失敗する配布を繰り返して、ディスクを埋めさせない）.
   */
  private def install(p: Project, env: Env, upload: Path, opts: DeployOpts, c: Caller): IO[DeployResultDto] =
    IO.realTimeInstant.flatMap { now =>
      val version = versionFormat.format(now) + opts.sha.fold("")(s => "-" + s.filter(_.isLetterOrDigit).take(12))
      val dir = runtime.versionDir(env.id, version)
      def failed(msg: String, spec: Option[DeploySpec]): IO[DeployResultDto] =
        for {
          logs <- podman.logs(EnvNames.app(env.id), 100).handleError(_ => "")
          _ <- runtime.removeVersions(env.id, keep = None, only = Some(version)).handleErrorWith(e =>
            Log.report(ErrorCode.CleanupFailed, s"${p.name}/${env.name}: ${e.getMessage}")
          )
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
              case Right(spec) =>
                // 中継の乱数（古い版で作った環境なら、ここで作る. 中継はこの配布で作り直すので、次からは確かめる）
                projects.ensureRelaySecret(env.id).flatMap(relay =>
                  runtime.start(p, env.copy(relaySecret = Some(relay)), spec, dir, version, opts.reset)
                ).flatMap {
                  case Left(m) => failed(m, Some(spec))
                  case Right(_) => ready(p, env, upload, opts, c, version, spec)
                }
            }
        }
      steps.handleErrorWith { e =>
        // podman の引数・出力（ホストのパスを含む）はログにだけ出し、環境の失敗の理由には出さない
        val code = e match {
          case _: PodmanError => ErrorCode.PodmanFailed
          case _: PreviewTrustError => ErrorCode.PreviewTrustFailed
          case _ => ErrorCode.DeployFailed
        }
        Log.report(code, s"${p.name}/${env.name}: ${e.getMessage}") *>
          failed(s"${ErrorCode.DeployFailed.message}（${code.code}）。sweka の管理者がログで理由を確かめられます", None)
      }
    }

  /** 準備ができた: 受け取った配布物を版の配布物として残し、ほかの版を消す. */
  private def ready(p: Project,
                    env: Env,
                    upload: Path,
                    opts: DeployOpts,
                    c: Caller,
                    version: String,
                    spec: DeploySpec): IO[DeployResultDto] =
    for {
      t <- IO.realTimeInstant
      // 「この版をリリースにする」で、確かめたものと同じものを使う
      _ <- IO.blocking(Files.move(
        upload,
        runtime.versionDir(env.id, version).resolveSibling(s"$version.tar.gz"),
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
      _ <- runtime.removeVersions(env.id, keep = Some(version))
      logs <- podman.logs(EnvNames.app(env.id), 30).handleError(_ => "")
      e <- projects.envById(env.id)
    } yield DeployResultDto(dto(e.getOrElse(env)), logs)

  // ---------------------------------------------------------------- 参照・削除

  def logs(env: Env, lines: Int): IO[String] = podman.logs(EnvNames.app(env.id), lines)

  /** 環境の DB に読み取り専用で SQL を流す（EnvSql）. */
  def sql(env: Env, query: String, maxRows: Int): Res[SqlResultDto] = sqlRunner.run(env, query, maxRows)

  /** 環境を消す（pod・ボリューム・バケット・展開したファイル・DB の行）. */
  def delete(p: Project, env: Env, c: Caller, reason: String): Res[Unit] =
    deleteAs(p, env, c.userId, c.via, reason)

  /** 消す（actor・via は監査ログに残す操作した人と経路. 後始末は None・system）. */
  def deleteAs(p: Project, env: Env, actor: Option[UUID], via: String, reason: String): Res[Unit] =
    locks.run((p.id, env.name))(fail[Unit](ErrorCode.DeploySuperseded))(
      (runtime.destroy(env.id) *> projects.deleteEnv(env.id)).attempt.flatMap {
        case Left(e) =>
          Log.report(ErrorCode.CleanupFailed, s"${p.name}/${env.name}: ${e.getMessage}") *>
            fail[Unit](ErrorCode.CleanupFailed, s"${p.name}/${env.name} を消せませんでした。sweka の管理者がログで理由を確かめられます")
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
}
