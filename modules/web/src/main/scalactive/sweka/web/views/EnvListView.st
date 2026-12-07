<script lang="scala">
import sweka.web.*
import sweka.web.parts.*
import sweka.shared.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// プロジェクトと環境の一覧（プロジェクトごとにまとめる）. システム管理者はプロジェクトを作れる
case class State(projects: RV[List[ProjectDto]] = RV(Nil),
                 envs: RV[List[EnvDto]] = RV(Nil),
                 loaded: RV[Boolean] = RV(false),
                 q: RV[String] = RV(""),
                 status: RV[String] = RV(""),
                 creating: RV[Boolean] = RV(false),
                 name: RV[String] = RV(""),
                 repo: RV[String] = RV(""),
                 create: ActionState = useAction())

def initState() = State()

def mounted(s: State): Unit = { pageTitle("環境"); load(s) }

def load(s: State): Unit =
  Toasts.report(Api.projects().zip(Api.allEnvs())) { (ps, es) => s.projects := ps; s.envs := es; s.loaded := true }

/** 絞り込んだ環境をプロジェクトごとに（環境が無いプロジェクトも、名前で絞り込んでいなければ出す）. */
def groups(s: State) = computed {
  val q = s.q.v.trim.toLowerCase
  def hit(e: EnvDto) = (q.isEmpty || e.name.contains(q) || e.project.contains(q) || e.ref.exists(_.toLowerCase.contains(q))) &&
    (s.status.v.isEmpty || e.status == s.status.v)
  s.projects.v.map(p => p -> s.envs.v.filter(e => e.project == p.name && hit(e)).sortBy(_.name))
    .filter((p, es) => es.nonEmpty || ((q.isEmpty || p.name.contains(q)) && s.status.v.isEmpty))
}

def counts(s: State) = s.envs.mapC(es => EnvStatus.all.map(st => st -> es.count(_.status == st)))

def openCreate(s: State): Unit = { s.name := ""; s.repo := ""; s.create.error := None; s.creating := true }

def nameOk(s: State) = s.name.mapC(n => n.isEmpty || Rules.projectName(n))
def repoOk(s: State) = s.repo.mapC(r => Rules.repo(r.trim))

def create(s: State): Unit = if (Rules.projectName(s.name.v.trim) && !s.create.busy.v)
  s.create.run(Api.createProject(s.name.v.trim, s.repo.v.trim)).foreach { p =>
    s.creating := false
    Toasts.show(s"プロジェクト「${p.name}」を作りました。デプロイトークンを発行して、CI から配布してください")
    Router.go(Paths.projectSettings(p.name))
  }

/** 対応が要るもの: 承認待ちのデプロイと、失敗した環境. */
def failedEnvs(s: State) = s.envs.mapC(_.count(_.status == EnvStatus.Failed))
def pendingTotal(s: State) = s.projects.mapC(_.map(_.pending).sum)
def needsAction(s: State, p: ProjectDto) = computed(p.pending > 0 || s.envs.v.exists(e => e.project == p.name && e.status == EnvStatus.Failed))
def failedIn(s: State, p: ProjectDto) = s.envs.mapC(_.count(e => e.project == p.name && e.status == EnvStatus.Failed))

def sha(e: EnvDto): String = e.sha.map(_.take(8)).getOrElse("")
</script>

