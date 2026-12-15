package sweka.api

import cats.effect.*
import cats.syntax.all.*

import java.io.ByteArrayOutputStream
import java.nio.file.{Files, Path, StandardCopyOption}
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.security.cert.{CertificateFactory, X509Certificate}
import javax.net.ssl.{TrustManagerFactory, X509TrustManager}
import scala.jdk.CollectionConverters.*

/** 環境に渡す CA の信頼（truststore）を作れなかった（CA のファイルが読めない・証明書でないなど）. */
final class PreviewTrustError(message: String, cause: Throwable = null) extends RuntimeException(message, cause)

/**
 * 環境のアプリ（コンテナのイメージの JVM）に、内部の CA（PREVIEW_CA_FILE. PEM）を信じさせる.
 * JDK の既定の信頼（sweka の JVM の cacerts）に CA を足した truststore（PKCS12）を作り、pod に読むだけで載せ、
 * -Djavax.net.ssl.trustStore で渡す（JDK は PEM の CA を直接は信頼に足せない）. CA の証明書は公開のものなので、
 * truststore は誰でも読めるファイルにする（コンテナの中の利用者〈65534〉が読むため. パスワードも決まった値）.
 */
object PreviewTrust {

  /** コンテナの中の置き場所. */
  val MountDir = "/etc/sweka-trust"
  val FileName = "truststore.p12"
  val Password = "changeit"

  /** JVM に渡す引数（java の引数か JAVA_TOOL_OPTIONS）. */
  val jvmOptions: List[String] = List(
    s"-Djavax.net.ssl.trustStore=$MountDir/$FileName",
    "-Djavax.net.ssl.trustStoreType=PKCS12",
    s"-Djavax.net.ssl.trustStorePassword=$Password"
  )

  /** PEM のファイルの証明書（1 つも無ければ誤り）. */
  def readPem(pem: Path): List[X509Certificate] = {
    val certs =
      try {
        val in = Files.newInputStream(pem)
        try CertificateFactory.getInstance("X.509").generateCertificates(in).asScala.toList.collect {
            case c: X509Certificate => c
          }
        finally in.close()
      } catch {
        case e: Exception => throw new PreviewTrustError(s"PREVIEW_CA_FILE（$pem）を証明書として読めません: ${e.getMessage}", e)
      }
    if certs.isEmpty then throw new PreviewTrustError(s"PREVIEW_CA_FILE（$pem）に証明書がありません")
    certs
  }

  /** JDK の既定の信頼（sweka の JVM が信じる CA）. */
  def defaultAnchors: List[X509Certificate] = {
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    tmf.init(null: KeyStore)
    tmf.getTrustManagers.toList.collect { case t: X509TrustManager => t.getAcceptedIssuers.toList }.flatten
  }

  /** 既定の信頼に extra を足した truststore（PKCS12）のバイト列. */
  def store(extra: List[X509Certificate], base: List[X509Certificate] = defaultAnchors): Array[Byte] = {
    val ks = KeyStore.getInstance("PKCS12")
    ks.load(null, null)
    base.distinct.zipWithIndex.foreach((c, i) => ks.setCertificateEntry(s"default-$i", c))
    extra.zipWithIndex.foreach((c, i) => ks.setCertificateEntry(s"sbirds-ca-$i", c))
    val out = new ByteArrayOutputStream()
    ks.store(out, Password.toCharArray)
    out.toByteArray
  }

  /**
   * dir/truststore.p12 を作り直す（別名で書いてから置き換える. 同時に作っても読みかけを渡さない）. dir を返す.
   * 2 つ目は中身の印（CA と既定の信頼から決まる. ほかの機械の podman のボリュームの名前に使う）.
   */
  def write(caFile: Path, dir: Path): IO[(Path, String)] = IO.blocking {
    val ca = readPem(caFile)
    val base = defaultAnchors
    Files.createDirectories(dir)
    Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"))
    val tmp = Files.createTempFile(dir, ".truststore-", ".tmp")
    Files.write(tmp, store(ca, base))
    Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-r--r--"))
    Files.move(tmp, dir.resolve(FileName), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    val md = java.security.MessageDigest.getInstance("SHA-256")
    (ca ++ base).foreach(c => md.update(c.getEncoded))
    (dir, md.digest().take(6).map(b => f"$b%02x").mkString)
  }.adaptError {
    case e: PreviewTrustError => e
    case e => new PreviewTrustError(s"環境に渡す truststore を $dir に作れません: ${e.getMessage}", e)
  }
}
