package sweka.auth

/** プロジェクトのデプロイトークン（sweka_dt_ で始まる. CI 用）. */
object DeployTokens extends sbirds.auth.ApiKeys("sweka_dt_")

/** 配置先のノードの agent のトークン（sweka_ag_ で始まる. 1 つのノードの指示と報告だけができる）. */
object AgentTokens extends sbirds.auth.ApiKeys("sweka_ag_")

/** 人の APIキー（sweka_ で始まる）. デプロイトークン・agent のトークンと見分けられるよう、それらの接頭辞で始まるものは作らない. */
object ApiKeys extends sbirds.auth.ApiKeys("sweka_") {
  private def other(s: String): Boolean = DeployTokens.looksLike(s) || AgentTokens.looksLike(s)

  override def generate(): (String, String) = Iterator.continually(super.generate()).find((k, _) => !other(k)).get

  override def looksLike(s: String): Boolean = super.looksLike(s) && !other(s)
}

/** sweka の秘密の値の暗号化（鍵の salt は sweka 固有. 変えると保存済みの値を復号できなくなる. 列ごとの文脈は sweka.db.Secrets）. */
object SecretBox {
  def apply(secret: String, previous: List[String] = Nil): sbirds.auth.SecretBox =
    new sbirds.auth.SecretBox(secret, "sweka-secret-box:", previous)
}

type SecretBox = sbirds.auth.SecretBox
