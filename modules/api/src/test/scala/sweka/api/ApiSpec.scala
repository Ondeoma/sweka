package sweka.api

import cats.effect.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.implicits.uri
import org.typelevel.ci.CIString
import sbirds.auth.Crypto
import sweka.core.*

import java.nio.file.Files
import java.util.UUID
import scala.concurrent.duration.*

/** REST API・入口・Webhook を、ルートを通して確かめる（DB が要る. podman と S3 は偽物）. */
class ApiSpec extends ApiFixtures {

  withDb("権限: プロジェクトはシステム管理者だけが作れる. 配布は管理者とデプロイトークン. ほかのプロジェクトのトークンは見えない") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "システム管理者")
      rootKey <- key(e, root)
      other <- newUser(e.users, "ほかの人")
      otherKey <- key(e, other)
      readKey <- key(e, root, List("read"))
      p = projectName
      byOther <- call(e, Method.POST, "/api/projects", otherKey, Some(Json.obj("name" -> p.asJson)))
      badName <- call(e, Method.POST, "/api/projects", rootKey, Some(Json.obj("name" -> "a--b".asJson)))
      created <-
        call(e, Method.POST, "/api/projects", rootKey, Some(Json.obj("name" -> p.asJson, "repo" -> "ondeoma/x".asJson)))
      (q, tokenQ) <- setup(e, root)
      list <- call(e, Method.GET, "/api/projects", otherKey)
      deployOther <- put(e, s"/api/projects/$p/envs/main", otherKey, Tgz.dist())
      deployRead <- put(e, s"/api/projects/$p/envs/main", readKey, Tgz.dist())
      deployWrongToken <- put(e, s"/api/projects/$p/envs/main", tokenQ, Tgz.dist())
      tokensByToken <- call(e, Method.GET, s"/api/projects/$q/tokens", tokenQ)
      tokenCreateByKey <-
        call(e, Method.POST, s"/api/projects/$p/tokens", rootKey, Some(Json.obj("name" -> "x".asJson)))
      hookByKey <- call(e, Method.POST, s"/api/projects/$p/hook-secret", rootKey)
      adminsByOther <-
        call(e, Method.PUT, s"/api/projects/$p/admins", otherKey, Some(Json.obj("userIds" -> List(other.id).asJson)))
      mcpList <- call(
        e,
        Method.POST,
        "/mcp",
        tokenQ,
        Some(Json.obj("jsonrpc" -> "2.0".asJson, "id" -> 1.asJson, "method" -> "tools/list".asJson))
      )
    } yield {
      assertEquals(byOther._1, Status.Forbidden)
      assertEquals(badName._1, Status.BadRequest)
      assertEquals(created._1, Status.Created)
      assert(list._2.asArray.exists(_.exists(j =>
        str(j, "name") == p && j.hcursor.get[Boolean]("canManage").contains(false)
      )))
      assertEquals(deployOther._1, Status.Forbidden)
      assertEquals(deployRead._1, Status.Forbidden)
      assertEquals(deployWrongToken._1, Status.NotFound) // ほかのプロジェクトのトークンには、プロジェクトがあることも見せない
      assertEquals(tokensByToken._1, Status.Unauthorized) // 設定は人の認証だけで扱える
      assertEquals(tokenCreateByKey._1, Status.Forbidden) // 発行は画面のセッションからだけ
      assertEquals(hookByKey._1, Status.Forbidden)
      assertEquals(adminsByOther._1, Status.Forbidden)
      val tools =
        mcpList._2.hcursor.downField("result").downField("tools").as[List[Json]].getOrElse(Nil).map(str(_, "name"))
      assertEquals(
        tools.toSet,
        Set(
          "list_envs",
          "get_env",
          "env_logs",
          "env_sql",
          "delete_env",
          "list_releases",
          "list_deployments",
          "get_deployment",
          "request_deploy"
        )
      )
    }
  }

  withDb("配布: 環境用の S3 の鍵があれば、アプリにはそれを渡し、バケットのポリシーでその鍵にだけ許す") { xa =>
    for {
      e <- env(xa, previewKey = Some("PVKEY" -> "pv-secret"))
      root <- admin(e, "鍵を分ける人")
      (p, token) <- setup(e, root)
      res <- put(e, s"/api/projects/$p/envs/pr-1", token, Tgz.dist())
      envRow <- e.projects.envByNames(p, "pr-1").map(_.get)
      envFile <- IO.blocking(Files.readString(e.podman.containers.get(EnvNames.app(envRow.id)).envFile.get))
    } yield {
      assertEquals(res._1, Status.Ok, res._2.noSpaces)
      assert(envFile.contains("S3_ACCESS_KEY=PVKEY\n") && envFile.contains("S3_SECRET_KEY=pv-secret\n"), envFile)
      assertEquals(e.buckets.allowed.get(EnvNames.bucket(envRow.id)), "PVKEY")
    }
  }

  test("環境用の S3 の鍵のポリシー: その鍵に、そのバケットの中身の操作だけを許す") {
    val j = io.circe.parser.parse(Buckets.policy("pv-abc", "PVKEY")).toOption.get
    val st = j.hcursor.downField("Statement").downN(0)
    assertEquals(st.downField("Principal").downField("AWS").as[List[String]], Right(List("PVKEY")))
    assertEquals(st.downField("Resource").as[List[String]], Right(List("arn:aws:s3:::pv-abc", "arn:aws:s3:::pv-abc/*")))
    val actions = st.downField("Action").as[List[String]].getOrElse(Nil)
    assert(
      actions.contains("s3:PutObject") && !actions.exists(a => a.contains("Policy") || a == "s3:DeleteBucket"),
      actions.toString
    )
  }

  withDb("配布: 展開して pod を作り、ready を返す. 入れ替えでは DB を残し、reset で作り直す. 消すと pod・ボリューム・バケットも消える") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "配る人")
      (p, token) <- setup(e, root)
      first <- put(e, s"/api/projects/$p/envs/pr-1?sha=0123456789abcdef&ref=feature/x", token, Tgz.dist())
      envRow <- e.projects.envByNames(p, "pr-1").map(_.get)
      podsAfterFirst = e.podman.pods.size
      appSpec = e.podman.containers.get(EnvNames.app(envRow.id))
      envFile <- IO.blocking(Files.readString(appSpec.envFile.get))
      second <- put(e, s"/api/projects/$p/envs/pr-1", token, Tgz.dist())
      volumesAfterSecond = e.podman.removedVolumes.size
      reset <- put(e, s"/api/projects/$p/envs/pr-1?reset=true", token, Tgz.dist())
      got <- call(e, Method.GET, s"/api/projects/$p/envs/pr-1", token)
      logsByToken <- call(e, Method.GET, s"/api/projects/$p/envs/pr-1/logs", token)
      rootKey <- key(e, root)
      logs <- call(e, Method.GET, s"/api/projects/$p/envs/pr-1/logs?lines=10", rootKey)
      sql <- call(
        e,
        Method.POST,
        s"/api/projects/$p/envs/pr-1/sql",
        rootKey,
        Some(Json.obj("sql" -> "select 1".asJson, "maxRows" -> 2.asJson))
      )
      sqlExec = e.podman.execs.toArray.toList.map(_.asInstanceOf[(List[String], Option[String])]).last
      meta <- call(e, Method.POST, s"/api/projects/$p/envs/pr-1/sql", rootKey, Some(Json.obj("sql" -> "\\! id".asJson)))
      badName <- put(e, s"/api/projects/$p/envs/Bad--Name", token, Tgz.dist())
      deleted <- call(e, Method.DELETE, s"/api/projects/$p/envs/pr-1", token)
      gone <- call(e, Method.GET, s"/api/projects/$p/envs/pr-1", token)
    } yield {
      assertEquals(first._1, Status.Ok, first._2.noSpaces)
      assertEquals(str(first._2, "env", "status"), "ready")
      assertEquals(str(first._2, "env", "url"), s"https://pr-1--$p.pv.example.com")
      assertEquals(str(first._2, "env", "ref"), "feature/x")
      assert(str(first._2, "env", "version").endsWith("-0123456789ab"))
      assertEquals(podsAfterFirst, 1)
      // アプリには配布物を読み込み専用で載せ、環境変数はファイルで渡す
      assert(appSpec.mounts.exists(_.endsWith(":/app:ro")), appSpec.toString)
      assert(envFile.contains(s"PUBLIC_URL=https://pr-1--$p.pv.example.com\n"), envFile)
      assert(
        envFile.contains(s"APP_SECRET=${envRow.secret}\n") &&
          envFile.contains("DATABASE_URL=jdbc:postgresql://localhost:5432/app\n"),
        envFile
      )
      assert(
        envFile.contains(s"S3_BUCKET=${EnvNames.bucket(envRow.id)}\n") && envFile.contains("STATIC_DIR=/app/static\n"),
        envFile
      )
      assertEquals(second._1, Status.Ok)
      assertEquals(volumesAfterSecond, 0) // 入れ替えでは DB を残す
      assertEquals(reset._1, Status.Ok)
      assert(e.podman.removedVolumes.contains(EnvNames.pgVolume(envRow.id)))
      assertEquals(str(got._2, "status"), "ready")
      assertEquals(logsByToken._1, Status.Forbidden)
      assert(str(logs._2, "logs").contains("-app"))
      assertEquals(sql._2.hcursor.get[Boolean]("truncated"), Right(true))
      assertEquals(str(sql._2, "csv"), "id,name\n1,a\n2,b")
      // SQL は psql の -c で渡す（標準入力で渡すと psql のコマンド〈\! など〉が効くため）. psql のコマンドは断る
      assertEquals(sqlExec._1.takeRight(2), List("-c", "select 1"))
      assertEquals(sqlExec._2, None)
      assertEquals(meta._1, Status.BadRequest)
      assertEquals(badName._1, Status.BadRequest)
      assertEquals(deleted._1, Status.NoContent)
      assertEquals(gone._1, Status.NotFound)
      assert(e.podman.pods.isEmpty && e.buckets.names.isEmpty)
    }
  }

  withDb("配布: deploy.yml が無い・誤り・アプリが止まったときは failed（422）と理由を返す") { xa =>
    for {
      e <- env(xa, failApp = true)
      root <- admin(e, "失敗する人")
      (p, token) <- setup(e, root)
      noSpec <- put(e, s"/api/projects/$p/envs/a", token, Tgz("lib/app.jar" -> "jar"))
      badSpec <- put(e, s"/api/projects/$p/envs/b", token, Tgz.dist("main: x\n"))
      notTar <- put(e, s"/api/projects/$p/envs/c", token, "not a tarball".getBytes("UTF-8"))
      escape <- put(e, s"/api/projects/$p/envs/d", token, Tgz("../evil" -> "x"))
      stopped <- put(e, s"/api/projects/$p/envs/e", token, Tgz.dist())
      count <- e.projects.envs(None).map(_.size)
    } yield {
      assertEquals(noSpec._1, Status.UnprocessableContent)
      assert(str(noSpec._2, "env", "message").contains("deploy.yml"))
      assert(str(badSpec._2, "env", "message").contains("port"))
      assert(str(notTar._2, "env", "message").contains("展開"))
      assert(str(escape._2, "env", "message").contains("外"))
      assertEquals(str(stopped._2, "env", "status"), "failed")
      assert(str(stopped._2, "env", "message").contains("止まりました"))
      assert(str(stopped._2, "logs").contains("started"))
      assert(count >= 5)
    }
  }

  withDb("Webhook: 署名を確かめ、プルリクエストを閉じたら pr-<番号> を消す") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "Webhook の人")
      (p, token) <- setup(e, root)
      pr <- e.projects.find(p).map(_.get)
      _ <- e.projects.setHookSecret(pr.id, Some("hook-secret"))
      _ <- put(e, s"/api/projects/$p/envs/pr-7", token, Tgz.dist())
      body = Json.obj(
        "action" -> "closed".asJson,
        "number" -> 7.asJson,
        "pull_request" -> Json.obj("number" -> 7.asJson, "merged" -> true.asJson),
        "repository" -> Json.obj("full_name" -> "ondeoma/test".asJson)
      ).noSpaces
      sig = "sha256=" + Crypto.hmacHex("hook-secret", body.getBytes("UTF-8"))
      hookTo = (project: String, s: String, event: String, b: String, delivery: String) =>
        run(
          e,
          Request[IO](Method.POST, Uri.unsafeFromString(s"/api/hooks/git/$project"))
            .putHeaders("X-Hub-Signature-256" -> s, "X-Forgejo-Event" -> event, "X-Forgejo-Delivery" -> delivery)
            .withBodyStream(fs2.Stream.emits(b.getBytes("UTF-8").toSeq))
        )
      hook = (s: String, event: String, b: String) => hookTo(p, s, event, b, UUID.randomUUID().toString)
      wrong <- hook("sha256=" + "0" * 64, "pull_request", body)
      // プロジェクトが無い・秘密が無いも、署名の誤りと同じ応答（プロジェクトの有無を見せない）
      unknown <- hookTo("no-such-project", sig, "pull_request", body, "d0")
      (noSecret, _) <- setup(e, root)
      secretless <- hookTo(noSecret, sig, "pull_request", body, "d0")
      opened <- hook(
        "sha256=" + Crypto.hmacHex("hook-secret", body.replace("closed", "opened").getBytes("UTF-8")),
        "pull_request",
        body.replace("closed", "opened")
      )
      otherRepo = body.replace("ondeoma/test", "ondeoma/other")
      repo <- hook("sha256=" + Crypto.hmacHex("hook-secret", otherRepo.getBytes("UTF-8")), "pull_request", otherRepo)
      closed <- hookTo(p, sig, "pull_request", body, "d1")
      _ <- (IO.sleep(100.millis) *> e.projects.envByNames(p, "pr-7")).iterateWhile(_.isDefined).timeout(5.seconds)
      replay <- hookTo(p, sig, "pull_request", body, "d1")
    } yield {
      assertEquals(wrong._1, Status.Unauthorized)
      assertEquals(unknown, wrong)
      assertEquals(secretless, wrong)
      assertEquals(replay._1, Status.Ok)
      assert(replay._2.hcursor.get[String]("ignored").isRight, replay._2.noSpaces)
      assertEquals(opened._1, Status.Ok)
      assertEquals(repo._1, Status.BadRequest)
      assertEquals(closed._1, Status.Accepted)
      assertEquals(str(closed._2, "deleting"), "pr-7")
    }
  }

  withDb("GitHub の Webhook: /api/hooks/git で、form の payload・大文字のリポジトリ名・ping を受ける") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "GitHub の人")
      (p, token) <- setup(e, root)
      pr <- e.projects.find(p).map(_.get)
      _ <- e.projects.setHookSecret(pr.id, Some("gh-secret"))
      _ <- put(e, s"/api/projects/$p/envs/pr-9", token, Tgz.dist())
      json = Json.obj(
        "action" -> "closed".asJson,
        "number" -> 9.asJson,
        "repository" -> Json.obj("full_name" -> "Ondeoma/Test".asJson)
      ).noSpaces
      form = "payload=" + java.net.URLEncoder.encode(json, "UTF-8")
      hook = (event: String, b: String) =>
        run(
          e,
          Request[IO](Method.POST, Uri.unsafeFromString(s"/api/hooks/git/$p"))
            .putHeaders(
              "X-Hub-Signature-256" -> ("sha256=" + Crypto.hmacHex("gh-secret", b.getBytes("UTF-8"))),
              "X-GitHub-Event" -> event,
              "Content-Type" -> "application/x-www-form-urlencoded"
            )
            .withBodyStream(fs2.Stream.emits(b.getBytes("UTF-8").toSeq))
        )
      ping <- hook(
        "ping",
        "payload=" + java.net.URLEncoder.encode("""{"zen":"x","repository":{"full_name":"ondeoma/test"}}""", "UTF-8")
      )
      broken <- hook("pull_request", "payload=%7B")
      closed <- hook("pull_request", form)
      _ <- (IO.sleep(100.millis) *> e.projects.envByNames(p, "pr-9")).iterateWhile(_.isDefined).timeout(5.seconds)
    } yield {
      assertEquals(ping._1, Status.Ok, ping._2.noSpaces)
      assertEquals(ping._2.hcursor.get[Boolean]("pong"), Right(true))
      assertEquals(broken._1, Status.BadRequest)
      assertEquals(closed._1, Status.Accepted, closed._2.noSpaces)
      assertEquals(str(closed._2, "deleting"), "pr-9")
    }
  }

  withDb("command と image: lib/ の無い配布物も、許したイメージでそのコマンドを動かす. 許していないイメージは断る") { xa =>
    val node = "image: docker.io/library/node:22-slim\ncommand: [node, server.js]\nport: 3000\nstatic: false\n"
    for {
      e <- env(xa)
      root <- admin(e, "node の人")
      (p, token) <- setup(e, root)
      ok <- put(e, s"/api/projects/$p/envs/node", token, Tgz(".sbirds/deploy.yml" -> node, "server.js" -> "x"))
      bad <- put(
        e,
        s"/api/projects/$p/envs/evil",
        token,
        Tgz(".sbirds/deploy.yml" -> node.replace("docker.io/library/node", "ghcr.io/evil/node"), "server.js" -> "x")
      )
      noLib <- put(e, s"/api/projects/$p/envs/nolib", token, Tgz(".sbirds/deploy.yml" -> "main: a.B\nport: 9000\n"))
    } yield {
      assertEquals(ok._1, Status.Ok, ok._2.noSpaces)
      assertEquals(str(ok._2, "env", "main"), "node server.js")
      val app = scala.jdk.CollectionConverters.CollectionHasAsScala(e.podman.containers.values).asScala
        .find(_.command == List("node", "server.js")).getOrElse(fail("アプリのコンテナがありません"))
      assertEquals(app.image, "docker.io/library/node:22-slim")
      assert(app.extra.containsSlice(List("--cap-drop", "all")), app.extra.toString)
      assertEquals(bad._1, Status.UnprocessableContent, bad._2.noSpaces)
      assert(str(bad._2, "env", "message").contains("ghcr.io/evil/node"), bad._2.noSpaces)
      assertEquals(noLib._1, Status.UnprocessableContent, noLib._2.noSpaces)
      assert(str(noLib._2, "env", "message").contains("lib/"), noLib._2.noSpaces)
    }
  }

  withDb("入口: 通過の判定と、トークン・入口の Cookie を中継しないこと") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "入口の人")
      (p, token) <- setup(e, root)
      (_, otherToken) <- setup(e, root)
      userKey <- key(e, root, List("read"))
      _ <- put(e, s"/api/projects/$p/envs/main", token, Tgz.dist())
      host = s"main--$p.pv.example.com"
      app = (r: Request[IO]) => e.gateway.app(e.app, null).run(r.putHeaders("Host" -> host))
      anonApi <- app(Request[IO](Method.GET, uri"/api/x"))
      anonPage <- app(Request[IO](Method.GET, uri"/page?a=1").putHeaders("Accept" -> "text/html"))
      wrong <- app(Request[IO](Method.GET, uri"/").putHeaders("X-Sweka-Token" -> otherToken))
      missing <- e.gateway.app(
        e.app,
        null
      ).run(Request[IO](Method.GET, uri"/").putHeaders("Host" -> s"nope--$p.pv.example.com", "X-Sweka-Token" -> token))
      ok <- app(Request[IO](
        Method.GET,
        uri"/healthz"
      ).putHeaders("X-Sweka-Token" -> token, "Cookie" -> "__Host-sweka_gw=abc; sweka_session=def; app=1"))
      byKey <- app(Request[IO](Method.GET, uri"/").putHeaders("X-Sweka-Token" -> userKey))
      seen <- e.upstream.get
      notPreview <- e.gateway.app(e.app, null).run(Request[IO](Method.GET, uri"/api/projects").putHeaders("Host" ->
        "sweka.example.com"))
    } yield {
      assertEquals(anonApi.status, Status.Unauthorized)
      assertEquals(anonPage.status, Status.Found)
      val loc = anonPage.headers.get(CIString("Location")).map(_.head.value).getOrElse("")
      assert(loc.startsWith("https://sweka.example.com/auth/gateway?to="), loc)
      assert(java.net.URLDecoder.decode(loc, "UTF-8").endsWith(s"https://$host/page?a=1"), loc)
      assertEquals(wrong.status, Status.Forbidden)
      assertEquals(missing.status, Status.NotFound)
      assertEquals(ok.status, Status.Ok)
      assertEquals(byKey.status, Status.Ok)
      val first = seen.head
      assertEquals(first.uri.path.renderString, "/healthz")
      assertEquals(first.headers.get(CIString("X-Sweka-Token")), None)
      assertEquals(first.headers.get(CIString("Cookie")).map(_.head.value), Some("app=1"))
      assertEquals(first.headers.get(CIString("Host")).map(_.head.value), Some(host))
      assertEquals(first.headers.get(CIString("X-Forwarded-Proto")).map(_.head.value), Some("https"))
      assertEquals(notPreview.status, Status.Unauthorized) // 環境のホストでなければ sweka 本体へ
    }
  }

  withDb("入口のログイン: コードを環境のホストだけの Cookie に替える. ほかのオリジンからの更新・アプリの Set-Cookie は通さない") { xa =>
    def enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
    def location(r: Response[IO]) = r.headers.get(CIString("Location")).map(_.head.value).getOrElse("")
    def setCookies(r: Response[IO]) = r.headers.get(CIString("Set-Cookie")).toList.flatMap(_.toList.map(_.value))
    for {
      e <- env(xa)
      root <- admin(e, "入口でログインする人")
      (p, token) <- setup(e, root)
      _ <- put(e, s"/api/projects/$p/envs/main", token, Tgz.dist())
      cookie <- session(e, root)
      host = s"main--$p.pv.example.com"
      gw = (r: Request[IO]) => e.gateway.app(e.app, null).run(r)
      onMain = (to: String) =>
        gw(Request[IO](Method.GET, Uri.unsafeFromString(s"/auth/gateway?to=${enc(to)}"))
          .putHeaders("Host" -> "sweka.example.com", "Cookie" -> s"${cfg.sessionCookieName}=$cookie"))
      badPort <- onMain(s"https://$host:8443/")
      badHost <- onMain("https://evil.example.com/")
      start <- onMain(s"https://$host/page?a=1")
      back = Uri.unsafeFromString(location(start))
      toEnv = (r: Request[IO]) => gw(r.putHeaders("Host" -> host))
      login <- toEnv(Request[IO](Method.GET, Uri(path = back.path, query = back.query)))
      again <- toEnv(Request[IO](Method.GET, Uri(path = back.path, query = back.query)))
      gwToken = setCookies(login).find(_.startsWith("__Host-sweka_gw=")).map(_.drop(16).takeWhile(_ != ';'))
        .getOrElse("")
      withGw = (r: Request[IO]) => toEnv(r.putHeaders("Cookie" -> s"__Host-sweka_gw=$gwToken"))
      opened <- withGw(Request[IO](Method.GET, uri"/"))
      samePost <- withGw(Request[IO](Method.POST, uri"/x").putHeaders("Origin" -> s"https://$host"))
      crossPost <- withGw(Request[IO](Method.POST, uri"/x").putHeaders("Origin" -> s"https://other--$p.pv.example.com"))
      crossWs <- withGw(Request[IO](Method.GET, uri"/ws").putHeaders(
        "Upgrade" -> "websocket",
        "Connection" -> "Upgrade",
        "Origin" -> s"https://other--$p.pv.example.com"
      ))
      // 入口の Cookie の値は、sweka 本体のセッションとしては使えない
      asMain <-
        e.app.run(Request[IO](Method.GET, uri"/api/me").putHeaders("Cookie" -> s"${cfg.sessionCookieName}=$gwToken"))
    } yield {
      assertEquals(badPort.status, Status.BadRequest)
      assertEquals(badHost.status, Status.BadRequest)
      assertEquals(start.status, Status.Found)
      assert(location(start).startsWith(s"https://$host/__sweka/login?code="), location(start))
      assertEquals(login.status, Status.Found)
      assertEquals(location(login), "/page?a=1")
      val c = setCookies(login).find(_.startsWith("__Host-sweka_gw=")).getOrElse("")
      assert(c.contains("Secure") && c.contains("HttpOnly") && !c.contains("Domain"), c)
      assertEquals(again.status, Status.BadRequest) // コードは 1 回だけ
      assertEquals(opened.status, Status.Ok)
      assertEquals(setCookies(opened), List("app=1; Path=/")) // アプリは入口の Cookie を置けない
      assertEquals(samePost.status, Status.Ok)
      assertEquals(crossPost.status, Status.Forbidden)
      assertEquals(crossWs.status, Status.Forbidden)
      assertEquals(asMain.status, Status.Unauthorized)
    }
  }

  test("入口: 人ならどの環境も、デプロイトークンなら自分のプロジェクトの環境だけ通す") {
    val pid = UUID.randomUUID()
    val env = Env(
      UUID.randomUUID(),
      pid,
      "skea",
      "main",
      "ready",
      20000,
      "s",
      None,
      None,
      None,
      None,
      None,
      java.time.Instant.now(),
      None,
      None
    )
    val person =
      Caller.Person(AuthSession(User(UUID.randomUUID(), "s", "人", None, None, false, false, "UTC"), Nil, false))
    assertEquals(Pass.decide(None, env), Pass.Login)
    assertEquals(Pass.decide(Some(person), env), Pass.Allowed)
    assertEquals(Pass.decide(Some(Caller.Token(DeployToken(UUID.randomUUID(), pid, "ci"))), env), Pass.Allowed)
    // 範囲の外（リリースだけ・名前の頭が違う・ほかの環境の入口のトークン）は通さない
    assertEquals(
      Pass.decide(Some(Caller.Token(DeployToken(UUID.randomUUID(), pid, "ci", Set(DeployScope.Release)))), env),
      Pass.Forbidden
    )
    assertEquals(
      Pass.decide(Some(Caller.Token(DeployToken(UUID.randomUUID(), pid, "ci", envPrefix = Some("zz-")))), env),
      Pass.Forbidden
    )
    assertEquals(
      Pass.decide(
        Some(Caller.Token(DeployToken(UUID.randomUUID(), pid, "ci", Set(DeployScope.Gateway), envName = Some("x")))),
        env
      ),
      Pass.Forbidden
    )
    assertEquals(
      Pass.decide(Some(Caller.Token(DeployToken(UUID.randomUUID(), UUID.randomUUID(), "ci"))), env),
      Pass.Forbidden
    )
  }

  test("Webhook: 署名の確かめ方と、閉じたプルリクエストの見分け方") {
    val body = """{"action":"closed","number":3}""".getBytes("UTF-8")
    val sig = "sha256=" + Crypto.hmacHex("k", body)
    assert(HookRoutes.verify("k", body, Some(sig)))
    assert(HookRoutes.verify("k", body, Some(sig.toUpperCase.replace("SHA256", "sha256"))))
    assert(!HookRoutes.verify("other", body, Some(sig)))
    assert(!HookRoutes.verify("k", body, None))
    def j(s: String) = io.circe.parser.parse(s).toOption.get
    assertEquals(HookRoutes.closedPull("pull_request", j("""{"action":"closed","number":3}""")), Some(3))
    assertEquals(
      HookRoutes.closedPull("pull_request", j("""{"action":"closed","pull_request":{"number":4}}""")),
      Some(4)
    )
    assertEquals(HookRoutes.closedPull("pull_request", j("""{"action":"opened","number":3}""")), None)
    assertEquals(HookRoutes.closedPull("push", j("""{"action":"closed","number":3}""")), None)
  }

  test("名前: pod・バケットの名前から環境の ID を戻せる") {
    val id = UUID.randomUUID()
    assertEquals(EnvNames.idOf(EnvNames.pod(id)), Some(id))
    assertEquals(EnvNames.idOf(EnvNames.pgVolume(id)), Some(id))
    assertEquals(EnvNames.idOfBucket(EnvNames.bucket(id)), Some(id))
    assertEquals(EnvNames.idOfBucket("pv-short"), None)
    assert(EnvNames.bucket(id).length <= 63)
  }
}
