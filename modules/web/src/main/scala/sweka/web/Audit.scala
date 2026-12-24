package sweka.web

import sbirds.web.AuditRow
import sweka.shared.*

/** 監査ログの表（sbirds-lib の parts/AuditTable.st）に出す形. */
object Audit {

  /** 絞り込める操作の種類. */
  val kinds: List[(String, String)] = List(
    "env" -> "環境",
    "project" -> "プロジェクト",
    "token" -> "デプロイトークン",
    "hook" -> "Webhook",
    "auth" -> "ログイン",
    "api_key" -> "APIキー",
    "user" -> "ユーザー"
  )

  def rows(as: List[AuditDto]): List[AuditRow] = as.map(row)

  private def row(a: AuditDto): AuditRow =
    AuditRow(a.id, a.at, actor(a), Fmt.via(a.via), a.action, Fmt.action(a.action), target(a), detail(a))

  private def actor(a: AuditDto): String =
    a.actor.map(_.name).orElse(a.detail.hcursor.get[String]("by").toOption).getOrElse(Fmt.via(a.via))

  /** 詳細を読める形に（知っている項目は日本語で. 操作者の欄に出すものは除く）. */
  private def detail(a: AuditDto): String =
    AuditRow.detail(a.detail, hide = Set("by")) {
      case ("version", v) => s"版 ${AuditRow.text(v)}"
      case ("sha", v) => if (v.isNull) "" else s"コミット ${AuditRow.text(v).take(12)}"
      case ("reset", v) => if (v.asBoolean.contains(true)) "DB・バケットを作り直し" else ""
      case ("reason", v) => AuditRow.text(v)
      case ("repo", v) => if (AuditRow.text(v).isEmpty) "" else s"リポジトリ ${AuditRow.text(v)}"
      case ("name", v) => s"「${AuditRow.text(v)}」"
      case ("scopes", v) => s"スコープ ${v.asArray.fold(AuditRow.text(v))(_.flatMap(_.asString).mkString("・"))}"
      case ("admins", v) => s"管理者 ${v.noSpaces} 人"
    }

  /** 対象（トークンは ID ではなく名前で見せる）. */
  private def target(a: AuditDto): String =
    Option.when(a.action.startsWith("token."))(a.detail.hcursor.get[String]("name").toOption).flatten
      .orElse(a.target).getOrElse("")
}
