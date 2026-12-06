package sweka.agent

import java.nio.file.Path
import scala.concurrent.duration.*

/**
 * agent の設定（環境変数）.
 *  - SWEKA_URL: sweka の URL（必須. https. http は localhost だけ）
 *  - SWEKA_AGENT_TOKEN: このノードの agent のトークン（必須. sweka の画面で配置先にノードを足すと出る）
 *  - APP_DIR: アプリを置く場所（必須. releases/<リリース> に展開し、current をそこへのリンクにする）
 *  - RESTART_CMD: 入れ替えたあとに動かすコマンド（必須. sh -c で動かす. 例: sudo systemctl restart skea）
 *  - HEALTH_URL: 準備ができたかを確かめる URL（省くと deploy.yml の port と health から http://127.0.0.1:<port><health>）
 *  - POLL_INTERVAL（秒. 既定 15）・HEALTH_TIMEOUT（秒. 既定 180）・RESTART_TIMEOUT（秒. 既定 300）
 *  - KEEP_RELEASES: 残す版の数（既定 3. 今の版と前の版はいつも残す）
 *  - MAX_DIST_MB: 展開する配布物の上限（既定 512）
 * 本番の秘密（アプリの環境変数のファイルなど）は agent も sweka も扱わない. 配置先の機械の既存の設定のまま使う.
 */
final case class AgentConfig(swekaUrl: String,
                             token: String,
                             appDir: Path,
                             restartCmd: String,
                             healthUrl: Option[String],
                             interval: FiniteDuration = 15.seconds,
                             healthTimeout: FiniteDuration = 180.seconds,
                             restartTimeout: FiniteDuration = 300.seconds,
                             keep: Int = 3,
                             maxBytes: Long = 512L * 1024 * 1024)

object AgentConfig {

  def fromEnv(env: Map[String, String] = sys.env): Either[String, AgentConfig] = {
    def opt(k: String) = env.get(k).map(_.trim).filter(_.nonEmpty)
    def req(k: String, what: String) = opt(k).toRight(s"$k（$what）を設定してください")
    def secs(k: String, d: FiniteDuration): Either[String, FiniteDuration] =
      opt(k).fold(Right(d))(v => v.toIntOption.filter(_ > 0).map(_.seconds).toRight(s"$k は正の整数（秒）にしてください"))
    for {
      url <- req("SWEKA_URL", "sweka の URL")
      // トークンを平文で送らないよう、http はこの機械の中（localhost・127.0.0.1）の sweka だけ
      _ <- Either.cond(
        url.startsWith("https://") || "^http://(localhost|127\\.0\\.0\\.1)(:[0-9]+)?(/.*)?$".r.matches(url),
        (),
        "SWEKA_URL は https:// で始めてください（http はこの機械の中の sweka だけ）"
      )
      token <- req("SWEKA_AGENT_TOKEN", "このノードの agent のトークン")
      _ <- Either.cond(token.startsWith("sweka_ag_"), (), "SWEKA_AGENT_TOKEN は sweka_ag_ で始まるトークンにしてください")
      dir <- req("APP_DIR", "アプリを置く場所")
      cmd <- req("RESTART_CMD", "入れ替えたあとに動かすコマンド")
      interval <- secs("POLL_INTERVAL", 15.seconds)
      health <- secs("HEALTH_TIMEOUT", 180.seconds)
      restart <- secs("RESTART_TIMEOUT", 300.seconds)
      keep <-
        opt("KEEP_RELEASES").fold(Right(3))(v => v.toIntOption.filter(_ >= 2).toRight("KEEP_RELEASES は 2 以上にしてください"))
      mb <- opt("MAX_DIST_MB").fold(Right(512))(v => v.toIntOption.filter(_ > 0).toRight("MAX_DIST_MB は正の整数にしてください"))
    } yield AgentConfig(
      url.stripSuffix("/"),
      token,
      Path.of(dir).toAbsolutePath,
      cmd,
      opt("HEALTH_URL"),
      interval,
      health,
      restart,
      keep,
      mb.toLong * 1024 * 1024
    )
  }
}
