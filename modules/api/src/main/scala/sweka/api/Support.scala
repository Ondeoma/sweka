package sweka.api

import cats.effect.*
import sbirds.http.{OidcLoginFlow, RateLimitConfig}
import sbirds.shared.AppError

import scala.concurrent.duration.*

final case class ApiConfig(adminGroups: Set[String],
                           cookieSecure: Boolean,
                           publicUrl: String,
                           sessionTtl: FiniteDuration = 14.days,
                           cookieName: String = "sweka_session",
                           devLogin: Boolean = false,
                           timezone: String = sbirds.http.TimeZones.Default,
                           version: String = "0.1.0",
                           rateLimit: RateLimitConfig = RateLimitConfig()) {

  /**
   * 画面のセッション・ログインの途中の状態の Cookie の名前. https では __Host- を付け、このホストだけに効かせる
   * （同じ登録ドメインのほかのホスト〈環境のページなど〉から、親ドメインの Cookie で上書き・固定されないように）.
   */
  def sessionCookieName: String = hostOnly(cookieName)

  def loginStateCookieName: String = hostOnly("sweka_login_state")

  /**
   * ログインの途中の state を入れる Cookie. __Host- の Cookie は Path=/ でないとブラウザが保存しないので、
   * lib の既定（/auth）ではなく / にする.
   */
  def loginStateCookie: OidcLoginFlow.StateCookie = OidcLoginFlow.StateCookie(
    loginStateCookieName,
    cookieSecure,
    maxAge = 900,
    path = "/"
  )

  private def hostOnly(n: String): String = if cookieSecure then s"__Host-$n" else n
}

/**
 * 環境（プレビュー）の設定.
 * domain は環境のホスト名の親（PREVIEW_DOMAIN）、scheme・port は環境の URL の scheme とポート（ポートは開発だけ）.
 * workDir は配布物を展開する場所、appImage・pgImage・relayImage は pod に置くイメージ.
 * appImages は deploy.yml の image に許すイメージ（APP_IMAGES. 末尾が / なら頭が一致するもの. appImage はいつも許す）.
 * maxEnvs・maxEnvsPerProject は同時に置ける環境の数（全体・プロジェクトごと）.
 * s3 は共用の S3（バケットを作る権限が要る）、s3PublicEndpoint は環境の中から見た共用の S3 の URL.
 * previewKey は環境のアプリに渡す S3 の鍵（PREVIEW_S3_ACCESS_KEY・_SECRET_KEY）. 環境のバケットのポリシーでこの鍵に
 * そのバケットの読み書きだけを許して渡す. 無ければ preview.s3 の配布を断る（shareS3Key〈PREVIEW_S3_SHARE_KEY. 開発用〉なら sweka の鍵を渡す）.
 * remote は podman がほかの機械か（PODMAN_REMOTE. 配布物をボリュームで渡す）、upstreamHost は pod のポートを出すアドレスで、
 * 入口・health がつなぐ先（PODMAN_ADDR. 既定 127.0.0.1）.
 * egress は環境の外向きの通信の設定（PreviewEgress）.
 * app は環境のアプリのコンテナの設定（PreviewApp）.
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
                               maxEnvsPerProject: Int = 6,
                               idleDays: Int = 7,
                               maxDistMb: Int = 512,
                               healthTimeout: FiniteDuration = PreviewConfig.HealthTimeout,
                               s3: Option[S3Settings] = None,
                               s3PublicEndpoint: Option[String] = None,
                               previewKey: Option[(String, String)] = None,
                               shareS3Key: Boolean = false,
                               gatewayCookie: String = "sweka_gw",
                               gatewayTtl: FiniteDuration = PreviewConfig.GatewayTtl,
                               remote: Boolean = false,
                               upstreamHost: String = "127.0.0.1",
                               egress: PreviewEgress = PreviewEgress(),
                               app: PreviewApp = PreviewApp()) {

  /** 環境のアプリに渡す S3 の鍵（環境用の鍵. 無ければ、開発用に許したときだけ sweka の鍵）. */
  def appS3Key: Option[(String, String)] =
    previewKey.orElse(s3.filter(_ => shareS3Key).map(c => (c.accessKey, c.secretKey)))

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
 * 環境の外向きの通信. network は pod の podman のネットワーク（PREVIEW_NETWORK. None なら podman の既定）.
 * open は環境から内部のアドレスへ届いてよいか（PREVIEW_EGRESS=open. 開発用）、probes は届かないことを確かめる宛先
 * （PREVIEW_EGRESS_PROBE. 既定は sweka の DB）.
 */
final case class PreviewEgress(network: Option[String] = None, open: Boolean = false, probes: List[(String, Int)] = Nil)

/**
 * 環境のアプリのコンテナ. cpus は CPU の上限（0 なら付けない）、user は動かす利用者（None ならイメージの既定）.
 * caFile は中の JVM に信じさせる CA（PREVIEW_CA_FILE. PEM. 内部の CA. None なら JVM の既定の信頼のまま. PreviewTrust）.
 */
final case class PreviewApp(cpus: Double = 1.0,
                            user: Option[String] = Some("65534:65534"),
                            caFile: Option[java.nio.file.Path] = None)

object PreviewConfig {
  val HealthTimeout: FiniteDuration = 3.minutes
  val GatewayTtl: FiniteDuration = 12.hours
}

/**
 * デプロイの窓口の設定. bucket はリリースの配布物を置く共用の S3 のバケット、keep はプロジェクトごとに残すリリースの数
 * （それより古く、どこにも使われていないものは配布物を片付ける）、maxBytes は受け取る配布物の上限.
 */
final case class ReleaseConfig(bucket: String = "sweka-releases", keep: Int = 20, maxBytes: Long = 512L * 1024 * 1024)

/** 失敗（利用者に見せる AppError）か結果. サービスの操作の戻り値. */
type Res[A] = sbirds.http.Res[A]

object Res {

  /** 失敗の結果. detail を省くとコードの既定の文言. */
  def fail[A](code: sweka.core.ErrorCode, detail: String | Null = null): Res[A] =
    IO.pure(Left(AppError(code, Option(detail))))

  /** 「直近のログイン」とみなす長さ. */
  val RecentLogin: java.time.Duration = java.time.Duration.ofMinutes(15)

  /**
   * 画面のセッションで、直近（RecentLogin のあいだ）にログインした人だけ f.
   * 承認を弱める変更・管理者の付け外しなど、漏れた API キー・置き忘れた画面で行われると困る操作に使う.
   */
  def recentSession[A](s: sweka.core.AuthSession)(f: => Res[A]): Res[A] =
    if !s.isSession then fail(sweka.core.ErrorCode.SessionOnly)
    else
      IO.realTimeInstant.flatMap(now =>
        if s.recentLogin(now, RecentLogin) then f else fail(sweka.core.ErrorCode.ReauthRequired)
      )
}
