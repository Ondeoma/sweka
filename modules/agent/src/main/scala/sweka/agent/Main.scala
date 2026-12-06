package sweka.agent

/** agent の入口（dist-agent/sweka-agent から起動する. 設定は環境変数. AgentConfig を参照）. */
object Main {

  def main(args: Array[String]): Unit =
    AgentConfig.fromEnv() match {
      case Left(m) =>
        System.err.println(s"[sweka-agent] $m")
        sys.exit(2)
      case Right(cfg) =>
        val version = s"sweka-agent/${Option(getClass.getPackage.getImplementationVersion).getOrElse("dev")}"
        java.nio.file.Files.createDirectories(cfg.appDir)
        new Agent(
          cfg,
          new HttpSwekaClient(cfg.swekaUrl, cfg.token, version),
          new ShellRestarter(cfg.restartCmd, cfg.restartTimeout, cfg.appDir),
          HttpHealthCheck,
          version
        ).loop()
    }
}
