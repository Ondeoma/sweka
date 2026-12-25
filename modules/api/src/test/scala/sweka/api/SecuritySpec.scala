package sweka.api

import cats.effect.*
import cats.syntax.all.*
import doobie.implicits.*
import doobie.postgres.implicits.*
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
      runtime = new EnvRuntime(e.podman, e.buckets, PreviewConfig("pv.example.com"), (_, _, _) => IO.pure(None))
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

  withDb("中継: 入口だけが知る値を中継に確かめさせ、アプリには渡さない. 古い版の環境は次の配布で作る") { xa =>
    def header(r: Request[IO], n: String) = r.headers.get(org.typelevel.ci.CIString(n)).map(_.toList.map(_.value))
    for {
      e <- env(xa)
      root <- admin(e, "中継の人")
      (p, token) <- setup(e, root)
      _ <- put(e, s"/api/projects/$p/envs/main", token, Tgz.dist())
      _ <- put(e, s"/api/projects/$p/envs/old", token, Tgz.dist())
      main <- e.projects.envByNames(p, "main").map(_.get)
      secret = main.relaySecret.getOrElse(fail("中継の乱数がありません"))
      relay = e.podman.containers.get(EnvNames.relay(main.id))
      relayFile <- IO.blocking(Files.readString(relay.envFile.get))
      appFile <- IO.blocking(Files.readString(e.podman.containers.get(EnvNames.app(main.id)).envFile.get))
      probed <- e.probed.get
      // 入口: 利用者が付けた X-Sweka-Relay は捨て、入口の値と Connection: close を付ける
      gw = (env: String, r: Request[IO]) =>
        e.gateway.app(e.app, null).run(r.putHeaders("Host" -> s"$env--$p.pv.example.com"))
      _ <- gw("main", Request[IO](Method.GET, uri"/").putHeaders("X-Sweka-Token" -> token, "X-Sweka-Relay" -> "forged"))
      // 古い版で作った環境（値が無い）: 入口は値を付けない（中継が確かめず、アプリに届いてしまうため）
      old <- e.projects.envByNames(p, "old").map(_.get)
      _ <- sql"update env set relay_secret_enc = null where id = ${old.id}".update.run.transact(xa)
      _ <- gw("old", Request[IO](Method.GET, uri"/").putHeaders("X-Sweka-Token" -> token))
      seen <- e.upstream.get
      // 次の配布で作り、中継も作り直す
      _ <- put(e, s"/api/projects/$p/envs/old", token, Tgz.dist())
      again <- e.projects.envByNames(p, "old").map(_.get)
      oldRelayFile <- IO.blocking(Files.readString(e.podman.containers.get(EnvNames.relay(old.id)).envFile.get))
      sameMain <- e.projects.ensureRelaySecret(main.id)
      stored <- sql"select relay_secret_enc from env where id = ${main.id}".query[Option[String]].unique.transact(xa)
    } yield {
      // 中継: コマンドは Relay.command. 値そのものは持たず、SHA-256 だけを環境変数のファイルで持つ
      assertEquals(relay.command, Relay.command(8090))
      assert(!relay.command.exists(_.contains(secret)))
      assertEquals(relayFile, s"${Relay.DigestVar}=${Relay.digest(secret)}\n")
      assert(Relay.digest(secret).matches("[0-9a-f]{64}"))
      // アプリには値もハッシュも渡さない
      assert(!appFile.contains(secret) && !appFile.contains(Relay.digest(secret)), appFile)
      // health の確認も値を付ける
      assert(probed.contains(secret), probed.toString)
      val toMain = seen(seen.length - 2)
      assertEquals(header(toMain, "X-Sweka-Relay"), Some(List(secret)))
      assertEquals(header(toMain, "Connection"), Some(List("close")))
      val toOld = seen.last
      assertEquals(header(toOld, "X-Sweka-Relay"), None)
      assertEquals(header(toOld, "Connection"), None)
      assert(again.relaySecret.isDefined && again.relaySecret != old.relaySecret)
      assertEquals(oldRelayFile, s"${Relay.DigestVar}=${Relay.digest(again.relaySecret.get)}\n")
      // 同じ環境なら同じ値（入口と中継で食い違わない）. DB には暗号文だけ
      assertEquals(sameMain, secret)
      assert(stored.exists(s => s.startsWith(testBox.currentPrefix) && !s.contains(secret)), stored.toString)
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

  withDb("セッションには ID トークンではなく要る項目だけを持つ・前の版が持った ID トークンでもアプリの一覧が読める") { xa =>
    val b64 = (s: String) => java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(s.getBytes("UTF-8"))
    val payload = Json.obj(
      "iss" -> "https://idp.example".asJson,
      "aud" -> "sweka".asJson,
      "sub" -> "u1".asJson,
      "email" -> "u1@example.com".asJson,
      "name" -> "項目の人".asJson,
      "sbirds_apps" -> Json.obj("stui" -> "チャット".asJson)
    )
    val jwt = s"${b64("""{"alg":"RS256"}""")}.${b64(payload.noSpaces)}.sig"
    for {
      e <- env(xa)
      u <- newUser(e.users, "項目の人")
      sess = new SessionAuth(e.users, e.projects, cfg)
      ck <-
        sess.issue(u, Some(sbirds.auth.LoginResult(sbirds.auth.Identity("u1", None, "項目の人", Nil), jwt).sessionClaims))
      hash = Crypto.sha256(ck.content)
      cr = Request[IO](Method.GET, uri"/api/me").addCookie(cfg.cookieName, ck.content)
      stored <- sql"select sso_claims from session where token_hash = $hash".query[Option[String]].unique.transact(xa)
      keys = stored.flatMap(io.circe.parser.parse(_).toOption).flatMap(_.asObject).map(_.keys.toSet)
      _ = assertEquals(keys, Some(Set("iss", "aud", "sub", "sbirds_apps")))
      _ = assert(!stored.exists(s => s.contains("email") || s.contains(".sig")), stored)
      names <- sess.appNames(cr)
      _ = assertEquals(names.get("stui"), Some("チャット"))
      _ = assertEquals(names.get("_sso:aud"), Some("sweka"))
      // 前の版のセッション（ID トークンそのもの）でも同じに読める
      _ <- sql"update session set sso_claims = $jwt where token_hash = $hash".update.run.transact(xa)
      old <- sess.appNames(cr)
      _ = assertEquals(old, names)
      // ログアウトでセッションが消える
      _ <- sess.revoke(cr)
      left <- sql"select count(*) from session where token_hash = $hash".query[Long].unique.transact(xa)
      _ = assertEquals(left, 0L)
    } yield ()
  }

  withDb("IdP で止める: 画面・入口のセッションを消し、API キーを断る. 何度呼んでも同じで、戻すとキーはそのまま使える") { xa =>
    for {
      e <- env(xa)
      h = new IdpUserEvents(e.users)
      u <- newUser(e.users, "IdP で外す人")
      k <- key(e, u)
      ck <- session(e, u)
      gwHash = Crypto.sha256(Crypto.randomToken())
      _ <- e.users.createSession(gwHash, u.id, java.time.Instant.now().plusSeconds(3600), gateway = true)
      before <- (call(e, Method.GET, "/api/me", k), callAsSession(e, Method.GET, "/api/me", ck)).tupled
      mark = sql"select idp_revoked_at from app_user where id = ${u.id}".query[Option[java.time.Instant]].unique
      _ <- h.revoked(u.sub, "disabled")
      first <- mark.transact(xa)
      // 2 回目（送り直し・照らし合わせ）でも同じ結果. 時刻は最初のまま
      _ <- h.revoked(u.sub, "access_removed")
      second <- mark.transact(xa)
      during <- (call(e, Method.GET, "/api/me", k), callAsSession(e, Method.GET, "/api/me", ck)).tupled
      gw <- e.users.findSession(gwHash, java.time.Instant.now(), gateway = true)
      all <- e.users.list(Some("IdP で外す人"), includeDisabled = true)
      candidates <- e.users.list(Some("IdP で外す人"), includeDisabled = false)
      _ <- h.restored(u.sub) *> h.restored(u.sub)
      after <- (call(e, Method.GET, "/api/me", k), callAsSession(e, Method.GET, "/api/me", ck)).tupled
      // 知らない sub は何もしない
      _ <- h.revoked("sruru:nobody", "deleted") *> h.restored("sruru:nobody")
    } yield {
      assertEquals((before._1._1, before._2._1), (Status.Ok, Status.Ok))
      assert(first.isDefined && first == second)
      assertEquals((during._1._1, during._2._1), (Status.Unauthorized, Status.Unauthorized))
      assertEquals(gw, None)
      assert(all.exists(x => x.id == u.id && x.idpRevoked && !x.disabled))
      assert(!candidates.exists(_.id == u.id))
      // キーはそのまま使える. 消したセッションは戻らない
      assertEquals((after._1._1, after._2._1), (Status.Ok, Status.Unauthorized))
    }
  }

  withDb("IdP で戻しても管理者の無効は残り、ログインに成功すると IdP で止めた印が外れる") { xa =>
    for {
      e <- env(xa)
      h = new IdpUserEvents(e.users)
      a <- newUser(e.users, "管理者が無効にした人")
      _ <- e.users.update(a.id, None, Some(true))
      _ <- h.revoked(a.sub, "disabled") *> h.restored(a.sub)
      a2 <- e.users.find(a.id)
      b <- newUser(e.users, "ログインで戻る人")
      _ <- h.revoked(b.sub, "consent_revoked")
      b2 <- e.users.upsert(b.sub, b.name, b.email, None)
      mark <- sql"select idp_revoked_at, idp_revoked_reason from app_user where id = ${b.id}"
        .query[(Option[java.time.Instant], Option[String])].unique.transact(xa)
    } yield {
      assert(a2.exists(_.disabled), "IdP で戻すと管理者の無効まで外れます")
      assert(b2.exists(!_.disabled))
      assertEquals(mark, (None, None))
    }
  }

  test("IdP の知らせの受け口: OIDC を使うときだけ /auth/user-events をつなぎ、偽の JWT は 401. 回数の制限で数えない") {
    val oidcCfg =
      sbirds.auth.OidcConfig("https://sruru.example.com", "sweka", "secret", s"${cfg.publicUrl}/auth/callback")
    val handler = new sbirds.auth.UserEventHandler {
      def revoked(sub: String, reason: String) = IO.raiseError(new RuntimeException("呼ばれないはず"))
      def restored(sub: String) = IO.raiseError(new RuntimeException("呼ばれないはず"))
    }
    val req = Request[IO](Method.POST, uri"/auth/user-events").withEntity(UrlForm("user_update_token" -> "not-a-jwt"))
    val limits = sbirds.http.RateLimitConfig(authPerMinute = 1, publicPerMinute = 1)
    for {
      oidc <- sbirds.auth.OidcClient.create(oidcCfg, org.http4s.client.Client.fromHttpApp(HttpApp.notFound[IO]))
      on = Guards(RateLimits(sbirds.http.UserEventRoutes.optional(Some(oidc), handler), limits), cfg).orNotFound
      rs <- List.fill(3)(on.run(req)).sequence
      off <- Guards(sbirds.http.UserEventRoutes.optional(None, handler), cfg).orNotFound.run(req)
    } yield {
      assertEquals(rs.map(_.status), List.fill(3)(Status.Unauthorized))
      assertEquals(off.status, Status.NotFound)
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

  withDb("値の変更の知らせで、名前・メールアドレス・画像をログインを待たずに合わせる") { xa =>
    val users = new sweka.db.UserStore(xa)
    newUser(users, "名前を変える人").flatMap(u => sbirds.testkit.IdpUpdatedCheck(xa, new IdpUserEvents(users), u.sub))
  }
}
