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
  private def previewConfig(devLogin: Boolean, dbUrl: String): Either[String, PreviewConfig] =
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
      upstream = opt("PODMAN_ADDR").getOrElse(d.upstreamHost)
      // 環境の出口（20000〜29999）は、中継が入口だけの値（X-Sweka-Relay）を確かめるが、値は平文の HTTP で流れる.
      // そのため既定では、この機械の中（127.0.0.1）にだけ出す. ほかの機械の podman で内側のアドレスに出すときは、
      // その網の通信を盗み見られないと確かめてから PODMAN_ADDR_EXPOSED=true にする
      _ <- Either.cond(
        loopback(upstream) || enabled("PODMAN_ADDR_EXPOSED"),
        (),
        s"PODMAN_ADDR=$upstream は 127.0.0.1 ではありません。環境の出口へは入口だけの値を平文で送るので、SSH・WireGuard の転送で 127.0.0.1 に出すか、" +
          "その網の通信を盗み見られないなら PODMAN_ADDR_EXPOSED=true にしてください"
      )
      egress = opt("PREVIEW_EGRESS").map(_.trim.toLowerCase).getOrElse("restricted")
      _ <- Either.cond(Set("restricted", "open")(egress), (), "PREVIEW_EGRESS は restricted か open にしてください")
      probes <- opt("PREVIEW_EGRESS_PROBE").fold(Right(dbProbe(dbUrl).toList))(hostPorts)
      appUser = opt("PREVIEW_APP_USER").getOrElse("65534:65534").trim
      // 環境のアプリの JVM に信じさせる CA（PEM. 内部の CA など. 起動のときに読めるかを確かめる）
      caFile <- opt("PREVIEW_CA_FILE").map(_.trim).filter(_.nonEmpty).traverse(f =>
        Either.cond(
          java.nio.file.Files.isReadable(java.nio.file.Path.of(f)),
          java.nio.file.Path.of(f).toAbsolutePath,
          s"PREVIEW_CA_FILE（$f）を読めません（環境のアプリに信じさせる CA の PEM）"
        )
      )
      cpus <- opt("PREVIEW_CPUS").fold(Right(d.app.cpus))(v =>
        v.toDoubleOption.filter(_ >= 0).toRight(s"PREVIEW_CPUS は 0 以上の数にしてください（0 なら上限なし）: $v")
      )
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
      maxEnvsPerProject = int("MAX_ENVS_PER_PROJECT").getOrElse(d.maxEnvsPerProject),
      idleDays = int("IDLE_DAYS").getOrElse(d.idleDays),
      maxDistMb = int("MAX_DIST_MB").getOrElse(d.maxDistMb),
      healthTimeout = int("HEALTH_TIMEOUT").map(_.seconds).getOrElse(d.healthTimeout),
      s3 = s3,
      s3PublicEndpoint =
        opt("S3_PUBLIC_ENDPOINT").orElse(s3Port.map(p => s"http://host.containers.internal:$p")),
      // 環境のアプリに渡す S3 の鍵. 無ければ preview.s3 の配布を断る（sweka の鍵はリリースのバケットにも届くので、
      // 開発用のログインで PREVIEW_S3_SHARE_KEY=true にしたときだけ渡す）
      previewKey = (opt("PREVIEW_S3_ACCESS_KEY"), opt("PREVIEW_S3_SECRET_KEY")).tupled,
      shareS3Key = devLogin && enabled("PREVIEW_S3_SHARE_KEY"),
      remote = enabled("PODMAN_REMOTE"),
      upstreamHost = upstream,
      egress = PreviewEgress(opt("PREVIEW_NETWORK").map(_.trim).filter(_.nonEmpty), egress == "open", probes),
      app = PreviewApp(cpus, Option(appUser).filter(u => u.nonEmpty && u != "image"), caFile)
    )

  private def loopback(host: String): Boolean =
    Set("127.0.0.1", "localhost", "::1", "[::1]")(host.trim.toLowerCase) || host.trim.startsWith("127.")

  /** 外向きの通信を確かめる宛先の既定: sweka の DB（環境から届いてはいけないものの代表. この機械なら、環境から見たこの機械）. */
  private def dbProbe(dbUrl: String): Option[(String, Int)] =
    scala.util.Try(java.net.URI.create(dbUrl.stripPrefix("jdbc:"))).toOption.flatMap(u =>
      Option(u.getHost).map(h =>
        (if loopback(h) then "host.containers.internal" else h, if u.getPort > 0 then u.getPort else 5432)
      )
    )

  /** host:port のカンマ区切り. */
  private def hostPorts(v: String): Either[String, List[(String, Int)]] =
    v.split(',').map(_.trim).filter(_.nonEmpty).toList.traverse { hp =>
      hp.lastIndexOf(':') match {
        case i if i > 0 && "^[A-Za-z0-9.-]+$".r.matches(hp.take(i)) =>
          hp.drop(i + 1).toIntOption.filter(p => p > 0 && p < 65536).map((hp.take(i), _))
            .toRight(s"PREVIEW_EGRESS_PROBE のポートが正しくありません: $hp")
        case _ => Left(s"PREVIEW_EGRESS_PROBE は host:port のカンマ区切りにしてください: $hp")
      }
    }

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
      // 秘密の値（Webhook の秘密・stui の受信 Webhook の URL・環境の乱数）を DB で暗号化する鍵. 開発用のログインのときだけ省ける
      appSecret <- opt("APP_SECRET") match {
        case Some(s) => sbirds.auth.SecretBox.checkSecret(s)
        case None if devLogin => Right("sweka-development-app-secret-0123456789")
        case None => Left("APP_SECRET（32文字以上の乱数. openssl rand -base64 48 など）を設定してください")
      }
      preview <- previewConfig(devLogin, dbUrl)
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
      tz <- opt("TIMEZONE").getOrElse(sbirds.http.TimeZones.Default) match {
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
        appSecret = appSecret,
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
