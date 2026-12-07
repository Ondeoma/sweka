package sweka.agent

import sweka.core.{Archive, DeploySpec}
import sweka.shared.*

import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.UUID
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** 入れ替えたあとに動かすコマンド（RESTART_CMD）. Left は失敗の理由. env はコマンドに渡す環境変数. */
trait Restarter {
  def restart(env: Map[String, String]): Either[String, Unit]
}

/** 準備ができたかを確かめる（2xx・3xx が返るまで待つ）. Left は理由. */
trait HealthCheck {
  def await(url: String, timeout: FiniteDuration): Either[String, Unit]
}

/**
 * 配置先のノードの実行役. 定期的に sweka に置くべき版を問い合わせ、このノードの番なら:
 *  1. 配布物を取り出して SHA-256 を確かめ、APP_DIR/releases/<リリースの ID> に展開する
 *  2. APP_DIR/current のリンクを原子的に差し替え、RESTART_CMD を動かし、HEALTH_URL が通るのを待つ
 *  3. 失敗したら前の版に戻して動かし直し、結果（成功・失敗・切り戻し）を報告する
 * 古い版は KEEP_RELEASES 個だけ残す（今の版と前の版はいつも残す）.
 */
final class Agent(cfg: AgentConfig, client: SwekaClient, restarter: Restarter, health: HealthCheck, version: String) {

  private val releasesDir = cfg.appDir.resolve("releases")
  private val currentLink = cfg.appDir.resolve("current")

  private def log(m: String): Unit = println(s"[sweka-agent] ${java.time.Instant.now()} $m")

  /** 今の版（current が指すリリースの ID）. */
  def current: Option[String] =
    if Files.isSymbolicLink(currentLink) then Option(Files.readSymbolicLink(currentLink).getFileName).map(_.toString)
    else None

  /** 1 回分: 問い合わせて、指示があれば置く（戻す）. 何かしたら true. */
  def tick(): Boolean = {
    val a = client.poll(AgentPollReq(current, Some(version)))
    (a.action, a.deployment, a.release) match {
      case (AgentAction.Deploy | AgentAction.Revert, Some(d), Some(r)) =>
        val revert = a.action == AgentAction.Revert
        log(s"${if revert then "前の版に戻します" else "置きます"}: r${r.number}（${r.id}）デプロイ $d")
        val result = place(r, revert)
        result match {
          case Right(_) => log(s"r${r.number} を置きました")
          case Left((m, back)) => log(s"失敗しました: $m${if back then "（前の版に戻しました）" else ""}")
        }
        client.report(AgentReportReq(
          d,
          ok = result.isRight,
          rolledBack = result.left.exists(_._2),
          message = result.left.toOption.map(_._1.take(1000)),
          current = current
        ))
        prune()
        true
      case _ => false
    }
  }

  /** 定期的に tick を繰り返す（止めるまで. 失敗はログに出して続ける）. */
  def loop(): Unit = {
    log(s"始めます: ${cfg.swekaUrl}・APP_DIR=${cfg.appDir}・今の版 ${current.getOrElse("なし")}")
    while (true) {
      val busy =
        try tick()
        catch {
          case NonFatal(e) =>
            log(s"問い合わせに失敗しました: ${e.getClass.getSimpleName} ${String.valueOf(e.getMessage).take(300)}"); false
        }
      if !busy then Thread.sleep(cfg.interval.toMillis)
    }
  }

  /**
   * r を置いて動かす. 失敗したら前の版（あれば）に戻して動かし直す.
   * Left は（理由, ノードが前の版に戻っているか）. 取り出し・展開で失敗したときは何も変えていないので、前の版があれば戻っている扱い.
   */
  def place(r: AgentReleaseDto, revert: Boolean): Either[(String, Boolean), Unit] = {
    val prev = current.filter(_ != r.id.toString)
    fetch(r) match {
      case Left(m) => Left((m, prev.isDefined))
      case Right(spec) =>
        switchTo(r.id.toString, spec) match {
          case Right(_) => Right(())
          case Left(m) =>
            prev match {
              case None => Left((m, false))
              case Some(p) =>
                log(s"前の版 $p に戻します")
                val back = readSpec(releasesDir.resolve(p)).flatMap(s => switchTo(p, s))
                back match {
                  case Right(_) => Left((m, !revert))
                  case Left(m2) => Left((s"$m。前の版にも戻せませんでした: $m2", false))
                }
            }
        }
    }
  }

