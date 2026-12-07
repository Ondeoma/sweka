<script lang="scala">
import sweka.web.*
import sweka.web.parts.*
import sweka.shared.*
import org.scalajs.dom

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// デプロイの窓口: デプロイの履歴・リリース・配置先（ノードと agent）. 承認・取り消しはデプロイの詳細で行う
case class Props(name: String)

case class State(tab: RV[String] = RV("deploys"),
                 manage: RV[Boolean] = RV(false),
                 deployments: RV[List[DeploymentDto]] = RV(Nil),
                 releases: RV[List[ReleaseDto]] = RV(Nil),
                 targets: RV[List[TargetDto]] = RV(Nil),
                 loaded: RV[Boolean] = RV(false),
                 created: RV[Option[(String, NodeTokenDto)]] = RV(None),
                 timer: RV[Option[Int]] = RV(None))

def initState(props: Props) = State()

def mounted(s: State, props: Props): Unit = {
  pageTitle(s"${props.name} のデプロイ")
  Api.project(props.name).foreach(p => s.manage := p.canManage)
  load(s, props)
  LeaveGuard.install(() => s.created.v.isDefined, "まだ控えていない agent のトークンがあります。捨てて移りますか？")
  // 終わっていないデプロイがあれば、数秒ごとに読み直す
  s.timer := Some(dom.window.setInterval(() => if (s.deployments.v.exists(d => !DeployState.finished(d.status))) load(s, props), 5000))
}

def unmounted(s: State): Unit = s.timer.v.foreach(dom.window.clearInterval)

def load(s: State, props: Props): Unit =
  Toasts.report(Api.deployments(props.name).zip(Api.releases(props.name)).zip(Api.targets(props.name))) { case ((ds, rs), ts) =>
    s.deployments := ds; s.releases := rs; s.targets := ts; s.loaded := true
  }

def pending(s: State) = s.deployments.mapC(_.count(_.status == DeployState.Pending))
def tabClass(s: State, t: String) = s.tab.mapC(x => if (x == t) "tab active" else "tab")

// ---------------------------------------------------------------- 配置先

def createTarget(s: State, props: Props): Unit =
  Dialog.prompt("配置先の名前（英小文字・数字・ハイフン。例: staging・production）。production は承認が要る設定で作ります。", ok = "作る", placeholder = "staging") { n =>
    if (!Rules.targetName(n.trim)) Toasts.show("英小文字・数字・ハイフンで、先頭は英小文字にしてください", error = true)
    else Toasts.report(Api.createTarget(props.name, SaveTargetReq(name = Some(n.trim)))) { t => Toasts.show(s"配置先「${t.name}」を作りました"); load(s, props) }
  }

def update(s: State, props: Props, t: TargetDto, r: SaveTargetReq): Unit =
  Toasts.report(Api.updateTarget(props.name, t.name, r)) { _ => Toasts.show(s"「${t.name}」を変えました"); load(s, props) }

def setHook(s: State, props: Props, t: TargetDto): Unit =
  Dialog.prompt("stui の受信 Webhook の URL（…/hooks/<トークン>）。空にすると通知しません。", placeholder = "https://stui.example.com/hooks/…", ok = "保存") { u =>
    update(s, props, t, SaveTargetReq(stuiHook = Some(u.trim)))
  }

def deleteTarget(s: State, props: Props, t: TargetDto): Unit =
  Dialog.confirm(s"配置先「${t.name}」を消しますか？ノードと、デプロイの記録も消えます（配置先の機械の中身はそのままです）。", "消す") {
    Toasts.report(Api.deleteTarget(props.name, t.name)) { _ => Toasts.show(s"「${t.name}」を消しました"); load(s, props) }
  }

def addNode(s: State, props: Props, t: TargetDto): Unit =
  Dialog.prompt(s"「${t.name}」に足すノードの名前（英小文字・数字・ハイフン。入れ替えは名前の順に 1 台ずつ）", ok = "足す", placeholder = "app1") { n =>
    Toasts.report(Api.createNode(props.name, t.name, n.trim)) { r => s.created := Some(t.name -> r); load(s, props) }
  }

def regenerate(s: State, props: Props, t: TargetDto, n: NodeDto): Unit =
  Dialog.confirm(s"ノード「${n.name}」の agent のトークンを作り直しますか？いまのトークンは使えなくなります。", "作り直す") {
    Toasts.report(Api.nodeToken(props.name, t.name, n.name)) { r => s.created := Some(t.name -> r); load(s, props) }
  }

def deleteNode(s: State, props: Props, t: TargetDto, n: NodeDto): Unit =
  Dialog.confirm(s"ノード「${n.name}」を外しますか？その機械の agent は使えなくなります。", "外す") {
    Toasts.report(Api.deleteNode(props.name, t.name, n.name)) { _ => Toasts.show(s"「${n.name}」を外しました"); load(s, props) }
  }

