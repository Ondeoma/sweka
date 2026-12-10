package sweka.api

import cats.effect.*
import org.http4s.*
import sbirds.http.RateLimitConfig
import sweka.core.ErrorCode

import scala.concurrent.duration.FiniteDuration

/**
 * sweka の回数の制限（共通の数え方は sbirds-lib の RateLimit.standard）.
 * sweka だけの違い: Git のサービスの Webhook（/api/hooks/…. ログインなしで届き、本文の HMAC を計算させる）も公開の入口の枠で数える.
 */
object RateLimits {

  def apply(routes: HttpRoutes[IO], cfg: RateLimitConfig, clock: IO[FiniteDuration] = IO.realTime): HttpRoutes[IO] =
    sbirds.http.RateLimit.standard(routes, cfg, ErrorCode.TooManyRequests, clock)(b => {
      case sbirds.http.RateLimit.Path("api" :: "hooks" :: _) => b.public
    })
}