  private def readSpec(dir: Path): Either[String, DeploySpec] =
    if Files.isDirectory(dir) then Archive.readSpec(dir) else Left(s"${dir.getFileName} がありません")

  /** 配布物を取り出して確かめ、releases/<ID> に展開する（展開済みならそのまま）. deploy.yml を返す. */
  def fetch(r: AgentReleaseDto): Either[String, DeploySpec] = {
    val dir = releasesDir.resolve(r.id.toString)
    if Files.isDirectory(dir) then readSpec(dir)
    else if r.size > cfg.maxBytes then Left(s"配布物が大きすぎます（${r.size / 1024 / 1024}MB. MAX_DIST_MB を見直してください）")
    else {
      Files.createDirectories(releasesDir)
      val tmp = releasesDir.resolve(s".dl-${r.id}.tar.gz")
      val work = releasesDir.resolve(s".tmp-${r.id}")
      try {
        Files.deleteIfExists(tmp)
        Archive.removeTree(work)
        client.download(r.id, tmp, cfg.maxBytes)
        val size = Files.size(tmp)
        val digest = Archive.sha256(tmp)
        if size != r.size then Left(s"配布物の大きさが違います（期待 ${r.size}・取り出し $size）")
        else if !digest.equalsIgnoreCase(r.sha256) then
          Left(s"配布物の SHA-256 が違います（期待 ${r.sha256.take(12)}…・取り出し ${digest.take(12)}…）")
        else
          Archive.extract(tmp, work, Archive.Limits.forDist(cfg.maxBytes)).flatMap(_ => readSpec(work)).map { spec =>
            Files.move(work, dir, StandardCopyOption.ATOMIC_MOVE)
            spec
          }
      } catch {
        case NonFatal(e) =>
          Left(s"配布物を取り出せませんでした: ${e.getClass.getSimpleName} ${String.valueOf(e.getMessage).take(300)}")
      } finally {
        Files.deleteIfExists(tmp)
        Archive.removeTree(work)
      }
    }
  }

  /**
   * current を id に差し替え、動かし直して、準備ができるのを待つ.
   * 例外（current が手で置いたディレクトリ・コマンドを起動できないなど）も Left にする（報告せずに止まって、デプロイが進まなくならないように）.
   */
  def switchTo(id: String, spec: DeploySpec): Either[String, Unit] =
    try restart(id, spec)
    catch {
      case NonFatal(e) => Left(s"入れ替えられませんでした: ${e.getClass.getSimpleName} ${String.valueOf(e.getMessage).take(300)}")
    }

  private def restart(id: String, spec: DeploySpec): Either[String, Unit] = {
    activate(id)
    val env = Map(
      "APP_DIR" -> cfg.appDir.toString,
      "SWEKA_RELEASE" -> id,
      "SWEKA_RELEASE_DIR" -> releasesDir.resolve(id).toString,
      "APP_MAIN" -> spec.main,
      "APP_PORT" -> spec.port.toString
    ) ++ Option.when(!spec.jvm)("APP_COMMAND" -> Agent.shellQuote(spec.command)) ++ spec.image.map("APP_IMAGE" -> _)
    val url = cfg.healthUrl.getOrElse(s"http://127.0.0.1:${spec.port}${spec.health}")
    restarter.restart(env).flatMap(_ => health.await(url, cfg.healthTimeout))
  }

