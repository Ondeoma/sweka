package sweka.core

import cats.syntax.all.*
import io.circe.*

/** プレビューだけで使う設定（deploy.yml の preview:）. */
final case class PreviewSpec(postgres: Boolean = false, s3: Boolean = false, env: Map[String, String] = Map.empty)
  derives Encoder.AsObject, Decoder

/**
 * 動かし方の記述（各リポジトリの .sbirds/deploy.yml）. 配布物と一緒に受け取る.
 * 起動のしかたは 2 通り: main（JVM のクラス. 配布物の lib/ の jar をクラスパスにして java で起動する）か、command（コマンドの引数の並び. 言語を問わない）.
 * image はプレビューでアプリを動かすイメージ（省くと sweka の APP_IMAGE. sweka が許したものだけ）.
 * port はアプリが待ち受けるポート（HTTP_PORT として渡す）、health は準備ができたかを確かめるパス、
 * static は dist/static を STATIC_DIR として渡すか、memory はアプリのメモリの上限（MB）.
 */
final case class DeploySpec(main: String,
                            port: Int,
                            health: String = "/healthz",
                            static: Boolean = true,
                            memory: Int = DeploySpec.DefaultMemory,
                            env: Map[String, String] = Map.empty,
                            preview: PreviewSpec = PreviewSpec(),
                            image: Option[String] = None,
                            command: List[String] = Nil) derives Encoder.AsObject {

  /** JVM のクラスで起動するか（そのときは配布物に lib/ が要る）. */
  def jvm: Boolean = command.isEmpty

  /** 画面に出す起動のしかた. */
  def launch: String = if jvm then main else command.mkString(" ")
}

object DeploySpec {

  /** DB に記録した記述を読む（項目が無ければ既定値. 前の版で記録した、image・command の無いものも読めるように）. */
  given Decoder[DeploySpec] = Decoder.instance { c =>
    val d = DeploySpec("", 0)
    def or[A: Decoder](k: String, v: A) = c.getOrElse[A](k)(v)
    for {
      main <- or("main", d.main)
      port <- c.get[Int]("port")
      health <- or("health", d.health)
      static <- or("static", d.static)
      memory <- or("memory", d.memory)
      env <- or("env", d.env)
      preview <- or("preview", d.preview)
      image <- or("image", d.image)
      command <- or("command", d.command)
    } yield DeploySpec(main, port, health, static, memory, env, preview, image, command)
  }

  val DefaultMemory = 768
  val MinMemory = 256
  val MaxMemory = 4096

  /** sweka が必ず渡す・付けたものが渡す名前（deploy.yml の env には書かせない）. */
  val Reserved: Set[String] = Set(
    "PUBLIC_URL",
    "HTTP_PORT",
    "STATIC_DIR",
    "DEPLOY_ENV",
    "DATABASE_URL",
    "DATABASE_USER",
    "DATABASE_PASSWORD",
    "S3_ENDPOINT",
    "S3_BUCKET",
    "S3_ACCESS_KEY",
    "S3_SECRET_KEY"
  )

  /** pod の中で sweka が使うポート（PostgreSQL と、入口からの中継を受ける口）. アプリには使わせない. */
  val PostgresPort = 5432

  /** プレビューでアプリに渡す DEPLOY_ENV（sbirds-lib では、これがあると PUBLIC_URL が手元でなくても DEV_LOGIN を使える）. */
  val PreviewEnv = "preview"
  val RelayPort = 65080

  private val MainClass = "^[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*$".r
  private val EnvName = "^[A-Za-z_][A-Za-z0-9_]*$".r
  private val HealthPath = "^/[A-Za-z0-9._~/?=&%-]*$".r

  /** イメージの名前（レジストリのホストから書く. 例: docker.io/library/node:22-slim. ダイジェストも可）. */
  private val ImageName =
    "^[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:[0-9]+)?/[a-z0-9]+([._/-][a-z0-9]+)*(:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127})?(@sha256:[a-f0-9]{64})?$".r

  val MaxCommandArgs = 50

  /** YAML を読んで確かめる. Left は利用者に見せる理由. */
  def parse(yaml: String): Either[String, DeploySpec] =
    for {
      json <- io.circe.yaml.parser.parse(yaml).left.map(e =>
        s"YAML として読めません（${e.message.linesIterator.nextOption().getOrElse("")}）"
      )
      obj <- json.asObject.toRight("先頭は項目の並び（main: … など）にしてください")
      spec <- read(Json.fromJsonObject(obj))
      _ <- validate(spec)
    } yield spec

  /** 文字列・数・真偽値を文字列にする（env の値・command の要素）. */
  private def scalar(v: Json): Option[String] =
    v.asString.orElse(v.asNumber.map(_.toString)).orElse(v.asBoolean.map(_.toString))

  /** 文字列・数・真偽値の値を文字列にする（env の値）. */
  private def strings(j: Json, where: String): Either[String, Map[String, String]] =
    if j.isNull then Right(Map.empty)
    else
      j.asObject.toRight(s"$where は「名前: 値」の並びにしてください").flatMap(_.toList.foldLeft[Either[String, Map[
        String,
        String
      ]]](Right(Map.empty)) {
        case (acc, (k, v)) =>
          acc.flatMap(m =>
            scalar(v).toRight(s"$where.$k の値は文字列にしてください").map(s => m + (k -> s))
          )
      })

