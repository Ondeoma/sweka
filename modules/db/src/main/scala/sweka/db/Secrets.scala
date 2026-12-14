package sweka.db

import sbirds.auth.SecretBox

import java.util.UUID

/**
 * DB に暗号化して持つ秘密の値の列と、列ごとの文脈. 起動のときの移し替え・書き直しは sweka.api.StoredSecrets.
 * ストアは書くときに暗号化し（平文の列は null）、読むときに開く（`box.reveal`. 暗号文が無ければ移す前の平文の値）.
 */
object Secrets {

  /** 暗号化する列: (表, 平文の列, 暗号文の列). 行の鍵はどれも id. 文脈は lib の SecretRewrap.Plain と同じ形. */
  final case class Col(table: String, plain: String, enc: String) {
    def context(id: UUID): String = SecretBox.context(table, enc, id)
  }

  val ProjectHook: Col = Col("project", "hook_secret", "hook_secret_enc")
  val TargetHook: Col = Col("deploy_target", "stui_hook", "stui_hook_enc")
  val EnvSecret: Col = Col("env", "secret", "secret_enc")
  val all: List[Col] = List(ProjectHook, TargetHook, EnvSecret)

  /** 暗号文だけの列（平文の列が無かったもの. 起動のときは書き直しだけ）: (表, 暗号文の列). 行の鍵は id. */
  val EnvRelay: (String, String) = ("env", "relay_secret_enc")
  val encOnly: List[(String, String)] = List(EnvRelay)

  /** 環境の中継の乱数（env.relay_secret_enc）の文脈. */
  def envRelay(id: UUID): String = SecretBox.context(EnvRelay._1, EnvRelay._2, id)
}
