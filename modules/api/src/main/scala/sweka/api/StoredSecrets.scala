package sweka.api

import cats.effect.*
import doobie.Transactor
import sbirds.auth.SecretBox
import sbirds.db.JobLock
import sbirds.http.SecretRewrap
import sweka.db.Secrets

/** 起動のときに、DB に持つ秘密の値を今の形にする（lib の SecretRewrap. 裏で 1 回. JobLock で 1 台だけ）. */
object StoredSecrets {

  /** 暗号文に移す平文の列（行の鍵は id. 文脈は Secrets.Col.context と同じ）. 移した暗号文の列も書き直す. */
  val Plains: List[SecretRewrap.Plain] = Secrets.all.map(c => SecretRewrap.Plain(c.table, c.plain, c.enc))

  /** 初めから暗号文だけの列（書き直すだけ）. */
  val Columns: List[SecretRewrap.Column] = Secrets.encOnly.map((t, c) => SecretRewrap.Column(t, c))

  /** 平文の列の値を暗号化して移し（平文の列は null）、そのあと前の形式・前の鍵の値を今の鍵の v2 に書き直す. */
  def run(xa: Transactor[IO], lock: JobLock, box: SecretBox): IO[Unit] =
    SecretRewrap.run(xa, lock, box)(Columns, Plains)
}