  /** current のリンクを原子的に差し替える（新しいリンクを作ってから rename で置き換える）. */
  def activate(id: String): Unit = {
    if Files.exists(currentLink, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(currentLink) then
      throw new IllegalStateException(s"$currentLink がリンクではありません（手で置いたものを消してください）")
    val tmp = cfg.appDir.resolve(s".current-${UUID.randomUUID()}")
    Files.createSymbolicLink(tmp, Path.of("releases", id))
    Files.move(tmp, currentLink, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
  }

  /** 古い版を消す（新しい順に KEEP_RELEASES 個と、今の版を残す）. 取り出しの途中で残ったものも消す. */
  def prune(): Unit =
    if Files.isDirectory(releasesDir) then {
      val s = Files.list(releasesDir)
      val all =
        try s.iterator().asScala.toList
        finally s.close()
      val (partial, dirs) = all.partition(_.getFileName.toString.startsWith("."))
      partial.foreach(Archive.removeTree)
      val cur = current
      dirs.filter(Files.isDirectory(_)).sortBy(p => -Files.getLastModifiedTime(p).toMillis).drop(cfg.keep)
        .filterNot(p => cur.contains(p.getFileName.toString)).foreach { p =>
          log(s"古い版を消します: ${p.getFileName}")
          Archive.removeTree(p)
        }
    }
}

object Agent {

  /** コマンドの引数の並びを、sh で読める 1 行にする（RESTART_CMD で eval "$APP_COMMAND" のように使う）. */
  def shellQuote(args: List[String]): String = args.map(a => "'" + a.replace("'", "'\\''") + "'").mkString(" ")
}

/** sh -c で RESTART_CMD を動かす（時間を過ぎたら止める. 出力の末尾を理由に入れる）. */
final class ShellRestarter(cmd: String, timeout: FiniteDuration, dir: Path) extends Restarter {
  def restart(env: Map[String, String]): Either[String, Unit] = {
    val pb = new ProcessBuilder("sh", "-c", cmd).directory(dir.toFile).redirectErrorStream(true)
    env.foreach((k, v) => pb.environment().put(k, v))
    // agent のトークンは、動かすコマンド（とそこから起動するアプリ）に渡さない
    pb.environment().remove("SWEKA_AGENT_TOKEN")
    val out = Files.createTempFile("sweka-agent-", ".log")
    try {
      val p = pb.redirectOutput(out.toFile).start()
      p.getOutputStream.close()
      if !p.waitFor(timeout.toSeconds, TimeUnit.SECONDS) then {
        p.destroyForcibly()
        Left(s"RESTART_CMD が ${timeout.toSeconds} 秒で終わりませんでした")
      } else if p.exitValue != 0 then
        Left(s"RESTART_CMD が失敗しました（終了コード ${p.exitValue}）: ${Files.readString(out).takeRight(500).trim}")
      else Right(())
    } finally Files.deleteIfExists(out)
  }
}

/** HTTP の GET が 2xx・3xx を返すまで 1 秒ごとに確かめる. */
object HttpHealthCheck extends HealthCheck {
  private val http = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3))
    .followRedirects(java.net.http.HttpClient.Redirect.NEVER).build()

  def await(url: String, timeout: FiniteDuration): Either[String, Unit] = {
    val deadline = System.nanoTime() + timeout.toNanos
    var last = "つながりません"
    while (System.nanoTime() < deadline) {
      try {
        val r = http.send(
          java.net.http.HttpRequest.newBuilder(
            java.net.URI.create(url)
          ).timeout(java.time.Duration.ofSeconds(5)).GET().build(),
          java.net.http.HttpResponse.BodyHandlers.discarding()
        )
        if r.statusCode >= 200 && r.statusCode < 400 then return Right(())
        last = s"HTTP ${r.statusCode}"
      } catch { case NonFatal(e) => last = e.getClass.getSimpleName }
      Thread.sleep(1000)
    }
    Left(s"${timeout.toSeconds} 秒待っても $url が通りませんでした（$last）")
  }
}