<template>
  <div class="page">
    <div class="row head">
      <h1 class="grow">環境</h1>
      <button v-if="Store.isAdmin" class="primary" @click="openCreate(s)">プロジェクトを作る</button>
    </div>
    <p class="muted small">ブランチ・プルリクエストごとの使い捨ての環境です。CI か <code>tools/preview.sh</code> で配布物を送ると作られ、プルリクエストを閉じるか、使われなくなると消えます。</p>

    <div v-if="pendingTotal(s).v > 0 || failedEnvs(s).v > 0" class="attention row">
      <b>対応が要るものがあります:</b>
      <span v-if="pendingTotal(s).v > 0" class="badge warn">承認待ちのデプロイ {{ pendingTotal(s) }} 件</span>
      <a v-if="failedEnvs(s).v > 0" href="#" class="badge danger" @click.prevent='s.status := EnvStatus.Failed'>失敗した環境 {{ failedEnvs(s) }} 件</a>
    </div>

    <div v-if="s.envs.mapC(_.nonEmpty)" class="row tools">
      <input type="search" v-model="s.q" placeholder="環境・プロジェクト・ブランチで絞り込み" class="grow" aria-label="環境・プロジェクト・ブランチで絞り込み" @keydown.esc='s.q := ""'>
      <select v-model="s.status" aria-label="状態で絞り込み">
        <option value="">すべての状態</option>
        <option v-for="c in counts(s)" :value="c._1">{{ EnvState.label(c._1) }}（{{ c._2 }}）</option>
      </select>
    </div>

    <section v-for="g in groups(s)" :key="g._1.id" :class='if (needsAction(s, g._1).v) "panel project action" else "panel project"'>
      <div class="row head-link clickable" :title='s"${g._1.name} のデプロイを開く"' @click="Router.go(Paths.deploys(g._1.name))">
        <h2 class="grow name">{{ g._1.name }} <span class="muted small">{{ g._1.repo }}</span>
          <span class="muted small count">{{ if (g._2.isEmpty) "環境なし" else s"${g._2.size} 件" }}</span>
          <span v-if="g._1.pending > 0" class="badge warn">承認待ち {{ g._1.pending }}</span>
          <span v-if="failedIn(s, g._1).v > 0" class="badge danger">失敗 {{ failedIn(s, g._1) }}</span></h2>
        <div class="split">
          <button type="button" class="small" @click.stop="Router.go(Paths.deploys(g._1.name))">デプロイ</button>
          <button type="button" class="small" @click.stop="Router.go(Paths.projectSettings(g._1.name))">{{ if (g._1.canManage) "設定" else "詳細" }}</button>
        </div>
      </div>
      <div v-if="g._2.nonEmpty" class="table-wrap">
        <table class="list">
          <thead><tr><th>環境</th><th>状態</th><th class="hide-sp">ブランチ・コミット</th><th>配布</th><th></th></tr></thead>
          <tbody>
            <tr v-for="e in g._2" :key="e.id">
              <td><RouterLink :to="Paths.env(e.project, e.name)" class="mono">{{ e.name }}</RouterLink></td>
              <td class="nowrap"><span :class="EnvState.badge(e.status)">{{ EnvState.label(e.status) }}</span></td>
              <td class="small hide-sp">{{ e.ref.getOrElse("") }} <code v-if="e.sha.isDefined">{{ sha(e) }}</code></td>
              <td class="small nowrap">{{ e.deployedAt.map(Fmt.ago).getOrElse("") }}</td>
              <td class="actions"><a v-if='e.status == "ready"' :href="e.url" target="_blank" rel="noopener" class="btn small">開く</a></td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
    <p v-if="!s.loaded.v" class="muted">読み込み中…</p>
    <div v-if="s.loaded.v && s.projects.v.isEmpty" class="empty start">
      <p><b>プロジェクトはまだありません。</b></p>
      <ol class="small">
        <li>システム管理者が「プロジェクトを作る」で、サービス（リポジトリ）ごとにプロジェクトを作ります（例: <code>skea</code>）。</li>
        <li>リポジトリに動かし方の記述 <code>.sbirds/deploy.yml</code> を置きます。</li>
        <li>プロジェクトの設定でデプロイトークンを発行し、CI か <code>tools/preview.sh</code> から配布します。</li>
      </ol>
    </div>

    <Modal v-if="s.creating" :onClose="_ => s.creating := false">
      <form @submit.prevent="create(s)">
        <h2>プロジェクトを作る</h2>
        <label class="field"><span>名前（英小文字・数字・ハイフン。環境の URL に使い、あとから変えられません）</span>
          <input type="text" v-model="s.name" placeholder="例: skea" maxlength="30" v-focus required class="mono" autocomplete="off" spellcheck="false">
        </label>
        <p v-if="!nameOk(s).v" class="error small">英小文字・数字・ハイフンで、先頭は英小文字にしてください（-- と末尾の - は使えません）</p>
        <label class="field"><span>spiwakawaka のリポジトリ（任意。Webhook のリポジトリを確かめます）</span>
          <input type="text" v-model="s.repo" placeholder="例: ondeoma/skea" maxlength="200" class="mono" autocomplete="off" spellcheck="false">
        </label>
        <p v-if="!repoOk(s).v" class="error small">&lt;名前空間&gt;/&lt;名前&gt; の形にしてください</p>
        <p class="muted small">作った人が、このプロジェクトの管理者になります。</p>
        <p v-if="s.create.failed" class="error">{{ s.create.errorMessage }}</p>
        <div class="row right">
          <button type="button" @click="s.creating := false">やめる</button>
          <button type="submit" class="primary" :disabled="s.name.v.trim.isEmpty || !nameOk(s).v || !repoOk(s).v || s.create.busy.v">作る</button>
        </div>
      </form>
    </Modal>
  </div>
</template>

<style scoped>
.head { gap: .6rem; flex-wrap: wrap; }
.tools { margin: .8rem 0 .3rem; gap: .6rem; flex-wrap: wrap; }
.project { margin: .5rem 0 0; padding: .5rem .8rem; }
.project h2 { margin: 0; font-size: 1rem; }
.project .count { margin: 0 .4rem; }
.project h2 .badge { margin-left: .3rem; vertical-align: middle; }
.head-link { cursor: pointer; margin: -.5rem -.8rem; padding: .5rem .8rem; border-radius: 10px; }
.head-link:hover { background: var(--hover); }
.project .table-wrap { margin-top: .9rem; }
.split { display: inline-flex; }
.split button { border-radius: 0; }
.split button:first-child { border-radius: 7px 0 0 7px; }
.split button:last-child { border-radius: 0 7px 7px 0; margin-left: -1px; }
.project.action { border-color: var(--warn); }
.attention { margin: .8rem 0 0; padding: .5rem .8rem; border: 1px solid var(--warn); border-radius: 10px; gap: .5rem; font-size: .9rem; }
.attention a.badge { text-decoration: none; }
.project table.list td, .project table.list th { padding-top: .3rem; padding-bottom: .3rem; }
.name { word-break: break-all; }
.actions { text-align: right; }
.start { text-align: left; max-width: 640px; margin: 2rem auto; }
.start li { margin: .3rem 0; }
@media (max-width: 720px) { .tools input[type=search] { flex: 1 1 100%; } }
</style>
