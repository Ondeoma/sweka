<script lang="scala">
import sweka.web.*
import sweka.web.parts.*
import sweka.shared.*
import org.scalajs.dom

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// プロジェクトの設定: リポジトリ・管理者・デプロイトークン・Webhook の秘密・監査ログ・削除. 管理者でない人には、管理者と使い方だけを見せる
case class Props(name: String)

case class State(project: RV[Option[ProjectDto]] = RV(None),
                 repo: RV[String] = RV(""),
                 saveRepo: ActionState = useAction(),
                 admins: RV[List[UserBrief]] = RV(Nil),
                 original: RV[List[UserBrief]] = RV(Nil),
                 saveAdmins: ActionState = useAction(),
                 tokens: RV[List[DeployTokenDto]] = RV(Nil),
                 tokenName: RV[String] = RV(""),
                 tokenPreview: RV[Boolean] = RV(true),
                 tokenRelease: RV[Boolean] = RV(false),
                 tokenDeploy: RV[Boolean] = RV(false),
                 tokenTargets: RV[String] = RV(""),
                 tokenPrefix: RV[String] = RV("pr-"),
                 createToken: ActionState = useAction(),
                 created: RV[Option[String]] = RV(None),
                 hook: RV[Option[HookSecretDto]] = RV(None),
                 audit: RV[List[AuditDto]] = RV(Nil),
                 auditLoaded: RV[Boolean] = RV(false))

def initState(props: Props) = State()

def mounted(s: State, props: Props): Unit = {
  pageTitle(s"${props.name} の設定")
  load(s, props)
  LeaveGuard.install(() => s.created.v.isDefined || s.hook.v.isDefined || dirty(s).v, "まだ控えていないトークン・秘密か、保存していない管理者の変更があります。捨てて移りますか？")
}

def load(s: State, props: Props): Unit =
  Toasts.report(Api.project(props.name)) { p =>
    s.project := Some(p); s.repo := p.repo
    Toasts.report(Api.admins(props.name)) { a => s.admins := a; s.original := a }
    if (p.canManage) { loadTokens(s, props); loadAudit(s, props) }
  }

/** プロジェクトの情報だけを読み直す（管理者の数・Webhook の秘密の有無）. */
def reloadProject(s: State, props: Props): Unit = Api.project(props.name).foreach(p => s.project := Some(p))
def loadTokens(s: State, props: Props): Unit = Toasts.report(Api.tokens(props.name))(s.tokens := _)
def loadAudit(s: State, props: Props): Unit = Toasts.report(Api.projectAudit(props.name)) { a => s.audit := a; s.auditLoaded := true }

def manage(s: State) = s.project.mapC(_.exists(_.canManage))
def origin: String = dom.window.location.origin

// ---------------------------------------------------------------- リポジトリ

def repoOk(s: State) = s.repo.mapC(r => Rules.repo(r.trim))
def repoDirty(s: State) = computed(s.project.v.exists(_.repo != s.repo.v.trim))

def saveRepo(s: State, props: Props): Unit =
  s.saveRepo.run(Api.updateProject(props.name, s.repo.v.trim)).foreach { p => s.project := Some(p); s.repo := p.repo; Toasts.show("リポジトリを保存しました") }

// ---------------------------------------------------------------- 管理者

def dirty(s: State) = computed(s.admins.v.map(_.id) != s.original.v.map(_.id))
def exclude(s: State) = s.admins.mapC(_.map(_.id.toString))
def addAdmin(s: State, u: UserBrief): Unit = if (!s.admins.v.exists(_.id == u.id)) s.admins := s.admins.v :+ u
def removeAdmin(s: State, u: UserBrief): Unit = s.admins := s.admins.v.filterNot(_.id == u.id)

def saveAdmins(s: State, props: Props): Unit =
  s.saveAdmins.run(Api.setAdmins(props.name, s.admins.v.map(_.id))).foreach { a =>
    s.admins := a; s.original := a; Toasts.show("管理者を保存しました")
    reloadProject(s, props)
  }

// ---------------------------------------------------------------- デプロイトークン

/** 選んだ範囲（deploy は配置先を空白・カンマで区切って絞る. 空ならすべての配置先）. */
def tokenScopes(s: State): List[String] = {
  val targets = s.tokenTargets.v.split("[,\\s]+").map(_.trim).filter(_.nonEmpty).toList
  (if (s.tokenPreview.v) List("preview") else Nil) ++
    (if (s.tokenRelease.v) List("release") else Nil) ++
    (if (!s.tokenDeploy.v) Nil else if (targets.isEmpty) List("deploy") else targets.map(t => s"deploy:$t"))
}

