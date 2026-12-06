package sweka.api

import cats.effect.*
import org.http4s.client.Client
import sbirds.db.OutboxResult
import sbirds.links.{StuiClient, StuiMessage}
import sbirds.observe.Log
import sweka.core.ErrorCode

/** 配置先の通知（stui の受信 Webhook）. 送れなくてもデプロイは止めない（ログに残す）. テストでは偽物に差し替える. */
trait Notifier {

  /** hook（受信 Webhook の URL）へ送る. 待たずに裏で送る. */
  def send(hook: String, m: StuiMessage): IO[Unit]
}

object Notifier {
  val none: Notifier = (_, _) => IO.unit

  /** http は送り先を確かめるクライアント（sbirds.net.NetGuard.client）. */
  def stui(http: Client[IO]): Notifier = (hook, m) =>
    StuiClient.postHook(http, hook, m, "sweka").flatMap {
      case (OutboxResult.Sent, _) => IO.unit
      case (r, code) => Log.report(ErrorCode.NotifyFailed, s"$r${code.fold("")(c => s"（HTTP $c）")}")
    }.handleErrorWith(e => Log.report(ErrorCode.NotifyFailed, e.getClass.getSimpleName)).start.void
}
