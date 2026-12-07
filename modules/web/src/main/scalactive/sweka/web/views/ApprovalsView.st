<script lang="scala">
import sweka.web.*
import sweka.shared.*

import java.util.UUID
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// すべてのプロジェクトの承認待ち. 選んでまとめて承認する（承認できるものを、はじめから選んでおく）
case class State(items: RV[List[DeploymentDto]] = RV(Nil),
                 selected: RV[Set[UUID]] = RV(Set.empty),
                 loaded: RV[Boolean] = RV(false),
                 busy: RV[Boolean] = RV(false))

def initState() = State()

def mounted(s: State): Unit = { pageTitle("承認待ち"); load(s) }

def load(s: State): Unit =
  Toasts.report(Api.pendingDeployments()) { ds =>
    s.items := ds
    s.selected := ds.filter(_.canApprove).map(_.id).toSet
    s.loaded := true
  }

def approvable(s: State) = s.items.mapC(_.filter(_.canApprove))
def chosen(s: State) = computed(s.items.v.filter(d => d.canApprove && s.selected.v(d.id)))
def allChosen(s: State) = computed(approvable(s).v.nonEmpty && approvable(s).v.forall(d => s.selected.v(d.id)))

def toggle(s: State, d: DeploymentDto, on: Boolean): Unit = s.selected := (if (on) s.selected.v + d.id else s.selected.v - d.id)
def toggleAll(s: State, on: Boolean): Unit = s.selected := (if (on) approvable(s).v.map(_.id).toSet else Set.empty)

def approve(s: State): Unit = {
  val ds = chosen(s).v
  if (ds.nonEmpty && !s.busy.v) {
    val names = ds.map(d => s"${d.project} #${d.number}（${DeployLabel.release(d.release)} → ${d.target}）")
    val shown = names.take(15).mkString("\n") + (if (names.size > 15) s"\nほか ${names.size - 15} 件" else "")
    Dialog.confirm(s"次の ${ds.size} 件を承認しますか？承認すると、すぐに始まります。\n\n$shown", s"${ds.size} 件を承認する", danger = false) {
      s.busy := true
      Api.approveMany(ds.map(d => DeploymentRef(d.project, d.number))).onComplete { r =>
        s.busy := false
        r.fold(
          e => Toasts.show(e.getMessage, error = true),
          rs => {
            val ng = rs.filterNot(_.ok)
            if (ng.isEmpty) Toasts.show(s"${rs.size} 件を承認しました")
            else Toasts.show(s"${rs.size - ng.size} 件を承認しました。承認できなかったもの: " +
              ng.map(x => s"${x.project} #${x.number}（${x.message.getOrElse("")}）").mkString("、"), error = true)
          }
        )
        load(s)
      }
    }
  }
}
</script>

<template>
  <div class="page">
    <div class="row head">
      <h1 class="grow">承認待ち</h1>
      <button class="primary" :disabled="s.busy.v || chosen(s).v.isEmpty" @click="approve(s)">選んだ {{ chosen(s).mapC(_.size) }} 件を承認する</button>
    </div>
    <p class="muted small">すべてのプロジェクトの、承認を待っているデプロイです。承認できるもの（自分が管理者で、2 人の目の配置先なら自分が依頼していないもの）を、はじめから選んであります。</p>

    <section class="panel">
      <div class="table-wrap">
        <table class="list">
          <thead><tr>
            <th class="pick"><input type="checkbox" :checked="allChosen(s)" :disabled="approvable(s).mapC(_.isEmpty)" aria-label="承認できるものをすべて選ぶ" @change="toggleAll(s, Dom.checked(event))"></th>
            <th>プロジェクト</th><th>#</th><th>配置先</th><th>リリース</th><th class="hide-sp">依頼</th><th>時刻</th>
          </tr></thead>
          <tbody>
            <tr v-for="d in s.items" :key="d.id" :class='if (d.canApprove) "" else "muted"'>
              <td class="pick"><input v-if="d.canApprove" type="checkbox" :checked="s.selected.mapC(_(d.id))" :aria-label='s"${d.project} #${d.number} を選ぶ"' @change="toggle(s, d, Dom.checked(event))"></td>
              <td class="mono">{{ d.project }}</td>
              <td class="nowrap"><RouterLink :to="Paths.deployment(d.project, d.number)" class="num">#{{ d.number }}</RouterLink></td>
              <td class="mono">{{ d.target }}</td>
              <td class="mono small">{{ DeployLabel.release(d.release) }}<div v-if="d.note.isDefined" class="small muted">{{ d.note.getOrElse("") }}</div><div v-if="!d.canApprove" class="small">{{ d.approveHint.getOrElse("") }}</div></td>
              <td class="small hide-sp">{{ d.requestedBy }}</td>
              <td class="small nowrap" :title="Fmt.dateTime(d.createdAt)">{{ Fmt.ago(d.createdAt) }}</td>
            </tr>
            <tr v-if="s.loaded.v && s.items.v.isEmpty"><td colspan="7" class="muted">承認を待っているデプロイはありません。</td></tr>
          </tbody>
        </table>
      </div>
    </section>
    <p v-if="!s.loaded.v" class="muted">読み込み中…</p>
  </div>
</template>

<style scoped>
.pick { width: 2rem; text-align: center; }
.num { color: var(--accent); font-weight: 600; }
</style>
