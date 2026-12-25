ThisBuild / scalaVersion := "3.9.0"
ThisBuild / organization := "io.github.ondeoma"
ThisBuild / version := "0.1.0-SNAPSHOT"
ThisBuild / licenses := List("MIT" -> url("https://opensource.org/licenses/MIT"))
ThisBuild / homepage := Some(url("https://github.com/Ondeoma/sweka"))
ThisBuild / scalacOptions ++= Seq("-deprecation", "-feature", "-Wunused:imports", "-no-indent")

val http4sV = "1.0.0-M49"
val circeV = "0.14.16"
val doobieV = "1.0.0-RC12"
val ceV = "3.7.1"
val munitV = "1.3.6"
val flywayV = "11.3.0"
val otel4sV = "1.2.0"
val otelV = "1.68.0"
val otelInstV = "2.33.1-alpha"

// sbirds シリーズの共通ライブラリ（GitHub のリポジトリを直接参照する. 手元の sbirds-lib で試すときは SBIRDS_LIB=../sbirds-lib）
lazy val sbirdsLib = sys.env
  .get("SBIRDS_LIB")
  .map(p => file(p).getCanonicalFile.toURI)
  .getOrElse(uri("https://github.com/Ondeoma/sbirds-lib.git#v0.5.58"))
lazy val libSharedJVM = ProjectRef(sbirdsLib, "sharedJVM")
lazy val libSharedJS = ProjectRef(sbirdsLib, "sharedJS")
lazy val libObserve = ProjectRef(sbirdsLib, "observe")
lazy val libAuth = ProjectRef(sbirdsLib, "auth")
lazy val libHttp = ProjectRef(sbirdsLib, "http")
lazy val libWeb = ProjectRef(sbirdsLib, "web")
lazy val libDb = ProjectRef(sbirdsLib, "db")
lazy val libTestkit = ProjectRef(sbirdsLib, "testkit")
lazy val libMcp = ProjectRef(sbirdsLib, "mcp")
lazy val libStorage = ProjectRef(sbirdsLib, "storage")
lazy val libLinks = ProjectRef(sbirdsLib, "links")
lazy val libNet = ProjectRef(sbirdsLib, "net")

lazy val commonTest = Seq(
  libraryDependencies ++= Seq(
    "org.scalameta" %% "munit" % munitV % Test,
    "org.typelevel" %% "munit-cats-effect" % "2.2.1" % Test
  ),
  Test / fork := true
)

// バックエンドと画面(Scala.js)で共有する API の型
lazy val shared = crossProject(JVMPlatform, JSPlatform)
  .crossType(CrossType.Full) // 日時(Timestamp)だけ JVM と JS で実装が違う
  .in(file("modules/shared"))
  .jvmConfigure(_.dependsOn(libSharedJVM))
  .jsConfigure(_.dependsOn(libSharedJS))
  .settings(
    libraryDependencies ++= Seq(
      "io.circe" %%% "circe-core" % circeV,
      "io.circe" %%% "circe-parser" % circeV
    )
  )

// 画面: Scalactive の SPA（frontend/ の Vite から読み込む）
lazy val web = (project in file("modules/web"))
  .enablePlugins(ScalaJSPlugin, ScalactivePlugin)
  .dependsOn(shared.js, libWeb)
  .settings(
    scalaJSLinkerConfig ~= (_.withModuleKind(ModuleKind.ESModule)),
    scalaJSUseMainModuleInitializer := true,
    libraryDependencies ++= Seq(
      "io.github.ondeoma" %%% "scalactive" % "0.7.6"
    )
  )

// ドメイン（純粋なロジック. agent も使う）
lazy val core = (project in file("modules/core"))
  .dependsOn(shared.jvm)
  .settings(commonTest)
  .settings(
    libraryDependencies ++= Seq(
      "io.circe" %% "circe-parser" % circeV,
      "io.circe" %% "circe-yaml" % "1.15.0", // .sbirds/deploy.yml
      "org.apache.commons" % "commons-compress" % "1.28.0" // 配布物（tar.gz）の展開・固め直し
    )
  )

lazy val db = (project in file("modules/db"))
  // 秘密の値（Webhook の秘密・受信 Webhook の URL・環境の乱数）は、ストアが lib の SecretBox で暗号化して持つ
  .dependsOn(core, libObserve, libDb, libAuth, libTestkit % Test)
  .settings(commonTest)
  .settings(
    libraryDependencies ++= Seq(
      "org.tpolecat" %% "doobie-core" % doobieV,
      "org.tpolecat" %% "doobie-hikari" % doobieV,
      "org.tpolecat" %% "doobie-postgres" % doobieV,
      "org.tpolecat" %% "doobie-postgres-circe" % doobieV,
      "org.typelevel" %% "cats-effect" % ceV,
      "org.postgresql" % "postgresql" % "42.7.14",
      "org.flywaydb" % "flyway-core" % flywayV,
      "org.flywaydb" % "flyway-database-postgresql" % flywayV % Runtime
    )
  )

lazy val auth = (project in file("modules/auth"))
  .dependsOn(core, libAuth)
  .settings(commonTest)
  .settings(
    libraryDependencies ++= Seq(
      "org.http4s" %% "http4s-client" % http4sV,
      "org.http4s" %% "http4s-circe" % http4sV
    )
  )

lazy val api = (project in file("modules/api"))
  .dependsOn(
    core,
    db % "compile;test->test",
    auth,
    shared.jvm,
    libObserve,
    libHttp,
    libMcp,
    libStorage, // AWS SDK（共用の S3 のバケット・リリースの配布物）
    libLinks, // stui への通知（受信 Webhook）
    libNet // 外への送信の確認（stui の受信 Webhook）
  )
  .settings(commonTest)
  .settings(
    libraryDependencies ++= Seq(
      "org.http4s" %% "http4s-ember-client" % http4sV, // 入口の中継
      "org.http4s" %% "http4s-dsl" % http4sV,
      "org.http4s" %% "http4s-circe" % http4sV,
      "org.http4s" %% "http4s-server" % http4sV
    )
  )

lazy val app = (project in file("modules/app"))
  .dependsOn(api)
  .settings(
    libraryDependencies ++= Seq(
      "org.http4s" %% "http4s-ember-server" % http4sV,
      "org.http4s" %% "http4s-ember-client" % http4sV,
      "ch.qos.logback" % "logback-classic" % "1.5.18",
      "org.typelevel" %% "log4cats-slf4j" % "2.8.0"
    ),
    Compile / mainClass := Some("sweka.app.Main"),
    fork := true
  )

// 配置先（ステージング・本番）の VM で動く実行役. sweka に置くべき版を取りに来て、入れ替え・切り戻しをする.
// 本番の機械に置くので、依存は小さく保つ（HTTP は JDK の HttpClient. http4s・DB・AWS SDK は使わない）
lazy val agent = (project in file("modules/agent"))
  .dependsOn(core)
  .settings(commonTest)
  .settings(
    Compile / mainClass := Some("sweka.agent.Main"),
    fork := true
  )

lazy val root = (project in file("."))
  .aggregate(shared.jvm, shared.js, web, core, db, auth, api, app, agent)
  .settings(name := "sweka", publish / skip := true)

// JDK 25 以上でビルドする（本番も JDK 25 で動かす）
Global / onLoad := (Global / onLoad).value.andThen { s =>
  val v = java.lang.Runtime.version.feature
  if (v < 25) sys.error(s"JDK 25 以上が必要です（いまは JDK $v）")
  s
}
