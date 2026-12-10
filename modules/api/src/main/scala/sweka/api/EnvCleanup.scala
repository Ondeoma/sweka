package sweka.api

import cats.effect.*
import cats.syntax.all.*
import sbirds.observe.Log
import sweka.core.*
import sweka.db.*

/** 環境の後始末: 途中で止まった配布・使われない環境・DB に無い pod などの残骸・使っていないイメージ. */
final class EnvCleanup(projects: ProjectStore,
                       podman: Podman,
                       buckets: Buckets,
                       cfg: PreviewConfig,
                       envs: EnvService,
                       runtime: EnvRuntime) {

  /** 起動したとき: 途中で止まった配布を失敗にする. */
  def recoverInterrupted: IO[Int] = projects.failInterrupted("sweka が止まったため、配布が途中で終わりました。配布し直してください")

  /** IDLE_DAYS 日、配布も入口の利用も無い環境を消す. */
  def purgeIdle: IO[Int] =
    IO.realTimeInstant.flatMap(now => projects.idleEnvs(cfg.idleDays, now)).flatMap(_.traverse { e =>
      projects.findById(e.projectId).flatMap(_.traverse_(p =>
        envs.deleteAs(p, e, None, "system", s"${cfg.idleDays} 日使われなかった")
      ))
    }.map(_.size))

  /**
   * DB に無い pod・ボリューム・展開したファイル・バケットを消す（sweka が落ちた跡の片付け）.
   * 消すのは sweka の名前の決まり（環境の ID）に合い、DB に無いものだけ（pod・ボリュームは sweka の印の付いたものだけを数える）.
   * startup なら、受け取りの途中で落ちた配布物も消す（動いている間は、受け取り中のものがあるので消さない）.
   */
  def removeOrphans(startup: Boolean): IO[Int] =
    for {
      // 先に今あるものを数えてから DB を読む（読んだあとに作られた環境の pod などを、残骸と見誤らないように）
      pods <- podman.pods(EnvNames.Prefix)
      vols <- podman.volumes(EnvNames.Prefix)
      dirs <- IO.blocking(Archive.children(runtime.envsDir))
      bs <- if buckets.configured then buckets.list(EnvNames.BucketPrefix) else IO.pure(Nil)
      ids <- projects.envs(None).map(_.map(_.id).toSet)
      orphan = (id: Option[java.util.UUID]) => id.exists(i => !ids(i))
      orphanPods = pods.filter(n => orphan(EnvNames.idOf(n)))
      orphanVols = vols.filter(n => orphan(EnvNames.idOf(n)))
      orphanDirs = dirs.filter(d => orphan(uuidOpt(d.getFileName.toString)))
      orphanBuckets = bs.filter(n => orphan(EnvNames.idOfBucket(n)))
      _ <- orphanPods.traverse_(podman.removePod)
      _ <- orphanVols.traverse_(podman.removeVolume)
      _ <- orphanDirs.traverse_(d => IO.blocking(Archive.removeTree(d)))
      _ <- orphanBuckets.traverse_(buckets.delete)
      // 受け取りの途中で落ちた配布物
      _ <- IO.whenA(startup)(IO.blocking(Archive.removeTree(runtime.uploadsDir)))
      n = orphanPods.size + orphanVols.size + orphanDirs.size + orphanBuckets.size
      _ <- IO.whenA(n > 0)(Log.println(
        s"[sweka] 残っていたものを片付けました: pod ${orphanPods.size}・ボリューム ${orphanVols.size}・展開したファイル ${orphanDirs.size}・バケット ${orphanBuckets.size}"
      ))
    } yield n

  /** どのコンテナも使っていないイメージを消す（deploy.yml の image で引いたものを溜めない）. */
  def pruneImages: IO[Unit] = podman.pruneImages
}
