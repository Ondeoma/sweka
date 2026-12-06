package sweka.web

import io.github.ondeoma.scalactive.ScalactiveConfig
import io.github.ondeoma.scalactive.components.ComponentManager.*
import org.scalajs.dom

/**
 * 画面の入口.
 * `@main def main()` にすると生成される `main` クラスと `Main` が、大文字小文字を区別しないファイルシステム（macOS）で
 * 同じファイル名（main.sjsir / Main.sjsir）になり差分コンパイルが壊れるため、通常の main(args) にする.
 */
object Main {

  def main(args: Array[String]): Unit = {
    // CSRF 対策: 画面からの要求にだけ付くヘッダー（サーバーは、これが無い Cookie のセッションの更新を断る. Guards）
    sbirds.web.Fetch.extraHeaders = Map("X-Sweka" -> "1")
    ScalactiveConfig.titleTemplate = "%s | sweka"
    ScalactiveConfig.defaultTitle = Some("sweka")
    AppNames.init("sweka")
    Theme.apply()
    // skorimako のブラウザの観測（設定があるときだけ）、PWA（ホーム画面に追加・オフラインで開く）
    Observe.start()
    Pwa.register()
    App()(using dom.document.body, AddMethod.appendS(IdSelector("app"))).init()
  }

}
