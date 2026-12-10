package sweka.api

import cats.effect.*
import cats.syntax.all.*
import sbirds.observe.Log
import sweka.core.ErrorCode

import java.time.Instant

/**
 * 環境のアプリからの外向きの通信の確かめ. 環境（プルリクエストのコード）が内部のアドレス（sweka の DB など）へ届くなら、配布を止める.
 * 絞るのは sweka の外（ホストのファイアウォール・podman のネットワーク. README の「外向きの通信」）で、ここでは届かないことを確かめるだけ.
 * PREVIEW_EGRESS=open なら確かめない（開発用. 環境から内部へ届いてよいと決めたとき）.
 * 届かないと確かめた結果は TTL のあいだ覚える（届いた・確かめられなかったときは、次の配布でまた確かめる）.
 */
final class EgressGuard(podman: Podman, cfg: PreviewConfig, checked: Ref[IO, Option[Instant]]) {

  private val Ttl = 600L

  /** Left は配布を止める理由（利用者に見せる文. 宛先は見せない）. */
  def check: IO[Either[String, Unit]] =
    if cfg.egress.open then IO.pure(Right(()))
    else
      (IO.realTimeInstant, checked.get).tupled.flatMap {
        case (now, Some(at)) if at.isAfter(now.minusSeconds(Ttl)) => IO.pure(Right(()))
        case (now, _) =>
          cfg.egress.probes.traverse((h, p) =>
            podman.reachable(cfg.relayImage, cfg.egress.network, h, p).map((h, p, _))
          )
            .flatMap { rs =>
              val open = rs.collect { case (h, p, Some(true)) => s"$h:$p" }
              val unknown = rs.collect { case (h, p, None) => s"$h:$p" }
              if open.nonEmpty then
                Log.report(ErrorCode.PreviewEgressOpen, s"環境から届きます: ${open.mkString(", ")}")
                  .as(Left(ErrorCode.PreviewEgressOpen.message))
              else if unknown.nonEmpty then
                Log.report(ErrorCode.PodmanFailed, s"外向きの通信を確かめられませんでした: ${unknown.mkString(", ")}")
                  .as(Left(s"${ErrorCode.PreviewEgressOpen.message}（確かめるコンテナを動かせませんでした）"))
              else checked.set(Some(now)).as(Right(()))
            }
      }
}

object EgressGuard {
  def apply(podman: Podman, cfg: PreviewConfig): EgressGuard = new EgressGuard(podman, cfg, Ref.unsafe(None))
}
