<script lang="scala">
import sweka.web.*

// 一度だけ見せる値（発行した直後のアクセストークン・APIキー）. rows は（説明, 写す文字列）. 閉じると二度と見られない
case class Props(message: String, rows: List[(String, String)], onClose: Unit => Unit, note: String = "")

def close(props: Props): Unit =
  Dialog.confirm("閉じると、この値は二度と表示できません。保存しましたか？", "閉じる", danger = false)(props.onClose(()))
</script>

<template>
  <div class="once" role="status">
    <p><b>{{ props.message }}</b>この画面を離れると二度と表示できません。</p>
    <div v-for="r in props.rows" :key="r._1">
      <p class="small">{{ r._1 }}</p>
      <div class="row"><code class="grow copyable">{{ r._2 }}</code><button class="small" @click="Dom.copy(r._2)">コピー</button></div>
    </div>
    <p v-if="props.note.nonEmpty" class="muted small">{{ props.note }}</p>
    <button class="small" @click="close(props)">保存したので閉じる</button>
  </div>
</template>
