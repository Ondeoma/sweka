<script lang="scala">
import sweka.web.*
import sweka.shared.*

// 監査ログの表（管理の画面と、プロジェクトの設定で使う）. 操作の種類で絞り込める
case class Props(rows: List[AuditDto], loaded: Boolean = true)

case class State(kind: RV[String] = RV(""))

def initState(props: Props) = State()

/** 操作の種類（env・project・token など）. */
def kindOf(a: AuditDto): String = a.action.takeWhile(_ != '.')

def kinds(props: Props): List[(String, String)] =
  List("" -> "すべての操作", "env" -> "環境", "project" -> "プロジェクト", "token" -> "デプロイトークン", "hook" -> "Webhook",
    "auth" -> "ログイン", "api_key" -> "APIキー", "user" -> "ユーザー").filter((k, _) => k.isEmpty || props.rows.exists(kindOf(_) == k))

def shown(s: State, props: Props) = s.kind.mapC(k => props.rows.filter(a => k.isEmpty || kindOf(a) == k))

def actor(a: AuditDto): String = a.actor.map(_.name).orElse(a.detail.hcursor.get[String]("by").toOption).getOrElse(Fmt.via(a.via))

/** 詳細を読める形に（知っている項目は日本語で）. */
def detail(a: AuditDto): String = a.detail.asObject.fold("") { o =>
  o.toList.filterNot((k, _) => k == "by").map { (k, v) =>
    val str = v.asString.getOrElse(v.noSpaces)
    k match {
      case "version" => s"版 $str"
      case "sha" => if (v.isNull) "" else s"コミット ${str.take(12)}"
      case "reset" => if (v.asBoolean.contains(true)) "DB・バケットを作り直し" else ""
      case "reason" => str
      case "repo" => if (str.isEmpty) "" else s"リポジトリ $str"
      case "name" => s"「$str」"
      case "scopes" => s"スコープ ${v.asArray.fold(str)(_.flatMap(_.asString).mkString("・"))}"
      case "admins" => s"管理者 ${v.noSpaces} 人"
      case _ => s"$k: ${str.take(80)}"
    }
  }.filter(_.nonEmpty).mkString("・")
}

/** 対象（デプロイトークンは ID ではなく名前で見せる）. */
def target(a: AuditDto): String =
  if (a.action.startsWith("token.")) a.detail.hcursor.get[String]("name").toOption.getOrElse(a.target.getOrElse("")) else a.target.getOrElse("")

def danger(a: AuditDto): Boolean = a.action.endsWith(".delete") || a.action.endsWith(".revoke") || a.action == "auth.denied"
</script>

<template>
  <div>
    <div class="row tools">
      <select v-model="s.kind" aria-label="操作の種類で絞り込み"><option v-for="k in kinds(props)" :value="k._1">{{ k._2 }}</option></select>
      <span class="muted small">{{ shown(s, props).v.size }} 件</span>
    </div>
    <div class="table-wrap">
      <table class="list">
        <thead><tr><th>日時</th><th>操作者</th><th>経路</th><th>操作</th><th>対象</th><th>詳細</th></tr></thead>
        <tbody>
          <tr v-for="a in shown(s, props)" :key="a.id">
            <td class="small nowrap" :title="Fmt.dateTime(a.at)">{{ Fmt.ago(a.at) }}</td>
            <td class="small">{{ actor(a) }}</td>
            <td class="small nowrap">{{ Fmt.via(a.via) }}</td>
            <td class="nowrap"><span :class='if (danger(a)) "badge danger" else "badge"' :title="a.action">{{ Fmt.action(a.action) }}</span></td>
            <td class="small target"><code v-if="target(a).nonEmpty">{{ target(a) }}</code></td>
            <td class="small muted detail">{{ detail(a) }}</td>
          </tr>
          <tr v-if="props.loaded && shown(s, props).v.isEmpty"><td colspan="6" class="muted">記録はありません</td></tr>
          <tr v-if="!props.loaded"><td colspan="6" class="muted">読み込み中…</td></tr>
        </tbody>
      </table>
    </div>
  </div>
</template>

<style scoped>
.tools { margin-bottom: .5rem; gap: .6rem; }
td:nth-child(2) { min-width: 6rem; }
td:nth-child(6) { min-width: 9rem; }
.target { word-break: break-all; max-width: 18rem; }
.detail { word-break: break-all; max-width: 22rem; }
</style>
