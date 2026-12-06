<script lang="scala">
import sweka.web.*
import sweka.shared.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 環境の詳細: 状態・URL・版・失敗の理由と、アプリのログ（配布中は数秒ごとに読み直す）. 管理者は消せる
case class Props(project: String, env: String)

case class State(env: RV[Option[EnvDto]] = RV(None),
                 manage: RV[Boolean] = RV(false),
                 logs: RV[String] = RV(""),
                 lines: RV[String] = RV("200"),
                 logsLoaded: RV[Boolean] = RV(false),
                 timer: RV[Option[Int]] = RV(None))

def initState(props: Props) = State()

def mounted(s: State, props: Props): Unit = {
  pageTitle(s"${props.env}--${props.project}")
  load(s, props)
  Api.project(props.project).foreach(p => s.manage := p.canManage)
  s.timer := Some(org.scalajs.dom.window.setInterval(() => if (s.env.v.exists(_.status == EnvStatus.Deploying)) load(s, props), 5000))
}

def unmounted(s: State): Unit = s.timer.v.foreach(org.scalajs.dom.window.clearInterval)

def load(s: State, props: Props): Unit = {
  Toasts.report(Api.env(props.project, props.env))(e => s.env := Some(e))
  loadLogs(s, props)
}

def loadLogs(s: State, props: Props): Unit =
  Api.envLogs(props.project, props.env, s.lines.v.toIntOption.getOrElse(200)).onComplete { r =>
    s.logs := r.fold(e => s"ログを読めませんでした: ${e.getMessage}", _.logs); s.logsLoaded := true
  }

def remove(s: State, props: Props): Unit =
  Dialog.confirm(s"環境 ${props.env}--${props.project} を消しますか？アプリ・DB・バケットの中身もすべて消えます。", "消す") {
    Toasts.report(Api.deleteEnv(props.project, props.env)) { _ => Toasts.show(s"${props.env} を消しました"); Router.go("/") }
  }

/** この版をリリースにする（同じ中身があればそのリリース）. toTarget なら、続けて配置先を選んで依頼する. */
def release(s: State, props: Props, toTarget: Boolean): Unit =
  Toasts.report(Api.envRelease(props.project, props.env)) { r =>
    if (toTarget) RequestDeploy(props.project, r)
    else Toasts.show(s"r${r.number} にしました。デプロイの画面から配置先へ置けます")
  }

def field(s: State)(f: EnvDto => String) = s.env.mapC(_.map(f).getOrElse(""))
def failed(s: State) = s.env.mapC(_.exists(_.status == EnvStatus.Failed))
def ready(s: State) = s.env.mapC(_.exists(_.status == EnvStatus.Ready))
def extras(e: EnvDto): String = (List(e.main.map(m => s"起動: $m")) ++ List(Option.when(e.postgres)("PostgreSQL"), Option.when(e.s3)("S3"))).flatten.mkString("・")
</script>

<template>
  <div class="page">
    <div class="row head">
      <RouterLink to="/" class="muted">環境</RouterLink><span class="muted">/</span>
      <RouterLink :to="Paths.projectSettings(props.project)" class="muted">{{ props.project }}</RouterLink><span class="muted">/</span>
      <h1 class="grow mono">{{ props.env }}</h1>
      <a v-if="ready(s)" :href='field(s)(_.url).v' target="_blank" rel="noopener" class="btn primary">開く</a>
      <button v-if="s.manage.v && ready(s).v" @click="release(s, props, false)" title="この版の配布物をリリースにします（確かめたものと同じものを置けます）">この版をリリースにする</button>
      <button v-if="s.manage.v && ready(s).v" @click="release(s, props, true)">配置先へ</button>
      <button v-if="s.manage" class="danger" @click="remove(s, props)">消す</button>
    </div>
    <section v-if="s.env.mapC(_.isDefined)" class="panel">
      <div v-for="e in s.env.v.toList" :key="e.id">
        <dl class="info">
          <dt>状態</dt><dd><span :class="EnvState.badge(e.status)">{{ EnvState.label(e.status) }}</span></dd>
          <dt>URL</dt><dd><code class="copyable">{{ e.url }}</code> <button class="small" @click="Dom.copy(e.url)">コピー</button></dd>
          <dt>ブランチ</dt><dd>{{ e.ref.getOrElse("—") }}</dd>
          <dt>コミット</dt><dd><code>{{ e.sha.getOrElse("—") }}</code></dd>
          <dt>版</dt><dd><code>{{ e.version.getOrElse("—") }}</code></dd>
          <dt>中身</dt><dd>{{ extras(e) }}</dd>
          <dt>配布</dt><dd :title="e.deployedAt.map(Fmt.dateTime).getOrElse(&quot;&quot;)">{{ e.deployedAt.map(Fmt.ago).getOrElse("—") }}</dd>
          <dt>最後の利用</dt><dd>{{ e.lastAccessAt.map(Fmt.ago).getOrElse("—") }}</dd>
          <dt>作成</dt><dd>{{ Fmt.dateTime(e.createdAt) }}</dd>
        </dl>
        <p v-if="e.message.isDefined" :class='if (e.status == "failed") "error msg" else "muted msg"'>{{ e.message.getOrElse("") }}</p>
      </div>
      <p class="muted small">ログインしている人は、URL をそのまま開けます。CI・MCP のクライアントからは <code>X-Sweka-Token</code> ヘッダーに APIキーかデプロイトークンを付けて開きます。</p>
    </section>
    <section class="panel">
      <div class="row">
        <h2 class="grow">アプリのログ</h2>
        <select v-model="s.lines" aria-label="行数" @change="loadLogs(s, props)"><option value="200">200 行</option><option value="1000">1000 行</option><option value="5000">5000 行</option></select>
        <button class="small" @click="load(s, props)">読み直す</button>
      </div>
      <pre v-if="s.logs.mapC(_.nonEmpty)" class="logs">{{ s.logs }}</pre>
      <p v-if="s.logsLoaded.v && s.logs.v.isEmpty" class="muted small">ログはありません（アプリがまだ動いていないか、消えています）。</p>
    </section>
  </div>
</template>

<style scoped>
.head { gap: .5rem; flex-wrap: wrap; }
.info { display: grid; grid-template-columns: max-content 1fr; gap: .35rem 1rem; margin: 0; }
.info dt { color: var(--muted); }
.info dd { margin: 0; word-break: break-all; }
.msg { white-space: pre-wrap; margin-top: .8rem; }
.logs { max-height: 70vh; overflow: auto; background: var(--code-bg); color: #e2e8f0; padding: .8rem; border-radius: 8px; font-size: .8rem; white-space: pre-wrap; word-break: break-all; }
</style>
