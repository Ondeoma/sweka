package sweka.app

import sbirds.http.Env.*
import sbirds.db.*
import cats.effect.*
import sweka.api.*
import sbirds.auth.OidcConfig
import sbirds.http.RateLimitConfig
import cats.syntax.all.*
import scala.concurrent.duration.*

/** 設定は環境変数から読む。 */
object Config {

  /** カンマ区切りの一覧（グループの名前は空白を含むことがあるので、Env.list と違って空白では区切らない）。 */
  private def commaList(name: String): List[String] =
    opt(name).toList.flatMap(_.split(',').map(_.trim).filter(_.nonEmpty))

  /** 環境（プレビュー）の設定. 開発（DEV_LOGIN）は PREVIEW_DOMAIN=localhost・http で、URL に HTTP_PORT を付ける. */
  private def previewConfig(devLogin: Boolean): Either[String, PreviewConfig] =
    for {
      domain <- opt("PREVIEW_DOMAIN").map(_.trim.toLowerCase.stripPrefix(".")).filter(_.nonEmpty)
        .toRight("PREVIEW_DOMAIN（環境のホスト名の親. 例: pv.example.com。開発は localhost）を設定してください")
      _ <- Either.cond(
        "^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$".r.matches(domain),
        (),
        s"PREVIEW_DOMAIN が正しくありません: $domain"
      )
      scheme = opt("PREVIEW_SCHEME").getOrElse("https")
      _ <- Either.cond(Set("http", "https")(scheme), (), "PREVIEW_SCHEME は http か https にしてください")
      _ <- Either.cond(
        scheme == "https" || devLogin || domain == "localhost",
        (),
        "PREVIEW_SCHEME=http は開発（DEV_LOGIN）でだけ使えます"
      )
      workDir = java.nio.file.Path.of(opt("WORK_DIR").getOrElse("/var/lib/sweka")).toAbsolutePath
      // 展開したディレクトリを podman の -v <場所>:/app:ro に渡すため、区切りの文字は使えない
      _ <- Either.cond(!workDir.toString.exists(c => c == ':' || c == ','), (), "WORK_DIR に : と , は使えません")
      s3 = (opt("S3_ENDPOINT"), opt("S3_ACCESS_KEY"), opt("S3_SECRET_KEY")).mapN((e, a, k) =>
        S3Settings(e, a, k, opt("S3_REGION").getOrElse("us-east-1"))
      )
      s3Port = s3.flatMap(c => scala.util.Try(java.net.URI.create(c.endpoint)).toOption).map(u =>
        if u.getPort > 0 then u.getPort else if u.getScheme == "https" then 443 else 80
      )
      d = PreviewConfig(domain)
    } yield PreviewConfig(
      domain = domain,
      scheme = scheme,
      port = int("PREVIEW_PORT").orElse(Option.when(domain == "localhost")(int("HTTP_PORT").getOrElse(8080))),
      workDir = workDir,
      appImage = opt("APP_IMAGE").getOrElse(d.appImage),
      pgImage = opt("PG_IMAGE").getOrElse(d.pgImage),
      relayImage = opt("RELAY_IMAGE").getOrElse(d.relayImage),
      appImages = opt("APP_IMAGES").map(_.split(",").map(_.trim).filter(_.nonEmpty).toList).getOrElse(d.appImages),
      maxEnvs = int("MAX_ENVS").getOrElse(d.maxEnvs),
      idleDays = int("IDLE_DAYS").getOrElse(d.idleDays),
      maxDistMb = int("MAX_DIST_MB").getOrElse(d.maxDistMb),
      healthTimeout = int("HEALTH_TIMEOUT").map(_.seconds).getOrElse(d.healthTimeout),
      s3 = s3,
      s3PublicEndpoint =
        opt("S3_PUBLIC_ENDPOINT").orElse(s3Port.map(p => s"http://host.containers.internal:$p")),
      // 環境のアプリに渡す S3 の鍵（無ければ sweka の鍵を渡す. sweka のバケット〈リリース〉にも届くので、分けるのを勧める）
      previewKey = (opt("PREVIEW_S3_ACCESS_KEY"), opt("PREVIEW_S3_SECRET_KEY")).tupled,
      remote = enabled("PODMAN_REMOTE"),
      upstreamHost = opt("PODMAN_ADDR").getOrElse(d.upstreamHost)
    )