  private def read(j: Json): Either[String, DeploySpec] = {
    val c = j.hcursor
    def opt[A: Decoder](k: String, d: A): Either[String, A] =
      c.downField(k).focus.filterNot(_.isNull).fold(Right(d))(_.as[A].left.map(_ => s"$k の値が正しくありません"))
    val known = Set("main", "port", "health", "static", "memory", "env", "preview", "image", "command")
    for {
      _ <- j.asObject.flatMap(_.keys.find(k => !known(k))).fold(Right(()))(k => Left(s"知らない項目です: $k"))
      main <- opt("main", "")
      image <- opt[Option[String]]("image", None)
      command <- c.downField("command").focus.filterNot(_.isNull).fold(Right(Nil))(j =>
        j.asArray.flatMap(_.toList.traverse(scalar)).toRight("command は文字列の並び（例: [\"node\", \"server.js\"]）にしてください")
      )
      port <- c.get[Int]("port").left.map(_ => "port（アプリが待ち受けるポート）を数で指定してください")
      health <- opt("health", "/healthz")
      static <- opt("static", true)
      memory <- opt("memory", DefaultMemory)
      env <- strings(c.downField("env").focus.getOrElse(Json.Null), "env")
      pv = c.downField("preview")
      _ <- pv.focus.filterNot(_.isNull).fold(Right(()))(p =>
        p.asObject.toRight("preview は項目の並びにしてください").flatMap(o =>
          o.keys.find(k => !Set("postgres", "s3", "env")(k)).fold(Right(()))(k => Left(s"知らない項目です: preview.$k"))
        )
      )
      postgres <- pv.downField("postgres").focus.filterNot(_.isNull).fold(Right(false))(_.as[Boolean].left.map(_ =>
        "preview.postgres は true か false にしてください"
      ))
      s3 <-
        pv.downField("s3").focus.filterNot(_.isNull).fold(Right(false))(_.as[Boolean].left.map(_ =>
          "preview.s3 は true か false にしてください"
        ))
      penv <- strings(pv.downField("env").focus.getOrElse(Json.Null), "preview.env")
    } yield DeploySpec(
      main.trim,
      port,
      health.trim,
      static,
      memory,
      env,
      PreviewSpec(postgres, s3, penv),
      image.map(_.trim).filter(_.nonEmpty),
      command
    )
  }

  def validate(s: DeploySpec): Either[String, Unit] = {
    val names = s.env.keySet ++ s.preview.env.keySet
    def bad(v: String) = v.exists(c => c == '\n' || c == '\r' || c == '\u0000')
    if s.main.nonEmpty && s.command.nonEmpty then Left("main と command は、どちらか一方だけを書いてください")
    else if s.jvm && s.main.isEmpty then Left("main（起動するクラス）か command（起動するコマンド）を指定してください")
    else if s.jvm && !MainClass.matches(s.main) then Left("main はクラスの完全な名前（例: skea.app.Main）にしてください")
    else if s.command.size > MaxCommandArgs then Left(s"command は $MaxCommandArgs 個までにしてください")
    else if s.command.exists(a => a.isEmpty || a.length > 1000 || bad(a)) then
      Left("command の要素は、改行を含まない 1〜1000 文字の文字列にしてください")
    else if s.image.exists(i => i.length > 255 || !ImageName.matches(i)) then
      Left("image はレジストリから書いたイメージの名前（例: docker.io/library/node:22-slim）にしてください")
    else if s.port < 1024 || s.port > 65535 then Left("port は 1024〜65535 にしてください")
    else if s.port == RelayPort || (s.preview.postgres && s.port == PostgresPort) then Left(s"port に ${s.port} は使えません")
    else if !HealthPath.matches(s.health) || s.health.length > 200 then Left("health は / で始まるパスにしてください")
    else if s.memory < MinMemory || s.memory > MaxMemory then Left(s"memory は $MinMemory〜$MaxMemory（MB）にしてください")
    else
      names.find(n => !EnvName.matches(n)).map(n => s"環境変数の名前にできません: $n")
        .orElse(names.find(Reserved).map(n => s"$n は sweka が渡すので、env には書けません"))
        .orElse((s.env ++ s.preview.env).collectFirst {
          case (k, v) if bad(v) => s"$k の値に改行は使えません"
        })
        .toLeft(())
  }

  private val Placeholder = "\\$\\{([a-z_]+)\\}".r

  /** 値の中の ${public_url}・${random}・${env} を置き換える. 知らない名前は Left. */
  def substitute(value: String, vars: Map[String, String]): Either[String, String] =
    Placeholder.findAllMatchIn(value).map(_.group(1)).find(n => !vars.contains(n)) match {
      case Some(n) => Left(s"知らない置き換えです: $${$n}（使えるのは ${vars.keys.toList.sorted.map(k => s"$${$k}").mkString("・")}）")
      case None =>
        Right(Placeholder.replaceAllIn(value, m => scala.util.matching.Regex.quoteReplacement(vars(m.group(1)))))
    }

  /** イメージが、許したもの（名前の頭が一致するもの）か. allowed は sweka の設定（APP_IMAGES と APP_IMAGE）. */
  def imageAllowed(image: String, allowed: List[String]): Boolean =
    allowed.exists(a =>
      if a.endsWith("/") then image.startsWith(a)
      else image == a || image.startsWith(a + ":") || image.startsWith(a + "@")
    )

  /** アプリに渡す、deploy.yml の環境変数（env の上に preview.env を重ね、置き換えたもの）. */
  def appEnv(s: DeploySpec, vars: Map[String, String]): Either[String, Map[String, String]] =
    (s.env ++ s.preview.env).toList.foldLeft[Either[String, Map[String, String]]](Right(Map.empty)) {
      case (acc, (k, v)) => acc.flatMap(m => substitute(v, vars).left.map(e => s"$k: $e").map(x => m + (k -> x)))
    }
}