def createToken(s: State, props: Props): Unit = {
  val req = CreateDeployTokenReq(s.tokenName.v.trim, Some(tokenScopes(s)), Some(s.tokenPrefix.v.trim).filter(_.nonEmpty))
  s.createToken.run(Api.createToken(props.name, req)).foreach { r =>
    s.created := Some(r.token); s.tokenName := ""; loadTokens(s, props); loadAudit(s, props)
  }
}

/** 範囲の表示. */
def scopeLabel(t: DeployTokenDto): String =
  t.scopes.map {
    case "preview" => "プレビュー"
    case "release" => "リリース"
    case "deploy" => "デプロイ（すべて）"
    case d if d.startsWith("deploy:") => s"デプロイ（${d.drop(7)}）"
    case x => x
  }.mkString("・") + t.envPrefix.fold("")(p => s"（環境 $p…）")

def revoke(s: State, props: Props, t: DeployTokenDto): Unit =
  Dialog.confirm(s"デプロイトークン「${t.name}」を失効させますか？このトークンを使っている CI は配布できなくなります。", "失効させる") {
    Toasts.report(Api.revokeToken(props.name, t.id)) { _ => Toasts.show(s"「${t.name}」を失効させました"); loadTokens(s, props); loadAudit(s, props) }
  }

def onceRows(s: State, props: Props) = s.created.mapC(_.fold(List.empty[(String, String)]) { t =>
  List(
    "デプロイトークン" -> t,
    "リポジトリの直下で配布する（tools/preview.sh）" -> s"SWEKA_URL=$origin SWEKA_TOKEN=$t SWEKA_PROJECT=${props.name} preview.sh",
    "環境を開く（手元から. CI の smoke には preview.sh --smoke が入口だけの短命のトークンを渡す）" -> s"curl -fsS -H \"X-Sweka-Token: $t\" <環境の URL>/healthz"
  )
})

// ---------------------------------------------------------------- Webhook

def regenerate(s: State, props: Props): Unit = {
  def go(): Unit = Toasts.report(Api.regenerateHookSecret(props.name)) { h =>
    s.hook := Some(h); reloadProject(s, props); loadAudit(s, props)
  }
  if (s.project.v.exists(_.hookSecretSet)) Dialog.confirm("Webhook の秘密を作り直しますか？リポジトリに登録した秘密も、新しいものに変える必要があります。", "作り直す")(go())
  else go()
}

def clearHook(s: State, props: Props): Unit =
  Dialog.confirm("Webhook の秘密を消しますか？リポジトリからの Webhook を受け付けなくなります（プルリクエストを閉じても環境が消えません）。", "消す") {
    Toasts.report(Api.clearHookSecret(props.name)) { _ => Toasts.show("Webhook の秘密を消しました"); reloadProject(s, props) }
  }

def hookRows(s: State) = s.hook.mapC(_.fold(List.empty[(String, String)])(h => List("URL（ペイロード URL）" -> h.url, "秘密（Secret）" -> h.secret)))

// ---------------------------------------------------------------- 削除

def deleteProject(s: State, props: Props): Unit =
  Dialog.prompt(s"プロジェクト「${props.name}」を消します（デプロイトークンも失効します）。環境が残っていると消せません。確かめるため、プロジェクトの名前を入れてください。", ok = "消す", danger = true, placeholder = props.name) { typed =>
    if (typed.trim != props.name) Toasts.show("名前が違うため、消しませんでした", error = true)
    else Toasts.report(Api.deleteProject(props.name)) { _ => Toasts.show(s"プロジェクト「${props.name}」を消しました"); Router.go("/") }
  }
</script>

