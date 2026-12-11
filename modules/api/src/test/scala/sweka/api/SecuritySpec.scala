package sweka.api

import cats.effect.*
import doobie.implicits.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.implicits.uri
import sbirds.auth.Crypto
import sweka.core.*

import java.nio.file.Files
import java.util.UUID

/** 仕上げで直した守り（トークンの範囲・承認の設定・外向きの通信・S3 の鍵・後片付け）を、ルートを通して確かめる（DB が要る）. */
class SecuritySpec extends ApiFixtures {

  private def int(j: Json, k: String): Int = j.hcursor.get[Int](k).getOrElse(fail(s"$k がありません: ${j.noSpaces}"))

  private def code(r: (Status, Json)): String = r._2.hcursor.get[String]("code").getOrElse(r._2.noSpaces)

  /** 配置先とノードを 1 台作る（画面のセッションから）. */
  private def target(e: TestEnv, p: String, cookie: String, name: String, body: Json = Json.obj()): IO[Unit] =
    callAsSession(
      e,
      Method.POST,
      s"/api/projects/$p/targets",
      cookie,
      Some(body.deepMerge(Json.obj("name" -> name.asJson)))
    )
      .flatMap(_ =>
        callAsSession(
          e,
          Method.POST,
          s"/api/projects/$p/targets/$name/nodes",
          cookie,
          Some(Json.obj("name" -> "app1".asJson))
        )
      ).void

  /** ログインしてから時間の経った画面のセッション. */
  private def oldSession(e: TestEnv, xa: doobie.Transactor[IO], u: User): IO[String] =
    session(e, u).flatTap(t =>
      sql"update session set created_at = now() - interval '1 hour' where token_hash = ${Crypto.sha256(t)}".update.run
        .transact(xa)
    )

