package sweka.api

import cats.effect.*
import sbirds.http.RateLimitConfig
import sbirds.shared.AppError

import scala.concurrent.duration.*

final case class ApiConfig(adminGroups: Set[String],
                           cookieSecure: Boolean,
                           publicUrl: String,
                           sessionTtl: FiniteDuration = 14.days,
                           cookieName: String = "sweka_session",
                           devLogin: Boolean = false,
                           timezone: String = "Asia/Tokyo",
                           version: String = "0.1.0",
                           rateLimit: RateLimitConfig = RateLimitConfig())

/**
 * 環境（プレビュー）の設定.
 * domain は環境のホスト名の親（PREVIEW_DOMAIN）、scheme・port は環境の URL の scheme とポート（ポートは開発だけ）.
 * workDir は配布物を展開する場所、appImage・pgImage・relayImage は pod に置くイメージ.
 * appImages は deploy.yml の image に許すイメージ（APP_IMAGES. 末尾が / なら頭が一致するもの. appImage はいつも許す）.
 * s3 は共用の S3（バケットを作る権限が要る）、s3PublicEndpoint は環境の中から見た共用の S3 の URL.
 * previewKey は環境のアプリに渡す S3 の鍵（PREVIEW_S3_ACCESS_KEY・_SECRET_KEY）. あれば、環境のバケットのポリシーでこの鍵に
 * そのバケットの読み書きだけを許して渡す（sweka 自身の鍵〈リリースのバケットにも届く〉をアプリに渡さない）. 無ければ sweka の鍵を渡す.
 * remote は podman がほかの機械か（PODMAN_REMOTE. 配布物をボリュームで渡す）、upstreamHost は pod のポートを出すアドレスで、
 * 入口・health がつなぐ先（PODMAN_ADDR. 既定 127.0.0.1）.
 */
final case class PreviewConfig(domain: String,
                               scheme: String = "https",
                               port: Option[Int] = None,
                               workDir: java.nio.file.Path = java.nio.file.Path.of("/var/lib/sweka"),
                               appImage: String = "docker.io/library/eclipse-temurin:25-jre",
                               pgImage: String = "docker.io/groonga/pgroonga:4.1.0-alpine-17-slim",
                               relayImage: String = "docker.io/library/busybox:1.37",
                               appImages: List[String] = List("docker.io/library/"),
                               maxEnvs: Int = 12,
                               idleDays: Int = 7,
                               maxDistMb: Int = 512,
                               healthTimeout: FiniteDuration = 3.minutes,
                               s3: Option[S3Settings] = None,
                               s3PublicEndpoint: Option[String] = None,
                               previewKey: Option[(String, String)] = None,
                               gatewayCookie: String = "sweka_gw",
                               gatewayTtl: FiniteDuration = 12.hours,
                               remote: Boolean = false,
                               upstreamHost: String = "127.0.0.1") {

  /** 環境の URL（末尾の / なし）. */
  def url(env: String, project: String): String =
    s"$scheme://${sweka.shared.Rules.host(env, project, domain)}${port.fold("")(p => s":$p")}"

  def secure: Boolean = scheme == "https"

  /** 受け取る配布物の上限（バイト）. */
  def maxDistBytes: Long = maxDistMb.toLong * 1024 * 1024

  /** 入口の Cookie の名前（https なら __Host- を付け、環境のホストだけに効かせる. ほかのホストからは置けない）. */
  def gatewayCookieName: String = if secure then s"__Host-$gatewayCookie" else gatewayCookie
}

/**
 * デプロイの窓口の設定. bucket はリリースの配布物を置く共用の S3 のバケット、keep はプロジェクトごとに残すリリースの数
 * （それより古く、どこにも使われていないものは配布物を片付ける）、maxBytes は受け取る配布物の上限.
 */
final case class ReleaseConfig(bucket: String = "sweka-releases", keep: Int = 20, maxBytes: Long = 512L * 1024 * 1024)

/** 失敗（利用者に見せる AppError）か結果. サービスの操作の戻り値. */
type Res[A] = IO[Either[AppError, A]]

object Res {

  /** 失敗の結果. detail を省くとコードの既定の文言. */
  def fail[A](code: sweka.core.ErrorCode, detail: String | Null = null): Res[A] =
    IO.pure(Left(AppError(code, Option(detail))))
}
