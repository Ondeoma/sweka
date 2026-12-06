package sweka.api

import cats.effect.*

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * pod に置くコンテナ. envFile は環境変数のファイル（値をコマンドラインに出さない）. mounts は -v の値.
 * memoryMb はメモリの上限. extra は podman run に足す引数（--cap-drop など）.
 */
final case class ContainerSpec(name: String,
                               pod: String,
                               image: String,
                               command: List[String] = Nil,
                               envFile: Option[Path] = None,
                               mounts: List[String] = Nil,
                               memoryMb: Option[Int] = None,
                               extra: List[String] = Nil)

/** コマンドの結果. truncated は出力を maxBytes で切ったか. */
final case class ExecResult(code: Int, out: String, truncated: Boolean)

/** podman の操作が失敗した（message にはコマンドの引数と出力の末尾. 環境変数の値は入れない）. */
final class PodmanError(message: String) extends RuntimeException(message)

/** podman の操作（テストでは偽物に差し替える）. 消す操作は、無くてもエラーにしない. */
trait Podman {
  def podExists(pod: String): IO[Boolean]

  /** pod を作り、pod の podPort を addr:hostPort に出す（addr は既定 127.0.0.1. PODMAN_ADDR）. */
  def createPod(pod: String, addr: String, hostPort: Int, podPort: Int): IO[Unit]
  def removePod(pod: String): IO[Unit]
  def run(c: ContainerSpec): IO[Unit]
  def removeContainer(name: String): IO[Unit]
  def isRunning(name: String): IO[Boolean]

  /** コンテナの中でコマンドを動かす. env はそのコマンドだけの環境変数（秘密でない値だけ）. */
  def exec(name: String,
           cmd: List[String],
           env: Map[String, String] = Map.empty,
           stdin: Option[String] = None,
           maxBytes: Int = 1 << 20,
           timeout: FiniteDuration = 30.seconds): IO[ExecResult]

  /** コンテナのログの末尾（無ければ空）. */
  def logs(name: String, lines: Int): IO[String]
  def removeVolume(name: String): IO[Unit]

  /** ボリュームを作り、tar.gz の中身を入れる（ほかの機械の podman に配布物を渡す）. */
  def importVolume(name: String, archive: Path): IO[Unit]

  /** 名前が prefix で始まる pod・ボリューム. */
  def pods(prefix: String): IO[List[String]]
  def volumes(prefix: String): IO[List[String]]
}

/** podman の CLI で操作する. command は PODMAN（例: `podman`・`podman --connection other`）を空白で区切ったもの. */
final class PodmanCli(command: List[String]) extends Podman {

  /** sweka が作ったものに付ける印. */
  private val Label = List("--label", "sweka=1")

  def podExists(pod: String): IO[Boolean] = proc(List("pod", "exists", pod)).map(_.code == 0)

  def createPod(pod: String, addr: String, hostPort: Int, podPort: Int): IO[Unit] =
    check(List("pod", "create", "--name", pod, "-p", s"$addr:$hostPort:$podPort") ++ Label).void

  def removePod(pod: String): IO[Unit] = check(List("pod", "rm", "-f", "--ignore", "-t", "5", pod)).void

  def run(c: ContainerSpec): IO[Unit] = check(
    // ログはファイルに出す（rootless の既定の journald では podman logs で読めないことがある）
    List("run", "-d", "--pod", c.pod, "--name", c.name, "--log-driver", "k8s-file") ++ Label ++
      c.memoryMb.toList.flatMap(m => List("--memory", s"${m}m")) ++
      c.envFile.toList.flatMap(f => List("--env-file", f.toString)) ++
      c.mounts.flatMap(m => List("-v", m)) ++ c.extra ++ (c.image :: c.command)
  ).void

  def removeContainer(name: String): IO[Unit] = check(List("rm", "-f", "--ignore", "-t", "5", name)).void

  def isRunning(name: String): IO[Boolean] =
    proc(List("container", "inspect", "--format", "{{.State.Running}}", name)).map(r =>
      r.code == 0 && r.out.trim == "true"
    )

  def exec(name: String,
           cmd: List[String],
           env: Map[String, String],
           stdin: Option[String],
           maxBytes: Int,
           timeout: FiniteDuration): IO[ExecResult] =
    proc(
      List("exec") ++ (if stdin.isDefined then List("-i") else Nil) ++
        env.toList.flatMap((k, v) => List("-e", s"$k=$v")) ++ (name :: cmd),
      stdin,
      maxBytes,
      timeout
    )

  def logs(name: String, lines: Int): IO[String] =
    proc(List("logs", "--tail", lines.toString, name), maxBytes = 4 << 20).map(r => if r.code == 0 then r.out else "")

  def removeVolume(name: String): IO[Unit] =
    // volume rm には --ignore が無いので、あるときだけ消す
    proc(List("volume", "exists", name)).flatMap(r =>
      IO.whenA(r.code == 0)(check(List("volume", "rm", "-f", name)).void)
    )

  def importVolume(name: String, archive: Path): IO[Unit] =
    check(List("volume", "create") ++ Label ++ List(name)) *>
      check(List("volume", "import", name, archive.toString)).void

  def pods(prefix: String): IO[List[String]] =
    check(List("pod", "ps", "--filter", "label=sweka=1", "--format", "{{.Name}}")).map(names(prefix))

  def volumes(prefix: String): IO[List[String]] =
    check(List("volume", "ls", "--format", "{{.Name}}")).map(names(prefix))

  private def names(prefix: String)(out: String): List[String] =
    out.linesIterator.map(_.trim).filter(_.startsWith(prefix)).toList

  /** 失敗（0 以外で終わった）なら PodmanError. 出力を返す. */
  private def check(args: List[String]): IO[String] =
    proc(args, timeout = 2.minutes).flatMap { r =>
      if r.code == 0 then IO.pure(r.out)
      else
        IO.raiseError(new PodmanError(
          s"podman ${args.mkString(" ")} が失敗しました（終了コード ${r.code}）: ${r.out.takeRight(600).trim}"
        ))
    }

  /** コマンドを動かし、標準出力と標準エラーをまとめて読む（maxBytes まで. 時間を過ぎたら止める）. */
  private def proc(args: List[String],
                   stdin: Option[String] = None,
                   maxBytes: Int = 1 << 20,
                   timeout: FiniteDuration = 30.seconds): IO[ExecResult] =
    IO.interruptible {
      val p = new ProcessBuilder((command ++ args).asJava).redirectErrorStream(true).start()
      val out = p.getOutputStream
      try stdin.foreach(s => out.write(s.getBytes(UTF_8)))
      finally out.close()
      val buf = new ByteArrayOutputStream()
      @volatile var truncated = false
      val reader = Thread.ofVirtual().start { () =>
        val in = p.getInputStream
        val b = new Array[Byte](8192)
        var n = in.read(b)
        while (n >= 0) {
          val room = maxBytes - buf.size
          if room > 0 then buf.write(b, 0, math.min(n, room))
          if n > room then truncated = true
          n = in.read(b)
        }
      }
      val done =
        try p.waitFor(timeout.toMillis, TimeUnit.MILLISECONDS)
        finally if p.isAlive then p.destroyForcibly()
      reader.join(2000)
      ExecResult(if done then p.exitValue else -1, buf.toString(UTF_8), truncated)
    }
}
