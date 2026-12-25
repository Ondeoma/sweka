<script lang="scala">
import sweka.web.*
import sweka.web.parts.*

// 個人設定: プロフィール・画面の色・APIキー
case class State()

def initState() = State()

def mounted(s: State): Unit = pageTitle("個人設定")

def meBrief = Store.me.mapC(_.map(m => Person(m.id.toString, m.name, m.avatarUrl)))
def myName = Store.me.mapC(_.map(_.name).getOrElse(""))
def myEmail = Store.me.mapC(_.flatMap(_.email).getOrElse(""))
def mcpUrl: String = s"${org.scalajs.dom.window.location.origin}/mcp"
</script>

<template>
  <div class="page narrow">
    <h1>個人設定</h1>
    <section class="panel">
      <h2>プロフィール</h2>
      <div class="row avatar-row">
        <Avatar :user="meBrief.v" :size="64" />
        <div>
          <div><b>{{ myName }}</b> <span v-if="Store.isAdmin" class="badge">システム管理者</span></div>
          <div class="muted small">{{ myEmail }}</div>
        </div>
      </div>
      <p class="muted small">名前とアイコンは、ログインに使うサービス（{{ AppNames.of("sruru") }}）で登録したものです。{{ AppNames.of("sruru") }} で変えると、次にログインしたときに反映されます（アイコンを外したときも同じです）。</p>
    </section>

    <section class="panel">
      <h2>画面の表示</h2>
      <div class="field"><span>画面の色（この端末に記憶します）</span>
        <div class="chips">
          <button v-for="o in Theme.options" :class='Theme.current.mapC(c => if (c == o._1) "chip active" else "chip")' @click="Theme.set(o._1)">{{ o._2 }}</button>
        </div>
      </div>
      <TimeSettings />
    </section>

    <section class="panel">
      <h2>APIキー（REST API）</h2>
      <p class="muted small">プログラムから、あなたの代わりに {{ AppNames.self }} の REST API を使うためのキーです。<code>Authorization: Bearer &lt;キー&gt;</code> で送ります。
        権限は「あなたの権限」と「キーのスコープ」の両方を満たす範囲です。環境の URL を開くときは <code>X-Sweka-Token: &lt;キー&gt;</code> を付けます。
        MCP のクライアント（Claude Code など）からは <code>{{ mcpUrl }}</code> で使えます。</p>
      <p class="small"><b>CI には、APIキーではなく、プロジェクトの設定で発行する「デプロイトークン」を使ってください</b>（1 つのプロジェクトの配布・削除だけに絞れ、人が抜けても困りません）。</p>
      <ApiKeys base="/api/me/api-keys" owner="あなた" :scopes="KeyScopes.all" :samples="KeyScopes.samples" />
    </section>
  </div>
</template>

<style scoped>
.avatar-row { margin-bottom: .8rem; gap: 1rem; }
</style>
