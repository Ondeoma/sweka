package sweka.core

import org.apache.commons.compress.archivers.tar.{TarArchiveEntry, TarArchiveInputStream, TarArchiveOutputStream}
import org.apache.commons.compress.compressors.gzip.{GzipCompressorInputStream, GzipCompressorOutputStream}

import java.io.{BufferedInputStream, BufferedOutputStream}
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.MessageDigest
import java.util.Comparator

/**
 * 配布物（tar.gz. dist/ の中身と .sbirds/deploy.yml）の展開・固め直し・SHA-256.
 * sweka 本体（プレビュー・リリース）と agent（配置先）で同じものを使う. どれもブロックする（呼び出し側で IO.blocking などに包む）.
 */
object Archive {

  /** 展開した中身の上限（大きすぎる・数の多すぎる中身で、ディスクを使い切らせない）. maxFiles はディレクトリも含めた項目の数. */
  final case class Limits(maxBytes: Long, maxFiles: Int = 50000)

  object Limits {

    /** 配布物（tar.gz）の上限から: 展開した中身は、その 4 倍まで（圧縮の効く jar・静的ファイルの分を見込む）. */
    def forDist(maxDistBytes: Long): Limits = Limits(maxDistBytes * 4)
  }

  /** 配布物の決まりの場所. */
  val SpecPath = ".sbirds/deploy.yml"

  /**
   * dest に展開する. 通常のファイルとディレクトリだけを受け付け、絶対パス・.. ・リンクは断る（展開先の外に書かせない）.
   * Left は利用者に見せる理由.
   */
  def extract(archive: Path, dest: Path, limits: Limits): Either[String, Unit] = {
    Files.createDirectories(dest)
    val root = dest.toRealPath()
    val raw = new BufferedInputStream(Files.newInputStream(archive))
    try {
      // gzip の頭を読むのはここ（tar.gz でなければ、ここで IOException になる）
      val in = new TarArchiveInputStream(new GzipCompressorInputStream(raw))
      var total = 0L
      var entries = 0
      var result: Either[String, Unit] = Right(())
      var e = in.getNextEntry
      while (e != null && result.isRight) {
        val name = e.getName.stripPrefix("./")
        val parts = name.split('/').filter(_.nonEmpty)
        // ディレクトリ・無視する項目も数える（中身の無い項目を大量に並べて、ディスクの i ノードを使い切らせない）
        entries += 1
        if entries > limits.maxFiles then result = Left(s"ファイルが多すぎます（${limits.maxFiles} 件まで）")
        else if name.isEmpty || parts.isEmpty then () // 「./」そのもの
        else if name.startsWith("/") || parts.exists(p => p == ".." || p == ".") || name.contains('\u0000') then
          result = Left(s"展開先の外を指すパスがあります: ${name.take(100)}")
        else if e.isSymbolicLink || e.isLink then result = Left(s"リンクは受け付けません: ${name.take(100)}")
        else {
          val target = root.resolve(parts.mkString("/")).normalize()
          if !target.startsWith(root) then result = Left(s"展開先の外を指すパスがあります: ${name.take(100)}")
          else if e.isDirectory then Files.createDirectories(target)
          else if e.isFile then {
            total += e.getSize
            if total > limits.maxBytes then result = Left(s"展開した中身が大きすぎます（${limits.maxBytes / 1024 / 1024}MB まで）")
            else {
              Files.createDirectories(target.getParent)
              Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING)
            }
          }
          // そのほか（デバイス・FIFO など）は無視する
        }
        e = in.getNextEntry
      }
      result
    } catch {
      case x: java.io.IOException => Left(s"tar.gz として読めません（${x.getClass.getSimpleName}）")
    } finally raw.close()
  }

  /** dir の中身（通常のファイルとディレクトリだけ）を tar.gz に固める（展開して確かめた中身だけを渡すため）. */
  def pack(dir: Path, out: Path): Unit = {
    val root = dir.toRealPath()
    val tar =
      new TarArchiveOutputStream(new GzipCompressorOutputStream(new BufferedOutputStream(Files.newOutputStream(out))))
    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
    tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
    try {
      val s = Files.walk(root)
      try s.sorted().forEach { p =>
          if p != root && !Files.isSymbolicLink(p) && (Files.isDirectory(p) || Files.isRegularFile(p)) then {
            val name = root.relativize(p).toString.replace('\\', '/') + (if Files.isDirectory(p) then "/" else "")
            val entry = new TarArchiveEntry(p.toFile, name)
            tar.putArchiveEntry(entry)
            if Files.isRegularFile(p) then Files.copy(p, tar)
            tar.closeArchiveEntry()
          }
        }
      finally s.close()
    } finally tar.close()
  }

  /** ファイルの SHA-256（16 進の小文字）. */
  def sha256(file: Path): String = {
    val md = MessageDigest.getInstance("SHA-256")
    val in = Files.newInputStream(file)
    try {
      val buf = new Array[Byte](64 * 1024)
      var n = in.read(buf)
      while (n >= 0) { md.update(buf, 0, n); n = in.read(buf) }
    } finally in.close()
    md.digest().map(b => f"${b & 0xff}%02x").mkString
  }

  /** 展開した配布物の deploy.yml を読んで確かめる（main で起動するなら lib/ があることも）. Left は利用者に見せる理由. */
  def readSpec(dir: Path): Either[String, DeploySpec] = {
    val f = dir.resolve(SpecPath)
    if !Files.isRegularFile(f) then Left(ErrorCode.DeploySpecMissing.message)
    else if Files.size(f) > 64 * 1024 then Left(s"${ErrorCode.DeploySpecInvalid.message}: 64KiB までにしてください")
    else
      DeploySpec.parse(Files.readString(f)).left.map(m => s"${ErrorCode.DeploySpecInvalid.message}: $m").flatMap(s =>
        if !s.jvm || Files.isDirectory(dir.resolve("lib")) then Right(s)
        else Left("配布物に lib/ がありません（scripts/dist.sh の dist/ の中身を固めてください）")
      )
  }

  /** ディレクトリの直下にあるもの（ディレクトリが無ければ空）. */
  def children(dir: Path): List[Path] =
    if !Files.isDirectory(dir) then Nil
    else {
      val s = Files.list(dir)
      try s.toArray.toList.map(_.asInstanceOf[Path])
      finally s.close()
    }

  /** dir（無ければ作る）に一時ファイルを作る. */
  def tempFile(dir: Path, prefix: String, suffix: String): Path = {
    Files.createDirectories(dir)
    Files.createTempFile(dir, prefix, suffix)
  }

  /** ディレクトリを中身ごと消す（無ければ何もしない. リンクはたどらずにリンクだけを消す）. */
  def removeTree(dir: Path): Unit =
    if Files.isSymbolicLink(dir) then Files.deleteIfExists(dir)
    else if Files.exists(dir) then {
      val s = Files.walk(dir)
      try s.sorted(Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))
      finally s.close()
    }
}