  withDb("デプロイトークンの範囲: 既定は preview だけ. 環境の名前の頭・リリース・配置先ごとのデプロイで絞れる") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "範囲の人")
      (p, _) <- setup(e, root)
      cookie <- session(e, root)
      issue = (body: Json) => callAsSession(e, Method.POST, s"/api/projects/$p/tokens", cookie, Some(body))
      pr <- issue(Json.obj("name" -> "pr".asJson, "envPrefix" -> "pr-".asJson))
      rel <- issue(Json.obj("name" -> "main".asJson, "scopes" -> List("release", "deploy:staging").asJson))
      bad <- issue(Json.obj("name" -> "x".asJson, "scopes" -> List("admin").asJson))
      gwScope <- issue(Json.obj("name" -> "x".asJson, "scopes" -> List("gateway").asJson))
      badPrefix <- issue(Json.obj("name" -> "x".asJson, "envPrefix" -> "a--".asJson))
      prTok = str(pr._2, "token")
      relTok = str(rel._2, "token")
      _ <- target(e, p, cookie, "staging")
      _ <- target(e, p, cookie, "production")
      prEnv <- put(e, s"/api/projects/$p/envs/pr-1", prTok, Tgz.dist())
      prMain <- put(e, s"/api/projects/$p/envs/main", prTok, Tgz.dist())
      prRelease <- put(e, s"/api/projects/$p/releases?sha=a", prTok, Tgz.dist())
      relRelease <- put(e, s"/api/projects/$p/releases?sha=b", relTok, Tgz.dist(tag = "b"))
      relEnv <- put(e, s"/api/projects/$p/envs/pr-2", relTok, Tgz.dist())
      number = int(relRelease._2, "number")
      deploy = (tok: String, t: String) =>
        call(
          e,
          Method.POST,
          s"/api/projects/$p/deployments",
          tok,
          Some(Json.obj("release" -> number.asJson, "target" -> t.asJson))
        )
      staging <- deploy(relTok, "staging")
      prod <- deploy(relTok, "production")
      prDeploy <- deploy(prTok, "staging")
      prCancel <- call(e, Method.POST, s"/api/projects/$p/deployments/${int(staging._2, "number")}/cancel", prTok)
      prDelete <- call(e, Method.DELETE, s"/api/projects/$p/envs/pr-1", relTok)
      list <- callAsSession(e, Method.GET, s"/api/projects/$p/tokens", cookie)
    } yield {
      assertEquals(pr._1, Status.Created, pr._2.noSpaces)
      assertEquals(pr._2.hcursor.downField("info").get[List[String]]("scopes"), Right(List("preview")))
      assertEquals(code(bad), ErrorCode.DeployTokenScopeInvalid.code)
      assertEquals(code(gwScope), ErrorCode.DeployTokenScopeInvalid.code) // 入口だけのトークンは sweka が発行するものだけ
      assertEquals(code(badPrefix), ErrorCode.DeployTokenScopeInvalid.code)
      assertEquals(prEnv._1, Status.Ok, prEnv._2.noSpaces)
      assertEquals(code(prMain), ErrorCode.TokenScopeMissing.code) // 名前の頭が合わない環境は扱えない
      assertEquals(code(prRelease), ErrorCode.TokenScopeMissing.code) // preview だけではリリースを作れない
      assertEquals(relRelease._1, Status.Created, relRelease._2.noSpaces)
      assertEquals(code(relEnv), ErrorCode.TokenScopeMissing.code)
      assertEquals(staging._1, Status.Created, staging._2.noSpaces)
      assertEquals(code(prod), ErrorCode.TokenScopeMissing.code) // deploy:staging では production に依頼できない
      assertEquals(code(prDeploy), ErrorCode.TokenScopeMissing.code)
      assertEquals(code(prCancel), ErrorCode.TokenScopeMissing.code)
      assertEquals(code(prDelete), ErrorCode.TokenScopeMissing.code)
      val rows = list._2.asArray.getOrElse(Vector.empty)
      assert(rows.exists(j => str(j, "name") == "pr" && str(j, "envPrefix") == "pr-"), list._2.noSpaces)
    }
  }

  withDb("入口だけのトークン: 1 つの環境だけを通り、API は使えない. 一覧には出ない") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "入口の人")
      (p, token) <- setup(e, root)
      _ <- put(e, s"/api/projects/$p/envs/pr-1", token, Tgz.dist())
      _ <- put(e, s"/api/projects/$p/envs/pr-2", token, Tgz.dist())
      gw <- call(e, Method.POST, s"/api/projects/$p/envs/pr-1/gateway-token", token)
      gwTok = str(gw._2, "token")
      via = (env: String) =>
        e.gateway.app(e.app, null).run(
          Request[IO](
            Method.GET,
            uri"/healthz"
          ).putHeaders("Host" -> s"$env--$p.pv.example.com", "X-Sweka-Token" -> gwTok)
        )
      one <- via("pr-1")
      two <- via("pr-2")
      api <- call(e, Method.GET, s"/api/projects/$p/envs", gwTok)
      deploy <- put(e, s"/api/projects/$p/envs/pr-1", gwTok, Tgz.dist())
      cookie <- session(e, root)
      list <- callAsSession(e, Method.GET, s"/api/projects/$p/tokens", cookie)
    } yield {
      assertEquals(gw._1, Status.Created, gw._2.noSpaces)
      assertEquals(one.status, Status.Ok)
      assertEquals(two.status, Status.Forbidden)
      assertEquals(code(api), ErrorCode.TokenScopeMissing.code)
      assertEquals(code(deploy), ErrorCode.TokenScopeMissing.code)
      assertEquals(list._2.asArray.map(_.size), Some(1)) // setup のトークンだけ
    }
  }

  withDb("承認の設定: 承認を弱める変更と配置先の削除は、画面のセッションで直近にログインした人だけ") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "設定の人")
      (p, _) <- setup(e, root)
      rootKey <- key(e, root)
      fresh <- session(e, root)
      stale <- oldSession(e, xa, root)
      _ <- target(e, p, fresh, "production", Json.obj("twoPerson" -> true.asJson))
      tp = s"/api/projects/$p/targets/production"
      off = Some(Json.obj("requiresApproval" -> false.asJson))
      offByKey <- call(e, Method.PATCH, tp, rootKey, off)
      twoByKey <- call(e, Method.PATCH, tp, rootKey, Some(Json.obj("twoPerson" -> false.asJson)))
      keepByKey <- call(e, Method.PATCH, tp, rootKey, Some(Json.obj("requiresApproval" -> true.asJson)))
      offByStale <- callAsSession(e, Method.PATCH, tp, stale, off)
      deleteByKey <- call(e, Method.DELETE, s"/api/projects/$p/targets/production", rootKey)
      deleteByStale <- callAsSession(e, Method.DELETE, s"/api/projects/$p/targets/production", stale)
      offByFresh <- callAsSession(e, Method.PATCH, tp, fresh, off)
      other <- newUser(e.users, "管理者にされる人")
      adminByKey <-
        call(e, Method.PATCH, s"/api/admin/users/${other.id}", rootKey, Some(Json.obj("isAdmin" -> true.asJson)))
      adminByStale <-
        callAsSession(e, Method.PATCH, s"/api/admin/users/${other.id}", stale, Some(Json.obj("isAdmin" -> true.asJson)))
      adminByFresh <-
        callAsSession(e, Method.PATCH, s"/api/admin/users/${other.id}", fresh, Some(Json.obj("isAdmin" -> true.asJson)))
    } yield {
      assertEquals(code(offByKey), ErrorCode.SessionOnly.code)
      assertEquals(code(twoByKey), ErrorCode.SessionOnly.code)
      assertEquals(keepByKey._1, Status.Ok, keepByKey._2.noSpaces) // 弱めない変更は API キーでもよい
      assertEquals(code(offByStale), ErrorCode.ReauthRequired.code)
      assertEquals(code(deleteByKey), ErrorCode.SessionOnly.code)
      assertEquals(code(deleteByStale), ErrorCode.ReauthRequired.code)
      assertEquals(offByFresh._1, Status.Ok, offByFresh._2.noSpaces)
      assertEquals(code(adminByKey), ErrorCode.SessionOnly.code)
      assertEquals(code(adminByStale), ErrorCode.ReauthRequired.code)
      assertEquals(adminByFresh._1, Status.NoContent)
    }
  }

  withDb("2 人の目: トークンで依頼したものは、トークンを発行した人の依頼とみなす") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "トークンを発行した人")
      (p, token) <- setup(e, root)
      cookie <- session(e, root)
      _ <- target(e, p, cookie, "production", Json.obj("twoPerson" -> true.asJson))
      rel <- put(e, s"/api/projects/$p/releases?sha=a", token, Tgz.dist())
      req <- call(
        e,
        Method.POST,
        s"/api/projects/$p/deployments",
        token,
        Some(Json.obj("release" -> int(rel._2, "number").asJson, "target" -> "production".asJson))
      )
      self <- callAsSession(e, Method.POST, s"/api/projects/$p/deployments/${int(req._2, "number")}/approve", cookie)
    } yield assertEquals(code(self), ErrorCode.SelfApproval.code)
  }

  withDb("外向きの通信: 環境から内部のアドレスへ届く・確かめられないなら、配布を断る") { xa =>
    for {
      open <- env(xa, reach = Some(true))
      unknown <- env(xa, reach = None)
      closed <- env(xa)
      root <- admin(closed, "外向きの人")
      (p1, t1) <- setup(open, root)
      (p2, t2) <- setup(unknown, root)
      (p3, t3) <- setup(closed, root)
      r1 <- put(open, s"/api/projects/$p1/envs/main", t1, Tgz.dist())
      r2 <- put(unknown, s"/api/projects/$p2/envs/main", t2, Tgz.dist())
      r3 <- put(closed, s"/api/projects/$p3/envs/main", t3, Tgz.dist())
      _ <- put(closed, s"/api/projects/$p3/envs/main", t3, Tgz.dist())
    } yield {
      assertEquals(code(r1), ErrorCode.PreviewEgressOpen.code)
      assertEquals(code(r2), ErrorCode.PreviewEgressOpen.code)
      assertEquals(r3._1, Status.Ok, r3._2.noSpaces)
      assertEquals(closed.podman.probes.toArray.toList, List(("10.0.0.5", 5432))) // 確かめた結果は覚える
    }
  }

  withDb("S3 の鍵: 環境用の鍵が無ければ preview.s3 の配布を断る（開発で許したときだけ sweka の鍵を渡す）") { xa =>
    for {
      none <- env(xa, previewKey = None)
      shared <- env(xa, previewKey = None, shareS3Key = true)
      root <- admin(none, "鍵の人")
      (p1, t1) <- setup(none, root)
      (p2, t2) <- setup(shared, root)
      r1 <- put(none, s"/api/projects/$p1/envs/main", t1, Tgz.dist())
      r2 <- put(shared, s"/api/projects/$p2/envs/main", t2, Tgz.dist())
      envRow <- shared.projects.envByNames(p2, "main").map(_.get)
      envFile <- IO.blocking(Files.readString(shared.podman.containers.get(EnvNames.app(envRow.id)).envFile.get))
    } yield {
      assertEquals(r1._1, Status.UnprocessableContent)
      assert(str(r1._2, "env", "message").contains("PREVIEW_S3_ACCESS_KEY"), r1._2.noSpaces)
      assertEquals(r2._1, Status.Ok, r2._2.noSpaces)
      assert(envFile.contains("S3_ACCESS_KEY=sweka-key\n"), envFile)
    }
  }

  withDb("後片付け: 失敗した版の展開先は残さない. 名前の決まりに合わないボリュームは消さない") { xa =>
    for {
      e <- env(xa, failApp = true)
      root <- admin(e, "片付けの人")
      (p, token) <- setup(e, root)
      r <- put(e, s"/api/projects/$p/envs/main", token, Tgz.dist())
      envRow <- e.projects.envByNames(p, "main").map(_.get)
      dir = e.podman.containers.get(EnvNames.app(envRow.id)).mounts.head.takeWhile(_ != ':')
      left <- IO.blocking(Files.exists(java.nio.file.Path.of(dir)))
      stray = s"sweka-${UUID.randomUUID()}-pg"
      _ <- e.podman.ensureVolume("sweka-data") *> e.podman.ensureVolume(stray)
      runtime = new EnvRuntime(e.podman, e.buckets, PreviewConfig("pv.example.com"), (_, _) => IO.pure(None))
      cleanup = new EnvCleanup(e.projects, e.podman, e.buckets, PreviewConfig("pv.example.com"), null, runtime)
      _ <- cleanup.removeOrphans(startup = false)
    } yield {
      assertEquals(str(r._2, "env", "status"), "failed")
      assert(!left, dir)
      assert(e.podman.volumesMade.containsKey("sweka-data"))
      assert(!e.podman.volumesMade.containsKey(stray))
      assert(e.podman.volumesMade.containsKey(EnvNames.pgVolume(envRow.id))) // DB にある環境のものは残す
    }
  }

  withDb("ログアウト: 本体でログアウトしたら、その人の入口のセッションも消える") { xa =>
    for {
      e <- env(xa)
      u <- newUser(e.users, "ログアウトの人")
      main = Crypto.randomToken()
      _ <- e.users.createSession(Crypto.sha256(main), u.id, java.time.Instant.now().plusSeconds(3600))
      gwHash = Crypto.sha256(Crypto.randomToken())
      _ <- e.users.createSession(gwHash, u.id, java.time.Instant.now().plusSeconds(3600), gateway = true)
      before <- e.users.findSession(gwHash, java.time.Instant.now(), gateway = true)
      _ <- e.users.deleteSession(Crypto.sha256(main))
      after <- e.users.findSession(gwHash, java.time.Instant.now(), gateway = true)
    } yield {
      assert(before.isDefined)
      assertEquals(after, None)
    }
  }

  test("env_sql: 文は 1 つだけ（文字列・コメント・ドル記号の引用の中の ; は数えない）") {
    assert(EnvSql.single("select 1"))
    assert(EnvSql.single("select 1;  \n"))
    assert(EnvSql.single("select ';' as x, \"a;b\" from t -- ;\n where y = $$;$$"))
    assert(EnvSql.single("select 'it''s'; "))
    assert(!EnvSql.single("set statement_timeout = 0; select pg_sleep(100)"))
    assert(!EnvSql.single("select 1; select 2"))
    assert(!EnvSql.single("select 'unterminated; select 2"))
    assert(!EnvSql.single("select $tag$ x; select 2"))
  }

  test("Cookie の名前: https では __Host- を付ける") {
    val secure = ApiConfig(Set.empty, cookieSecure = true, "https://sweka.example.com")
    assertEquals(secure.sessionCookieName, "__Host-sweka_session")
    assertEquals(secure.loginStateCookieName, "__Host-sweka_login_state")
    // __Host- の Cookie は Path=/・Secure でないとブラウザが保存しない
    val state = secure.loginStateCookie.set("s")
    assertEquals(state.path, Some("/"))
    assert(state.secure)
    assertEquals(secure.loginStateCookie.expired.path, Some("/"))
    assertEquals(cfg.sessionCookieName, "sweka_session")
  }
}
