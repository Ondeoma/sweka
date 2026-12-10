package sweka.core

import munit.FunSuite
import sweka.shared.Rules

/** deploy.yml の読み込み・置き換えと、名前の決まり. */
class CoreSpec extends FunSuite {

  private val full =
    """main: skea.app.Main           # 起動するクラス
      |port: 8090
      |health: /healthz
      |static: true
      |memory: 768
      |env:
      |  RATE_LIMIT_AUTH: "1000"
      |  WORKERS: 4
      |preview:
      |  postgres: true
      |  s3: true
      |  env:
      |    DEV_LOGIN: "true"
      |    APP_SECRET: ${random}
      |    CALLBACK: ${public_url}/auth/callback
      |""".stripMargin

  test("deploy.yml: 設計どおりの記述を読む（数の値は文字列にする）") {
    val s = DeploySpec.parse(full).fold(fail(_), identity)
    assertEquals((s.main, s.port, s.health, s.static, s.memory), ("skea.app.Main", 8090, "/healthz", true, 768))
    assertEquals(s.env, Map("RATE_LIMIT_AUTH" -> "1000", "WORKERS" -> "4"))
    assertEquals((s.preview.postgres, s.preview.s3), (true, true))
    assertEquals(s.preview.env("APP_SECRET"), "${random}")
  }

  test("deploy.yml: 省いた項目は既定値") {
    val s = DeploySpec.parse("main: a.B\nport: 9000\n").fold(fail(_), identity)
    assertEquals(s, DeploySpec("a.B", 9000))
    assertEquals((s.health, s.static, s.memory, s.preview), ("/healthz", true, 768, PreviewSpec()))
  }

  test("deploy.yml: 誤りは理由を返す") {
    def err(y: String): String = DeploySpec.parse(y).swap.getOrElse(fail(s"通ってしまった: $y"))
    assert(err("port: 8090").contains("main"))
    assert(err("main: a.B").contains("port"))
    assert(err("main: a.B\nport: 80").contains("1024"))
    assert(err("main: a.B\nport: 65080").contains("使えません")) // 中継のポート
    assert(err("main: a.B\nport: 5432\npreview:\n  postgres: true").contains("使えません"))
    assert(err("main: 'a b'\nport: 9000").contains("main"))
    assert(err("main: a.B\nport: 9000\nhealth: healthz").contains("health"))
    assert(err("main: a.B\nport: 9000\nmemory: 64").contains("memory"))
    assert(err("main: a.B\nport: 9000\nenv:\n  PUBLIC_URL: x").contains("sweka が渡す"))
    assert(err("main: a.B\nport: 9000\nenv:\n  bad-name: x").contains("環境変数の名前"))
    assert(err("main: a.B\nport: 9000\nenv:\n  A: \"x\\ny\"").contains("改行"))
    assert(err("main: a.B\nport: 9000\nextra: 1").contains("知らない項目"))
    assert(err("main: a.B\nport: 9000\npreview:\n  redis: true").contains("preview.redis"))
    assert(err("- a\n- b").contains("項目の並び"))
    assert(err("main: [").contains("YAML"))
  }

  test("deploy.yml: command と image で、JVM でないアプリも動かせる") {
    val y =
      "image: docker.io/library/node:22-slim\ncommand: [node, server.js, --port, 3000]\nport: 3000\nstatic: false\n"
    val s = DeploySpec.parse(y).fold(fail(_), identity)
    assertEquals(
      (s.main, s.image, s.command),
      ("", Some("docker.io/library/node:22-slim"), List("node", "server.js", "--port", "3000"))
    )
    assert(!s.jvm)
    assertEquals(s.launch, "node server.js --port 3000")
    assertEquals(DeploySpec.parse("main: a.B\nport: 9000\n").map(_.launch), Right("a.B"))
    def err(y: String): String = DeploySpec.parse(y).swap.getOrElse(fail(s"通ってしまった: $y"))
    assert(err("main: a.B\ncommand: [x]\nport: 9000").contains("どちらか一方"))
    assert(err("command: []\nport: 9000").contains("main"))
    assert(err("command: node server.js\nport: 9000").contains("文字列の並び"))
    assert(err("command: [node, \"\"]\nport: 9000").contains("command の要素"))
    assert(err("command: [node]\nport: 9000\nimage: node:22").contains("image"))
    assert(err("command: [node]\nport: 9000\nimage: \"docker.io/library/node:22 --privileged\"").contains("image"))
  }

  test("deploy.yml: 記録した記述の項目が無ければ既定値で読む（image・command が無い JSON）") {
    import io.circe.syntax.*
    val old = DeploySpec("a.B", 9000).asJson.mapObject(_.remove("image").remove("command"))
    assertEquals(old.as[DeploySpec], Right(DeploySpec("a.B", 9000)))
  }