  def load: IO[AppConfig] = IO.fromEither(
    (for {
      dbUrl <- required("DATABASE_URL")
      dbUser <- required("DATABASE_USER")
      dbPass <- required("DATABASE_PASSWORD")
      pub <- required("PUBLIC_URL")
      // 開発用のログインは名前だけでだれにでも（管理者にも）なれるので、手元（localhost）で開くときだけ（sbirds.http.Env.devLogin）
      devLogin <- devLogin(pub)
      _ <- Either.cond(!(devLogin && pub.startsWith("https://")), (), "DEV_LOGIN（開発用のログイン）は https の PUBLIC_URL では使えません")
      oidc <- (opt("OIDC_ISSUER"), opt("OIDC_CLIENT_ID"), opt("OIDC_CLIENT_SECRET")) match {
        case (Some(_), Some(_), Some(_)) if devLogin =>
          Left("DEV_LOGIN（開発用のログイン）は OIDC と同時には使えません。本番では DEV_LOGIN を外してください")
        case (Some(i), Some(c), Some(s)) =>
          Right(Some(OidcConfig(
            i,
            c,
            s,
            s"${pub.stripSuffix("/")}/auth/callback",
            opt("OIDC_GROUPS_CLAIM").getOrElse("groups")
          )))
        case (None, None, None) if devLogin => Right(None)
        case _ => Left("OIDC_ISSUER・OIDC_CLIENT_ID・OIDC_CLIENT_SECRET を設定してください（開発中は DEV_LOGIN=true で省略できます）")
      }
      preview <- previewConfig(devLogin)
      bucket = opt("RELEASE_BUCKET").getOrElse(ReleaseConfig().bucket)
      _ <- Either.cond(
        "^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$".r.matches(bucket),
        (),
        s"RELEASE_BUCKET がバケットの名前として正しくありません: $bucket"
      )
      outbound <- sbirds.net.NetGuard.Policy.allowList(
        list("OUTBOUND_ALLOW_HOSTS"),
        if enabled("OUTBOUND_ALLOW_PRIVATE") then sbirds.net.NetGuard.Allow.Private
        else sbirds.net.NetGuard.Allow.PublicOnly
      )
      rate <- RateLimitConfig.fromEnv()
      // 待ち受けるアドレス（BIND_HOST. 既定 0.0.0.0. 開発用のログインのときは 127.0.0.1）
      bind <- bindHost(devLogin)
      tz <- opt("TIMEZONE").getOrElse("Asia/Tokyo") match {
        case z if scala.util.Try(java.time.ZoneId.of(z)).isSuccess => Right(z)
        case z => Left(s"TIMEZONE が正しくありません: $z（例: Asia/Tokyo）")
      }
    } yield {
      val base = pub.stripSuffix("/")
      AppConfig(
        port = int("HTTP_PORT").getOrElse(8080),
        db = DbConfig(dbUrl, dbUser, dbPass, int("DATABASE_POOL_SIZE").getOrElse(10)),
        oidc = oidc,
        api = ApiConfig(
          adminGroups = commaList("ADMIN_GROUPS").toSet,
          cookieSecure = base.startsWith("https://"),
          publicUrl = base,
          devLogin = devLogin,
          timezone = tz,
          // ログインしなくても使える入口の、IP ごとの1分あたりの回数（0 なら制限しない）
          rateLimit = rate
        ),
        staticDir = opt("STATIC_DIR"),
        preview = preview,
        bindHost = bind,
        release = ReleaseConfig(
          bucket,
          int("RELEASE_KEEP").getOrElse(ReleaseConfig().keep).max(1),
          preview.maxDistBytes
        ),
        outbound = outbound,
        podman = opt("PODMAN").getOrElse("podman").split("\\s+").toList.filter(_.nonEmpty),
        nodeId = opt("NODE_ID").getOrElse(java.net.InetAddress.getLocalHost.getHostName + "-" +
          java.util.UUID.randomUUID().toString.take(8))
      )
    }).left.map(new IllegalArgumentException(_))
  )
}
