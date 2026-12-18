<script lang="scala">
import io.github.ondeoma.scalactive.components.routes.RouterComponent
import org.scalajs.dom
import sweka.web.parts.*
import sweka.web.views.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.util.{Failure, Success}

// 画面全体の枠: 上のヘッダー（環境の一覧・メニュー）と、ルートごとの画面
case class State(ready: RV[Boolean] = RV(false), menu: RV[Boolean] = RV(false))

def initState() = State()

val routes: PathPatternRoutes = List(
  ("/", _ => EnvListView()),
  ("/login", _ => LoginView()),
  ("/p/:name/e/:env", r => EnvView(project = r.pathname.groups("name"), env = r.pathname.groups("env"))),
  ("/p/:name/settings", r => ProjectSettingsView(name = r.pathname.groups("name"))),
  ("/p/:name/deploy", r => DeployView(name = r.pathname.groups("name"))),
  ("/p/:name/deploy/:n", r => DeploymentView(project = r.pathname.groups("name"), number = r.pathname.groups("n").toIntOption.getOrElse(0))),
  ("/approvals", _ => ApprovalsView()),
  ("/settings", _ => MySettingsView()),
  ("/admin", _ => AdminView()),
)

def mounted(s: State): Unit = {
  Fallback.install(routes)
  Api.clientConfig().foreach(c => Store.config := Some(c))
  if (dom.window.location.pathname.startsWith("/login")) s.ready := true
  else Api.me().onComplete {
    case Success(me) =>
      Store.me := Some(me)
      AppNames.set(me.appNames)
      Observe.setUser(me.id.toString)
      s.ready := true
    case Failure(_) => ()
  }
}

def logout(): Unit = Api.logout().onComplete(r => dom.window.location.href = r.getOrElse("/"))

def userName = Store.me.mapC(_.map(_.name).getOrElse(""))
def meBrief = Store.me.mapC(_.map(m => Person(m.id.toString, m.name, m.avatarUrl)))
def showHeader = Store.me.mapC(_.isDefined)
</script>

<template>
  <div class="shell">
    <header v-if="showHeader" class="top">
      <RouterLink to="/" class="brand"><img :src='AppNames.logo("/logo.svg").v' alt="" height="28" class="brand-logo"><span>{{ AppNames.self }}</span></RouterLink>
      <RouterLink to="/" class="nav hide-sp">環境</RouterLink>
      <span class="grow"></span>
      <AppSwitcher />
      <div class="me">
        <button class="ghost me-btn" @click="s.menu := !s.menu.v"><Avatar :user="meBrief.v" :size="26" /><span class="hide-sp">{{ userName }}</span> ▾</button>
        <div v-if="s.menu" class="menu-bg" @click="s.menu := false"></div>
        <div v-if="s.menu" class="menu" @click="s.menu := false">
          <RouterLink to="/settings">個人設定・APIキー</RouterLink>
          <RouterLink v-if="Store.isAdmin" to="/admin">管理</RouterLink>
          <AccountSwitcher />
          <a href="#" @click.prevent="logout()">ログアウト</a>
        </div>
      </div>
    </header>
    <main class="content">
      <RouterComponent v-if="s.ready" :routes="routes" :reloadOnQueryChange="false" />
    </main>
  </div>
  <DialogHost />
  <ToastHost />
</template>

<style scoped>
.shell { min-height: 100vh; min-height: 100dvh; display: flex; flex-direction: column; }
.content { flex: 1; min-width: 0; }
.top { height: var(--header); flex: none; display: flex; align-items: center; gap: .8rem; padding: 0 1rem; background: var(--bg);
  border-bottom: 1px solid var(--line); position: sticky; top: 0; z-index: 100; }
.me { position: relative; }
.menu { position: absolute; right: 0; top: 2.4rem; background: var(--bg); border: 1px solid var(--line); border-radius: 9px; box-shadow: var(--shadow);
  min-width: 230px; padding: .3rem; display: flex; flex-direction: column; z-index: 200; }
.menu-bg { position: fixed; inset: 0; z-index: 199; }
@media (max-width: 720px) { .top { padding: 0 .6rem; gap: .4rem; } }
</style>