  test("イメージの許可: 末尾が / なら頭が一致するもの、そうでなければ同じ名前（タグ・ダイジェスト違いを含む）") {
    val allowed = List("docker.io/library/", "ghcr.io/ondeoma/app")
    assert(DeploySpec.imageAllowed("docker.io/library/node:22-slim", allowed))
    assert(DeploySpec.imageAllowed("ghcr.io/ondeoma/app:1.2", allowed))
    assert(DeploySpec.imageAllowed("ghcr.io/ondeoma/app", allowed))
    assert(!DeploySpec.imageAllowed("ghcr.io/ondeoma/app-evil:1", allowed))
    assert(!DeploySpec.imageAllowed("docker.io/evil/node:22", allowed))
  }

  test("置き換え: ${public_url}・${random}・${env}. 知らない名前は断る") {
    val vars = Map("public_url" -> "https://pr-1--skea.pv.example.com", "random" -> "r$1\\x", "env" -> "pr-1")
    assertEquals(
      DeploySpec.substitute("${public_url}/cb?e=${env}", vars),
      Right("https://pr-1--skea.pv.example.com/cb?e=pr-1")
    )
    assertEquals(DeploySpec.substitute("${random}", vars), Right("r$1\\x")) // 置き換える値の $ と \ はそのまま
    assertEquals(DeploySpec.substitute("$HOME と ${ x }", vars), Right("$HOME と ${ x }"))
    assert(DeploySpec.substitute("${secret}", vars).left.exists(_.contains("${secret}")))
    val s = DeploySpec.parse(full).fold(fail(_), identity)
    val env = DeploySpec.appEnv(s, vars).fold(fail(_), identity)
    assertEquals(env("CALLBACK"), "https://pr-1--skea.pv.example.com/auth/callback")
    assertEquals(env("DEV_LOGIN"), "true")
    assertEquals(env("RATE_LIMIT_AUTH"), "1000")
  }

  test("名前: プロジェクト・環境はホスト名の一部になるので、-- と末尾の - を許さない") {
    assert(Rules.projectName("skea") && Rules.projectName("s-kea2"))
    assert(!Rules.projectName("2skea") && !Rules.projectName("s--kea") && !Rules.projectName("skea-") &&
      !Rules.projectName("Skea"))
    assert(!Rules.projectName("a" * 31))
    assert(Rules.envName("pr-12") && Rules.envName("main") && Rules.envName("1x"))
    assert(!Rules.envName("pr--12") && !Rules.envName("-x") && !Rules.envName("x-") && !Rules.envName("feat/x"))
  }

  test("デプロイトークンの範囲: 読み書きと、範囲・環境の名前の頭での絞り込み") {
    assertEquals(DeployScope.parse("deploy:staging"), Some(DeployScope.Deploy(Some("staging"))))
    assertEquals(DeployScope.parse("deploy:Bad--name"), None)
    assertEquals(DeployScope.parse("admin"), None)
    assertEquals(
      List("preview", "release", "deploy", "gateway").flatMap(DeployScope.parse).map(_.asString),
      List(
        "preview",
        "release",
        "deploy",
        "gateway"
      )
    )
    val id = java.util.UUID.randomUUID()
    val pr = DeployToken(id, id, "pr", Set(DeployScope.Preview), envPrefix = Some("pr-"))
    assert(pr.canPreview("pr-12") && !pr.canPreview("main") && pr.canPass("pr-1") && !pr.canPass("main"))
    assert(!pr.canRelease && !pr.canRolloutAny && !pr.canRollout("staging") && pr.canView)
    val rel = DeployToken(id, id, "main", Set(DeployScope.Release, DeployScope.Deploy(Some("staging"))))
    assert(rel.canRelease && rel.canRollout("staging") && !rel.canRollout("production") && !rel.canPreview("main"))
    val gw = DeployToken(id, id, "smoke", Set(DeployScope.Gateway), envName = Some("pr-1"))
    assert(gw.canPass("pr-1") && !gw.canPass("pr-10") && !gw.canView && !gw.canPreview("pr-1"))
    assert(Rules.envPrefix("pr-") && !Rules.envPrefix("-x") && !Rules.envPrefix("a--") && !Rules.envPrefix("x" * 30))
  }

  test("ホスト名: <環境>--<プロジェクト>.<PREVIEW_DOMAIN> を分ける") {
    assertEquals(Rules.host("pr-1", "skea", "pv.example.com"), "pr-1--skea.pv.example.com")
    assertEquals(Rules.parseHost("pr-1--skea.pv.example.com", "pv.example.com"), Some(("pr-1", "skea")))
    assertEquals(Rules.parseHost("PR-1--SKEA.localhost", "localhost"), Some(("pr-1", "skea")))
    assertEquals(Rules.parseHost("pv.example.com", "pv.example.com"), None)
    assertEquals(Rules.parseHost("skea.pv.example.com", "pv.example.com"), None)
    assertEquals(Rules.parseHost("a.pr-1--skea.pv.example.com", "pv.example.com"), None)
    assertEquals(Rules.parseHost("pr-1--skea.evil.com", "pv.example.com"), None)
    assertEquals(Rules.parseHost("pr-1--skea.xpv.example.com", "pv.example.com"), None)
  }
}
