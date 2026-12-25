package sweka.api

import cats.effect.*
import io.circe.Json
import sbirds.auth.{IdpProfile, UserEventHandler}
import sweka.db.UserStore

/**
 * IdP（sruru）で使えなくなった・戻った・値が変わった利用者の処理（知らせ `/auth/user-events` と 1 日 1 回の照らし合わせから呼ばれる）.
 * 止める: 印を付け、画面と入口（環境のホスト）のセッションを消す. 人の API キーは消さず、使うたびに印を見て断る.
 * 戻す: 印だけを外す（管理者が無効にした分は残す）. デプロイトークンはプロジェクトのものなので、どちらでも変えない.
 * 何度呼ばれても同じ結果になる. 知らない sub は何もしない.
 * 値が変わった: 名前・メールアドレス・アイコンの URL を、ログインを待たずに合わせる.
 */
final class IdpUserEvents(users: UserStore) extends UserEventHandler {

  def revoked(sub: String, reason: String): IO[Unit] = users.idpRevoke(sub, reason)

  def restored(sub: String): IO[Unit] = users.idpRestore(sub)

  override def updated(sub: String, claims: Json): IO[Unit] = users.updateFromIdp(sub, IdpProfile.of(claims))
}
