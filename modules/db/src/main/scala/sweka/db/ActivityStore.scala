package sweka.db

import cats.effect.*
import doobie.*
import sbirds.db.{AuditLog, AuditLogStore}
import sweka.shared.*

/** 監査ログ（読み書きは sbirds-lib の AuditLogStore. ここでは画面に返す形にするだけ）。 */
final class ActivityStore(xa: Transactor[IO])
  extends AuditLogStore[AuditDto](xa, AuditLog(scope = Some("project_id"))) {

  protected def dto(e: AuditLog.Entry): AuditDto =
    AuditDto(e.id, e.at, e.actor.map(a => UserBrief(a.id, a.name, a.avatarUrl)), e.via, e.action, e.target, e.detail)
}