<template>
  <div class="page narrow">
    <div class="row head">
      <RouterLink to="/" class="muted">環境</RouterLink><span class="muted">/</span>
      <h1 class="grow">{{ props.name }} <span class="muted small">{{ if (manage(s).v) "設定" else "" }}</span></h1>
      <RouterLink :to="Paths.deploys(props.name)" class="btn">デプロイ（ステージング・本番）</RouterLink>
    </div>

    <section class="panel">
      <h2>配布のしかた</h2>
      <p class="small">リポジトリに動かし方の記述 <code>.sbirds/deploy.yml</code> を置き、リポジトリの直下で sweka の <code>tools/preview.sh</code> を動かすと、
        <code>scripts/dist.sh</code> で作った配布物を送って、ブランチの名前の環境を作ります（プルリクエストの CI では <code>pr-&lt;番号&gt;</code>）。</p>
      <pre class="code">SWEKA_URL={{ origin }} SWEKA_TOKEN=&lt;デプロイトークン&gt; SWEKA_PROJECT={{ props.name }} preview.sh [環境の名前]</pre>
    </section>

    <section v-if="manage(s)" class="panel">
      <h2>リポジトリ</h2>
      <form class="row" @submit.prevent="saveRepo(s, props)">
        <input type="text" v-model="s.repo" placeholder="リポジトリ（例: ondeoma/skea。大文字小文字は区別しない）" maxlength="200" class="grow mono" aria-label="リポジトリ" spellcheck="false">
        <button type="submit" class="primary" :disabled="!repoDirty(s).v || !repoOk(s).v || s.saveRepo.busy.v">保存</button>
      </form>
      <p v-if="!repoOk(s).v" class="error small">&lt;名前空間&gt;/&lt;名前&gt; の形にしてください</p>
      <p class="muted small">Webhook の送り元のリポジトリを確かめます（空なら確かめません）。</p>
      <p v-if="s.saveRepo.failed" class="error">{{ s.saveRepo.errorMessage }}</p>
    </section>

    <section class="panel">
      <h2>管理者</h2>
      <p class="muted small">管理者は、環境を作る・入れ替える・消す、デプロイトークン・Webhook の秘密を扱えます。システム管理者は、すべてのプロジェクトの管理者として扱います。</p>
      <ul class="admins">
        <li v-for="u in s.admins" :key="u.id" class="row">
          <Avatar :user="Some(Fmt.person(u))" :size="22" /><span class="grow">{{ u.name }}</span>
          <button v-if="manage(s)" class="small" :disabled="s.admins.v.size <= 1" @click="removeAdmin(s, u)" :aria-label='s"${u.name} を外す"'>外す</button>
        </li>
      </ul>
      <div v-if="manage(s)" class="add">
        <UserPicker :search="UserSearch.search" :hint="UserSearch.hint" :onPick="p => UserSearch(p).foreach(addAdmin(s, _))" :exclude="exclude(s).v" placeholder="人を名前で探して加える" />
        <p v-if="s.saveAdmins.failed" class="error">{{ s.saveAdmins.errorMessage }}</p>
        <div class="row right">
          <span v-if="dirty(s)" class="warn small grow">保存していない変更があります</span>
          <button :disabled="!dirty(s).v" @click="s.admins := s.original.v">元に戻す</button>
          <button class="primary" :disabled="!dirty(s).v || s.admins.v.isEmpty" @click="saveAdmins(s, props)">管理者を保存</button>
        </div>
      </div>
    </section>

    <section v-if="manage(s)" class="panel">
      <h2>デプロイトークン</h2>
      <p class="muted small">CI から配布する・環境を消す・環境を開く（<code>X-Sweka-Token</code>）・リリースを作る・デプロイを依頼するためのトークンです（<code>Authorization: Bearer &lt;トークン&gt;</code>）。このプロジェクトの、選んだ範囲のことだけができます。
        プルリクエストの CI には「プレビュー」だけ（環境の名前の頭を <code>pr-</code> に絞ったもの）を置き、リリース・デプロイの範囲のトークンは main の CI だけに置いてください。fork からのプルリクエストには、どのトークンも渡さないでください。</p>
      <form class="token-form" @submit.prevent="createToken(s, props)">
        <div class="row">
          <input type="text" v-model="s.tokenName" placeholder="用途（例: プルリクエストの CI）" maxlength="100" class="grow" aria-label="トークンの用途">
          <button type="submit" class="primary" :disabled="s.tokenName.v.trim.isEmpty || tokenScopes(s).isEmpty || s.createToken.busy.v">発行</button>
        </div>
        <div class="row small scopes">
          <label><input type="checkbox" v-model="s.tokenPreview"> プレビュー（環境の配布・削除・入口）</label>
          <label><input type="checkbox" v-model="s.tokenRelease"> リリースを作る</label>
          <label><input type="checkbox" v-model="s.tokenDeploy"> デプロイを依頼・取り消す</label>
          <input v-if="s.tokenDeploy" type="text" v-model="s.tokenTargets" placeholder="配置先（空ならすべて。例: staging）" aria-label="デプロイできる配置先">
        </div>
        <label class="row small">環境の名前の頭 <input type="text" v-model="s.tokenPrefix" placeholder="空ならすべての環境" maxlength="29" aria-label="扱える環境の名前の頭"></label>
      </form>
      <p v-if="s.createToken.failed" class="error">{{ s.createToken.errorMessage }}</p>
      <OnceBox v-if="s.created.mapC(_.isDefined)" message="デプロイトークンを発行しました。" :rows="onceRows(s, props).v" note="CI のシークレット（SWEKA_TOKEN）に入れてください。" :onClose="_ => s.created := None" />
      <div class="table-wrap tokens">
        <table class="list">
          <thead><tr><th>用途</th><th>範囲</th><th class="hide-sp">トークン</th><th>最終使用</th><th></th></tr></thead>
          <tbody>
            <tr v-for="t in s.tokens" :key="t.id">
              <td>{{ t.name }}<div class="muted small">{{ t.createdBy.map(_.name).getOrElse("") }} ・ {{ Fmt.ago(t.createdAt) }}</div></td>
              <td class="small">{{ scopeLabel(t) }}</td>
              <td class="hide-sp"><code>{{ t.prefix }}…</code></td>
              <td class="small nowrap" :title='t.lastUsedAt.map(Fmt.dateTime).getOrElse("")'>{{ t.lastUsedAt.map(Fmt.ago).getOrElse("未使用") }}</td>
              <td class="actions"><button class="danger small" @click="revoke(s, props, t)">失効</button></td>
            </tr>
            <tr v-if="s.tokens.mapC(_.isEmpty)"><td colspan="5" class="muted">発行済みのデプロイトークンはありません</td></tr>
          </tbody>
        </table>
      </div>
    </section>

    <section v-if="manage(s)" class="panel">
      <h2>リポジトリの Webhook</h2>
      <p class="muted small">spiwakawaka・GitHub・Forgejo・Gitea のリポジトリの Webhook（イベント: プルリクエスト。GitHub の Content type は JSON・form のどちらでも可）に登録すると、プルリクエストを閉じたとき（マージを含む）に環境 <code>pr-&lt;番号&gt;</code> を消します。
        署名（X-Hub-Signature-256）を確かめるので、秘密も登録してください。</p>
      <p class="small">状態: <span :class='if (s.project.v.exists(_.hookSecretSet)) "badge ok" else "badge"'>{{ if (s.project.v.exists(_.hookSecretSet)) "秘密を設定済み" else "未設定" }}</span></p>
      <OnceBox v-if="s.hook.mapC(_.isDefined)" message="Webhook の秘密を作りました。" :rows="hookRows(s).v" note="リポジトリの設定 → Webhook に、この URL と秘密を登録してください。" :onClose="_ => s.hook := None" />
      <div class="row">
        <button class="primary" @click="regenerate(s, props)">{{ if (s.project.v.exists(_.hookSecretSet)) "秘密を作り直す" else "秘密を作る" }}</button>
        <button v-if="s.project.v.exists(_.hookSecretSet)" class="danger" @click="clearHook(s, props)">秘密を消す</button>
      </div>
    </section>

    <section v-if="manage(s)" class="panel">
      <div class="row"><h2 class="grow">監査ログ</h2><button class="small" @click="loadAudit(s, props)">読み直す</button></div>
      <AuditTable :rows="Audit.rows(s.audit.v)" :kinds="Audit.kinds" :loaded="s.auditLoaded.v" />
    </section>

    <section v-if="Store.isAdmin" class="panel danger-zone">
      <h2>プロジェクトを消す</h2>
      <p class="muted small">デプロイトークンも失効します。先に環境をすべて消してください。</p>
      <button class="danger" @click="deleteProject(s, props)">プロジェクト「{{ props.name }}」を消す</button>
    </section>
  </div>
</template>

<style scoped>
.head { gap: .5rem; flex-wrap: wrap; }
.admins { list-style: none; padding: 0; margin: .5rem 0; display: flex; flex-direction: column; gap: .3rem; }
.add { margin-top: .6rem; display: flex; flex-direction: column; gap: .6rem; }
.add p { margin: 0; }
.tokens { margin-top: 1rem; }
.token-form { display: flex; flex-direction: column; gap: .5rem; }
.scopes { flex-wrap: wrap; gap: .8rem; }
.actions { text-align: right; }
.warn { color: var(--warn); }
.danger-zone { border-color: var(--danger); }
.code { background: var(--code-bg); color: #e2e8f0; padding: .6rem .8rem; border-radius: 8px; overflow-x: auto; font-size: .82rem; }
</style>