def origin: String = dom.window.location.origin

def createdRows(s: State, props: Props) = s.created.mapC(_.fold(List.empty[(String, String)]) { (t, r) =>
  List(
    s"「$t」のノード「${r.node.name}」の agent のトークン（SWEKA_AGENT_TOKEN）" -> r.token,
    "agent の設定（環境変数の例）" ->
      s"SWEKA_URL=$origin SWEKA_AGENT_TOKEN=${r.token} APP_DIR=/srv/${props.name} RESTART_CMD='sudo systemctl restart ${props.name}' dist-agent/sweka-agent"
  )
})

def nodeSeen(n: NodeDto): String = n.lastSeenAt.map(Fmt.ago).getOrElse("まだ見えていません")
def nodeVersion(n: NodeDto): String = n.current.map(DeployLabel.release).orElse(n.currentLabel).getOrElse("—")
def current(t: TargetDto): String = t.current.map(DeployLabel.release).getOrElse("まだありません")
</script>

<template>
  <div class="page">
    <div class="row head">
      <RouterLink to="/" class="muted">環境</RouterLink><span class="muted">/</span>
      <RouterLink :to="Paths.projectSettings(props.name)" class="muted">{{ props.name }}</RouterLink><span class="muted">/</span>
      <h1 class="grow">デプロイ</h1>
    </div>
    <p class="muted small">プレビューで確かめた配布物を「リリース」にして、ステージング・本番などの「配置先」へ置きます。配置先の機械では agent が置くべき版を取りに来て、1 台ずつ入れ替えます（失敗したら前の版に戻します）。
      承認が要る配置先は、プロジェクトの管理者が画面で承認するまで動きません。</p>

    <div class="tabs" role="tablist">
      <button :class='tabClass(s, "deploys").v' role="tab" @click='s.tab := "deploys"'>デプロイ <span v-if="pending(s).v > 0" class="badge warn">承認待ち {{ pending(s) }}</span></button>
      <button :class='tabClass(s, "releases").v' role="tab" @click='s.tab := "releases"'>リリース</button>
      <button :class='tabClass(s, "targets").v' role="tab" @click='s.tab := "targets"'>配置先</button>
    </div>

    <section v-if='s.tab.mapC(_ == "deploys")' class="panel">
      <p v-if="pending(s).v > 0" class="small">承認待ちが {{ pending(s) }} 件あります。<RouterLink :to="Paths.approvals">ほかのプロジェクトの分とまとめて承認する</RouterLink></p>
      <div class="table-wrap">
        <table class="list">
          <thead><tr><th>#</th><th>配置先</th><th>リリース</th><th>状態</th><th class="hide-sp">依頼</th><th>時刻</th></tr></thead>
          <tbody>
            <tr v-for="d in s.deployments" :key="d.id" class="clickable" :title='s"#${d.number} の詳細を開く"' @click="Router.go(Paths.deployment(d.project, d.number))">
              <td class="num">#{{ d.number }}</td>
              <td class="mono">{{ d.target }}</td>
              <td class="mono small">{{ DeployLabel.release(d.release) }}</td>
              <td class="nowrap"><span :class="DeployLabel.badge(d.status)">{{ DeployLabel.state(d.status) }}</span></td>
              <td class="small hide-sp">{{ d.requestedBy }}</td>
              <td class="small nowrap" :title="Fmt.dateTime(d.createdAt)">{{ Fmt.ago(d.createdAt) }}</td>
            </tr>
            <tr v-if="s.loaded.v && s.deployments.v.isEmpty"><td colspan="6" class="muted">デプロイはまだありません。「リリース」から配置先へ置くか、CI から <code>tools/release.sh</code> で依頼します。</td></tr>
          </tbody>
        </table>
      </div>
    </section>

    <section v-if='s.tab.mapC(_ == "releases")' class="panel">
      <p class="muted small">リリースは、プレビュー環境の「この版をリリースにする」か、CI の <code>tools/release.sh</code>（<code>PUT /api/projects/{{ props.name }}/releases</code>）で作ります。同じ中身は同じリリースになります。</p>
      <div class="table-wrap">
        <table class="list">
          <thead><tr><th>リリース</th><th class="hide-sp">ブランチ・コミット</th><th class="hide-sp">元の環境</th><th>作った人</th><th>時刻</th><th></th></tr></thead>
          <tbody>
            <tr v-for="r in s.releases" :key="r.id">
              <td class="mono">r{{ r.number }} <span v-if="r.purged" class="badge">片付け済み</span></td>
              <td class="small hide-sp">{{ r.ref.getOrElse("") }} <code v-if="r.sha.isDefined">{{ r.sha.getOrElse("").take(8) }}</code></td>
              <td class="small hide-sp mono">{{ r.sourceEnv.getOrElse("—") }}</td>
              <td class="small">{{ r.createdBy }}</td>
              <td class="small nowrap" :title="Fmt.dateTime(r.createdAt)">{{ Fmt.ago(r.createdAt) }}</td>
              <td class="actions"><button v-if="s.manage.v && !r.purged" class="small primary" @click="RequestDeploy(props.name, r)">配置先へ</button></td>
            </tr>
            <tr v-if="s.loaded.v && s.releases.v.isEmpty"><td colspan="6" class="muted">リリースはまだありません。</td></tr>
          </tbody>
        </table>
      </div>
    </section>

    <div v-if='s.tab.mapC(_ == "targets")'>
      <div class="row right"><button v-if="s.manage" class="primary" @click="createTarget(s, props)">配置先を作る</button></div>
      <OnceBox v-if="s.created.mapC(_.isDefined)" message="agent のトークンを発行しました。" :rows="createdRows(s, props).v" note="配置先の機械の agent に設定してください（scripts/dist-agent.sh で配布物を作ります）。" :onClose="_ => s.created := None" />
      <section v-for="t in s.targets" :key="t.id" class="panel target">
        <div class="row">
          <h2 class="grow mono">{{ t.name }}</h2>
          <span :class='if (t.requiresApproval) "badge warn" else "badge"'>{{ if (t.requiresApproval) "承認が要る" else "承認なし" }}</span>
          <span v-if="t.requiresApproval && t.twoPerson" class="badge warn">2 人の目</span>
        </div>
        <p class="small">いまの版: <b class="mono">{{ current(t) }}</b></p>
        <div v-if="s.manage" class="row settings small">
          <label><input type="checkbox" :checked="t.requiresApproval" @change="update(s, props, t, SaveTargetReq(requiresApproval = Some(!t.requiresApproval)))"> 承認が要る</label>
          <label><input type="checkbox" :checked="t.twoPerson" :disabled="!t.requiresApproval" @change="update(s, props, t, SaveTargetReq(twoPerson = Some(!t.twoPerson)))"> 依頼した人以外の承認を求める（2 人の目）</label>
          <span class="grow"></span>
          <span class="muted">stui への通知: {{ t.stuiHook.getOrElse("なし") }}</span>
          <button class="small" @click="setHook(s, props, t)">通知先</button>
        </div>
        <div class="table-wrap">
          <table class="list">
            <thead><tr><th>ノード</th><th>いまの版</th><th>最後に見えた</th><th class="hide-sp">agent</th><th></th></tr></thead>
            <tbody>
              <tr v-for="n in t.nodes" :key="n.id">
                <td class="mono">{{ n.name }}</td>
                <td class="mono small">{{ nodeVersion(n) }}</td>
                <td class="small nowrap"><span :class='if (DeployLabel.stale(n)) "badge danger" else "badge ok"'>{{ nodeSeen(n) }}</span></td>
                <td class="small hide-sp">{{ n.agentVersion.getOrElse("—") }} <code v-if="n.tokenPrefix.isDefined">{{ n.tokenPrefix.getOrElse("") }}…</code></td>
                <td class="actions nowrap">
                  <button v-if="s.manage" class="small" @click="regenerate(s, props, t, n)">トークン</button>
                  <button v-if="s.manage" class="small danger" @click="deleteNode(s, props, t, n)">外す</button>
                </td>
              </tr>
              <tr v-if="t.nodes.isEmpty"><td colspan="5" class="muted">ノードがありません。ノードを足して、その機械で agent を動かしてください。</td></tr>
            </tbody>
          </table>
        </div>
        <div v-if="s.manage" class="row right">
          <button class="small danger" @click="deleteTarget(s, props, t)">配置先を消す</button>
          <button class="small primary" @click="addNode(s, props, t)">ノードを足す</button>
        </div>
      </section>
      <p v-if="s.loaded.v && s.targets.v.isEmpty" class="muted">配置先はまだありません。{{ if (s.manage.v) "「配置先を作る」で staging・production などを作ります。" else "" }}</p>
    </div>
  </div>
</template>

<style scoped>
.num { color: var(--accent); font-weight: 600; white-space: nowrap; }
.head { gap: .5rem; flex-wrap: wrap; }
.tabs { display: flex; gap: .3rem; margin: 1rem 0 .6rem; border-bottom: 1px solid var(--line); flex-wrap: wrap; }
.tab { border: none; background: none; border-bottom: 2px solid transparent; border-radius: 0; padding: .5rem .8rem; }
.tab.active { border-bottom-color: var(--accent, #2563eb); font-weight: 600; }
.target { margin-top: 1rem; }
.target h2 { margin: 0; }
.settings { gap: .8rem; flex-wrap: wrap; margin: .4rem 0 .8rem; }
.actions { text-align: right; }
.right { justify-content: flex-end; gap: .5rem; margin-top: .6rem; }
</style>
