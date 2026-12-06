<script lang="scala">
import sweka.web.*
import sweka.shared.*
import org.scalajs.dom

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// デプロイの詳細: 状態・承認・ノードごとの進み具合. 承認待ちならプロジェクトの管理者が承認できる（画面からだけ）. 終わるまで数秒ごとに読み直す
case class Props(project: String, number: Int)

case class State(d: RV[Option[DeploymentDto]] = RV(None),
                 manage: RV[Boolean] = RV(false),
                 busy: RV[Boolean] = RV(false),
                 timer: RV[Option[Int]] = RV(None))

def initState(props: Props) = State()

def mounted(s: State, props: Props): Unit = {
  pageTitle(s"${props.project} #${props.number}")
  Api.project(props.project).foreach(p => s.manage := p.canManage)
  load(s, props)
  s.timer := Some(dom.window.setInterval(() => if (s.d.v.exists(d => !DeployState.finished(d.status))) load(s, props), 3000))
}

def unmounted(s: State): Unit = s.timer.v.foreach(dom.window.clearInterval)

def load(s: State, props: Props): Unit = Toasts.report(Api.deployment(props.project, props.number))(d => s.d := Some(d))

def approve(s: State, props: Props, d: DeploymentDto): Unit =
  Dialog.confirm(s"#${d.number}（${DeployLabel.release(d.release)} を ${d.target} へ）を承認しますか？承認するとすぐに始まります。", "承認する", danger = false) {
    s.busy := true
    Api.approve(props.project, props.number).onComplete { r =>
      s.busy := false
      r.fold(e => Toasts.show(e.getMessage, error = true), x => { s.d := Some(x); Toasts.show(s"#${x.number} を承認しました") })
    }
  }

def cancel(s: State, props: Props, d: DeploymentDto): Unit =
  Dialog.confirm(
    if (d.status == DeployState.Running) s"#${d.number} を取り消しますか？いま置いているノードは止められません（残りのノードを飛ばします）。"
    else s"#${d.number} を取り消しますか？",
    "取り消す"
  ) {
    Toasts.report(Api.cancelDeploy(props.project, props.number)) { x => s.d := Some(x); Toasts.show(s"#${x.number} を取り消しました") }
  }

def active(d: DeploymentDto): Boolean = !DeployState.finished(d.status)
def time(t: Option[Timestamp]): String = t.map(Fmt.dateTime).getOrElse("—")
</script>

<template>
  <div class="page narrow">
    <div class="row head">
      <RouterLink to="/" class="muted">環境</RouterLink><span class="muted">/</span>
      <RouterLink :to="Paths.deploys(props.project)" class="muted">{{ props.project }} のデプロイ</RouterLink><span class="muted">/</span>
      <h1 class="grow">#{{ props.number }}</h1>
    </div>
    <div v-for="d in s.d.v.toList" :key="d.id">
      <section class="panel">
        <div class="row">
          <h2 class="grow"><span class="mono">{{ DeployLabel.release(d.release) }}</span> → <span class="mono">{{ d.target }}</span></h2>
          <span :class="DeployLabel.badge(d.status)">{{ DeployLabel.state(d.status) }}</span>
        </div>
        <div v-if='d.status == "pending"' class="approval">
          <p v-if="d.canApprove" class="small">承認すると、ノードへ 1 台ずつ置き始めます。</p>
          <p v-if="!d.canApprove" class="muted small">{{ d.approveHint.getOrElse("承認を待っています") }}</p>
          <div class="row right">
            <button v-if="d.canApprove" class="primary" :disabled="s.busy.v" @click="approve(s, props, d)">承認する</button>
          </div>
        </div>
        <dl class="info">
          <dt>依頼</dt><dd>{{ d.requestedBy }} <span class="muted small">（{{ Fmt.via(d.requestedVia) }}・{{ Fmt.dateTime(d.createdAt) }}）</span></dd>
          <dt>承認</dt><dd>{{ if (!d.needsApproval) "不要" else d.approvedBy.map(a => a + "（" + time(d.approvedAt) + "）").getOrElse("まだ") }}</dd>
          <dt>開始</dt><dd>{{ time(d.startedAt) }}</dd>
          <dt>終了</dt><dd>{{ time(d.finishedAt) }}</dd>
          <dt v-if="d.cancelledBy.isDefined">取り消し</dt><dd v-if="d.cancelledBy.isDefined">{{ d.cancelledBy.getOrElse("") }}</dd>
          <dt v-if="d.note.isDefined">メモ</dt><dd v-if="d.note.isDefined">{{ d.note.getOrElse("") }}</dd>
        </dl>
        <p v-if="d.message.isDefined" :class='if (Set("failed", "rolled_back")(d.status)) "error msg" else "muted msg"'>{{ d.message.getOrElse("") }}</p>
        <div v-if="s.manage.v && active(d)" class="row right">
          <button class="danger" @click="cancel(s, props, d)">取り消す</button>
        </div>
      </section>
      <section class="panel">
        <h2>ノードごとの進み具合</h2>
        <p class="muted small">名前の順に 1 台ずつ置きます。失敗したら残りを飛ばし、置き終えたノードを逆の順に前の版へ戻します。</p>
        <div class="table-wrap">
          <table class="list">
            <thead><tr><th>順</th><th>ノード</th><th>状態</th><th class="hide-sp">開始</th><th class="hide-sp">終了</th></tr></thead>
            <tbody>
              <tr v-for="x in d.steps" :key="x.node">
                <td>{{ x.position }}</td>
                <td class="mono">{{ x.node }}<div v-if="x.message.isDefined" class="error small">{{ x.message.getOrElse("") }}</div></td>
                <td class="nowrap"><span :class="DeployLabel.stepBadge(x.status)">{{ DeployLabel.step(x.status) }}</span></td>
                <td class="small hide-sp">{{ time(x.startedAt) }}</td>
                <td class="small hide-sp">{{ time(x.finishedAt) }}</td>
              </tr>
              <tr v-if="d.steps.isEmpty"><td colspan="5" class="muted">{{ if (active(d)) "始まるとノードごとの進み具合が出ます。" else "ノードには置いていません。" }}</td></tr>
            </tbody>
          </table>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.head { gap: .5rem; flex-wrap: wrap; }
h2 { margin: 0; }
.approval { margin: .8rem 0; padding: .8rem; border: 1px solid var(--warn); border-radius: 8px; }
.approval p { margin: 0 0 .4rem; }
.info { display: grid; grid-template-columns: max-content 1fr; gap: .35rem 1rem; margin: .8rem 0 0; }
.info dt { color: var(--muted); }
.info dd { margin: 0; word-break: break-all; }
.msg { white-space: pre-wrap; margin-top: .8rem; }
.right { justify-content: flex-end; gap: .5rem; margin-top: .6rem; }
</style>
