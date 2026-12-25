<script lang="scala">
import io.github.ondeoma.scalactive.st.EventValues.*
import sweka.web.*
import io.circe.syntax.*
import sweka.shared.*
import sweka.web.parts.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 管理（システム管理者）: ユーザー・監査ログ（システム管理者は、すべてのプロジェクトの管理者として扱う. プロジェクトの作成・削除もできる）
case class State(tab: RV[String] = RV("users"), users: RV[List[UserDto]] = RV(Nil), q: RV[String] = RV(""), audit: RV[List[AuditDto]] = RV(Nil), auditLoaded: RV[Boolean] = RV(false))

def initState() = State()

def loadUsers(s: State): Unit = Toasts.report(Api.get[List[UserDto]]("/api/admin/users" + Api.query("q" -> Some(s.q.v.trim))))(s.users := _)
def loadAudit(s: State): Unit = Toasts.report(Api.get[List[AuditDto]]("/api/admin/audit?limit=200")) { a => s.audit := a; s.auditLoaded := true }

def mounted(s: State): Unit = { pageTitle("管理"); loadUsers(s); loadAudit(s) }

def openTab(s: State, v: String): Unit = { s.tab := v; if (v == "audit") loadAudit(s) }

/** 変えられなかったときも読み直す（チェックボックスを元の状態に戻す）. */
def setUser(s: State, u: UserDto, admin: Option[Boolean], disabled: Option[Boolean]): Unit =
  Api.patchUnit(s"/api/admin/users/${u.id}", UpdateUserReq(admin, disabled).asJson).onComplete { r =>
    r.failed.foreach(Toasts.error)
    loadUsers(s)
  }

/** 無効にするときは確かめる（確かめている間・やめたときは、チェックを入れない）. */
def setDisabled(s: State, u: UserDto, e: org.scalajs.dom.Event): Unit =
  if (!e.checked) setUser(s, u, None, Some(false))
  else {
    e.preventDefault()
    Dialog.confirm(s"${u.name} を無効にしますか？（ログインしている画面からもログアウトされ、APIキーも使えなくなります）", "無効にする")(
      setUser(s, u, None, Some(true)))
  }

def tab(s: State, v: String) = s.tab.mapC(x => if (x == v) "active" else "")
def isTab(s: State, v: String) = s.tab.mapC(_ == v)
def me(u: UserDto): Boolean = Store.myId.contains(u.id)
</script>

<template>
  <div class="page">
    <h1>管理</h1>
    <nav class="tabs">
      <button :class='tab(s, "users")' @click='openTab(s, "users")'>ユーザー</button>
      <button :class='tab(s, "audit")' @click='openTab(s, "audit")'>監査ログ</button>
    </nav>
    <div v-if='isTab(s, "users")'>
      <form class="row" @submit.prevent="loadUsers(s)"><input type="search" v-model="s.q" placeholder="名前・メールで絞り込み" aria-label="名前・メールで絞り込み"><button type="submit">検索</button><span class="muted small">{{ s.users.v.size }} 人</span></form>
      <p class="muted small">ユーザーは初めてログインしたときに作られます。名前とアイコンは、ログインのたびに IdP（{{ AppNames.of("sruru") }}）のものを写します。
        IdP のグループ（ADMIN_GROUPS）に入っている人は、ここでの設定によらず管理者です。
        システム管理者は、プロジェクトを作る・消すことができ、すべてのプロジェクトで管理者として扱います。退職などで外す人は「無効」にしてください（セッションと APIキーがすぐに使えなくなります）。
        IdP で外した人は自動で止まり（「IdP で停止中」）、IdP で戻すと自動で戻ります。</p>
      <div class="table-wrap">
        <table class="list">
          <thead><tr><th>名前</th><th>メール</th><th>グループ</th><th>最終ログイン</th><th>管理者</th><th>無効</th></tr></thead>
          <tbody>
            <tr v-for="u in s.users" :key="u.id">
              <td><Avatar :user="Some(Person(u.id.toString, u.name, u.avatarUrl))" :size="22" /> {{ u.name }} <span v-if="me(u)" class="badge">あなた</span><span v-if="u.idpRevoked" class="badge danger">IdP で停止中</span></td>
              <td class="small">{{ u.email.getOrElse("") }}</td>
              <td class="small">{{ u.groups.mkString(", ") }}</td>
              <td class="small nowrap" :title='u.lastLoginAt.map(Fmt.dateTime).getOrElse("")'>{{ u.lastLoginAt.map(Fmt.ago).getOrElse("") }}</td>
              <td><input type="checkbox" :checked="u.isAdmin" :disabled="me(u)" :aria-label='s"${u.name} を管理者にする"' @change="setUser(s, u, Some(event.checked), None)"></td>
              <td><input type="checkbox" :checked="u.disabled" :disabled="me(u)" :aria-label='s"${u.name} を無効にする"' @click="setDisabled(s, u, event)"></td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
    <div v-if='isTab(s, "audit")'>
      <div class="row"><p class="muted small grow">すべてのプロジェクト・環境とログイン・ユーザーの変更の記録です（新しい順に 200 件まで）。</p><button class="small" @click="loadAudit(s)">読み直す</button></div>
      <AuditTable :rows="Audit.rows(s.audit.v)" :kinds="Audit.kinds" :loaded="s.auditLoaded.v" />
    </div>
  </div>
</template>

