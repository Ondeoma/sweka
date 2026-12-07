package sweka.api

import cats.effect.*
import cats.syntax.all.*
import fs2.Stream
import io.circe.Json
import io.circe.syntax.*
import sbirds.observe.Log
import sbirds.shared.AppError
import sweka.core.*
import sweka.db.*
import sweka.shared.*

import Res.fail

import java.io.InputStream
import java.nio.file.{Files, Path}
import java.util.UUID

/**
 * リリース: 配置先へ置く配布物（tar.gz）を共用の S3 の専用のバケット（RELEASE_BUCKET）に置き、記録する.
 * プレビュー環境の今の版（受け取ったままの tar.gz）から作るか、API に直接 PUT して作る（CI の main 用）.
 * どちらも、プレビューと同じ決まりで展開して確かめ（リンク・外を指すパスを断る・deploy.yml・lib/）、SHA-256 を記録する.
 */
final class ReleaseService(deploys: DeployStore,
                           envs: EnvService,
                           activity: ActivityStore,
                           buckets: Buckets,
                           cfg: ReleaseConfig,
                           workDir: Path) {

  private val tmpDir = workDir.resolve("releases")

  /** S3 の中の置き場所. */
  def key(r: Release): String = key(r.projectId, r.id)

  private def key(projectId: UUID, id: UUID): String = s"$projectId/$id.tar.gz"

  def dto(p: Project, r: Release): ReleaseDto = ReleaseDto(
    r.id,
    p.name,
    r.number,
    r.sha,
    r.ref,
    r.sha256,
    r.size,
    r.spec.fold("")(_.launch),
    r.sourceEnv,
    r.note,
    r.createdLabel,
    r.createdAt,
    r.purgedAt.isDefined
  )

  def list(p: Project, limit: Int): IO[List[ReleaseDto]] = deploys.releases(p.id, limit).map(_.map(dto(p, _)))

  def get(p: Project, number: Int): Res[Release] =
    deploys.release(p.id, number).map(_.toRight(AppError(ErrorCode.ReleaseNotFound)))

  /** 配布物（tar.gz）を受け取ってリリースにする. 同じ中身のリリースがあれば、それを返す（created は false）. */
  def upload(p: Project,
             c: Caller,
             body: Stream[IO, Byte],
             sha: Option[String],
             ref: Option[String],
             note: Option[String])
    : Res[(ReleaseDto, Boolean)] =
    if !buckets.configured then fail(ErrorCode.ReleaseStorageMissing)
    else
      temp("upload-", ".tar.gz").use(f =>
        body.through(fs2.io.file.Files[IO].writeAll(fs2.io.file.Path.fromNioPath(f))).compile.drain *>
          store(p, c, f, sha, ref, None, note)
      )

  /** プレビュー環境の今の版（準備ができた版の配布物）をリリースにする（「この版を昇格」）. */
  def fromEnv(p: Project, c: Caller, env: Env, note: Option[String]): Res[(ReleaseDto, Boolean)] =
    if !buckets.configured then fail(ErrorCode.ReleaseStorageMissing)
    else if env.status != EnvStatus.Ready then fail(ErrorCode.ReleaseEnvNotReady)
    else
      envs.archiveOf(env).filter(Files.isRegularFile(_)) match {
        case None => fail(ErrorCode.ReleaseSourceMissing)
        case Some(a) =>
          // 環境の入れ替え・削除で消えないよう、写してから確かめる
          temp("env-", ".tar.gz").use(f =>
            IO.blocking(Files.copy(a, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING)) *>
              store(p, c, f, env.sha, env.ref, Some(env.name), note)
          )
      }

  private def temp(prefix: String, suffix: String): Resource[IO, Path] =
    Resource.make(IO.blocking {
      Files.createDirectories(tmpDir)
      Files.createTempFile(tmpDir, prefix, suffix)
    })(f => IO.blocking(Files.deleteIfExists(f)).void)

  private def tempDir: Resource[IO, Path] =
    Resource.make(IO.blocking {
      Files.createDirectories(tmpDir)
      Files.createTempDirectory(tmpDir, "check-")
    })(d => IO.blocking(Archive.removeTree(d)))

  /** 展開して確かめ、S3 に置いて記録する. */
  private def store(p: Project,
                    c: Caller,
                    file: Path,
                    sha: Option[String],
                    ref: Option[String],
                    sourceEnv: Option[String],
                    note: Option[String]): Res[(ReleaseDto, Boolean)] =
    tempDir.use(dir =>
      IO.blocking(Archive.extract(file, dir, Archive.Limits.forDist(cfg.maxBytes)).flatMap(_ => Archive.readSpec(dir)))
    ).flatMap {
      case Left(m) => fail(ErrorCode.ReleaseInvalid, m)
      case Right(spec) =>
        for {
          digest <- IO.blocking(Archive.sha256(file))
          size <- IO.blocking(Files.size(file))
          same <- deploys.releaseBySha256(p.id, digest)
          r <- same match {
            case Some(r) => IO.pure(Right((dto(p, r), false)))
            case None =>
              val id = UUID.randomUUID()
              buckets.putObject(cfg.bucket, key(p.id, id), file) *>
                deploys.createRelease(
                  id,
                  p.id,
                  sha.map(_.take(64)),
                  ref.map(_.take(200)),
                  digest,
                  size,
                  spec,
                  sourceEnv,
                  note.map(_.trim).filter(_.nonEmpty).map(_.take(500)),
                  c.userId,
                  c.label,
                  c.via
                ).flatTap(r =>
                  activity.audit(
                    c.userId,
                    c.via,
                    "release.create",
                    Some(s"${p.name}/r${r.number}"),
                    Json.obj("sha" -> r.sha.asJson, "sha256" -> digest.asJson, "env" -> sourceEnv.asJson),
                    Some(p.id)
                  )
                ).map(r => Right((dto(p, r), true)))
          }
        } yield r
    }

  /** 配布物の中身（agent の取り出し用. 片付け済みなら None）. */
  def open(r: Release): Resource[IO, Option[InputStream]] =
    if r.purgedAt.isDefined then Resource.pure(None) else buckets.getObject(cfg.bucket, key(r))

  /** 古いリリースの配布物を片付ける（記録は残す）. 片付けた数を返す. */
  def purge: IO[Int] =
    if !buckets.configured then IO.pure(0)
    else
      deploys.purgeCandidates(cfg.keep).flatMap(_.traverse { r =>
        (buckets.deleteObjects(cfg.bucket, key(r)) *> IO.realTimeInstant.flatMap(deploys.markPurged(r.id, _))).as(1)
          .handleErrorWith(e => Log.report(ErrorCode.ReleaseStoreFailed, s"${r.id}: ${e.getMessage}").as(0))
      }.map(_.sum))

  /** プロジェクトを消したとき、そのリリースの配布物を消す. */
  def removeProject(projectId: UUID): IO[Unit] =
    IO.whenA(buckets.configured)(buckets.deleteObjects(cfg.bucket, s"$projectId/"))
}
