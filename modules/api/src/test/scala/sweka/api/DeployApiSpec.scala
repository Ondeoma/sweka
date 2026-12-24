package sweka.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.headers.Authorization
import sweka.core.*

import java.security.MessageDigest

/** デプロイの窓口（リリース・配置先・承認・agent）を、ルートを通して確かめる（DB が要る. S3・通知は偽物）. */
class DeployApiSpec extends ApiFixtures {

  private def sha256(b: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(b).map(x => f"${x & 0xff}%02x").mkString

  private def int(j: Json, k: String): Int = j.hcursor.get[Int](k).getOrElse(fail(s"$k がありません: ${j.noSpaces}"))

  private def agentPoll(e: TestEnv, token: String, current: Option[String] = None): IO[(Status, Json)] =
    call(
      e,
      Method.POST,
      "/api/agent/poll",
      token,
      Some(Json.obj("current" -> current.asJson, "version" -> "test".asJson))
    )

  private def agentReport(e: TestEnv, token: String, deployment: String, ok: Boolean, rolledBack: Boolean = false) =
    call(
      e,
      Method.POST,
      "/api/agent/report",
      token,
      Some(Json.obj(
        "deployment" -> deployment.asJson,
        "ok" -> ok.asJson,
        "rolledBack" -> rolledBack.asJson,
        "message" -> Option.unless(ok)("health が通りません").asJson
      ))
    )

  private def download(e: TestEnv, token: String, release: String): IO[(Status, Array[Byte])] =
    e.app.run(
      Request[IO](Method.GET, Uri.unsafeFromString(s"/api/agent/releases/$release"))
        .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))
    ).flatMap(r => r.body.compile.to(Array).map(r.status -> _))

  /** 配置先とノードを作る（ノードのトークンは画面のセッションからだけ発行できる）. ノードのトークンを返す. */
  private def target(e: TestEnv, p: String, cookie: String, name: String, nodes: List[String], body: Json = Json.obj())
    : IO[List[String]] =
    for {
      t <- callAsSession(
        e,
        Method.POST,
        s"/api/projects/$p/targets",
        cookie,
        Some(body.deepMerge(Json.obj("name" -> name.asJson)))
      )
      _ = assertEquals(t._1, Status.Created, t._2.noSpaces)
      tokens <- nodes.traverse(n =>
        callAsSession(
          e,
          Method.POST,
          s"/api/projects/$p/targets/$name/nodes",
          cookie,
          Some(Json.obj("name" -> n.asJson))
        )
          .map(r => str(r._2, "token"))
      )
    } yield tokens

  private def release(e: TestEnv, p: String, token: String, tag: String): IO[(Int, String)] =
    put(e, s"/api/projects/$p/releases?sha=$tag", token, Tgz.dist(tag = tag)).map(r =>
      (int(r._2, "number"), str(r._2, "id"))
    )

  private def request(e: TestEnv, p: String, key: String, release: Int, target: String): IO[(Status, Json)] =
    call(
      e,
      Method.POST,
      s"/api/projects/$p/deployments",
      key,
      Some(Json.obj("release" -> release.asJson, "target" -> target.asJson))
    )

  private def deployment(e: TestEnv, p: String, key: String, n: Int): IO[Json] =
    call(e, Method.GET, s"/api/projects/$p/deployments/$n", key).map(_._2)

  withDb("リリース: PUT で作り、同じ中身は同じリリース. 誤りは 400. プレビュー環境の今の版（受け取ったもの）からも作れる") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "リリースする人")
      (p, token) <- setup(e, root)
      v1 = Tgz.dist(tag = "v1")
      first <- put(e, s"/api/projects/$p/releases?sha=abc&ref=main", token, v1)
      again <- put(e, s"/api/projects/$p/releases", token, v1)
      second <- put(e, s"/api/projects/$p/releases", token, Tgz.dist(tag = "v2"))
      bad <- put(e, s"/api/projects/$p/releases", token, Tgz("lib/app.jar" -> "x"))
      escape <- put(
        e,
        s"/api/projects/$p/releases",
        token,
        Tgz(".sbirds/deploy.yml" -> "main: a.B\nport: 8090\n", "../x" -> "")
      )
      previewBytes = Tgz.dist(tag = "preview")
      _ <- put(e, s"/api/projects/$p/envs/main?sha=fedcba", token, previewBytes)
      fromEnv <- call(e, Method.POST, s"/api/projects/$p/envs/main/release", token)
      list <- call(e, Method.GET, s"/api/projects/$p/releases", token)
    } yield {
      assertEquals(first._1, Status.Created, first._2.noSpaces)
      assertEquals((int(first._2, "number"), str(first._2, "sha"), str(first._2, "main")), (1, "abc", "skea.app.Main"))
      assertEquals(again._1, Status.Ok)
      assertEquals(int(again._2, "number"), 1)
      assertEquals(int(second._2, "number"), 2)
      assertEquals(bad._1, Status.BadRequest)
      assert(str(bad._2, "error").contains("deploy.yml"), bad._2.noSpaces)
      assertEquals(escape._1, Status.BadRequest)
      assertEquals(fromEnv._1, Status.Created, fromEnv._2.noSpaces)
      // 確かめたもの（プレビューで受け取ったもの）と同じ中身をリリースにする
      assertEquals(str(fromEnv._2, "sha256"), sha256(previewBytes))
      assertEquals((str(fromEnv._2, "sourceEnv"), str(fromEnv._2, "sha")), ("main", "fedcba"))
      assertEquals(list._2.asArray.map(_.size), Some(3))
      assertEquals(e.buckets.objects.size, 3)
    }
  }

  withDb("承認: production は承認待ち. API キー・デプロイトークン・MCP では承認できない. 2 人の目では依頼した本人は承認できない") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "依頼する人")
      other <- newUser(e.users, "承認する人")
      (p, token) <- setup(e, root)
      rootKey <- key(e, root)
      rootCookie <- session(e, root)
      otherCookie <- session(e, other)
      // 管理者の入れ替えは、画面のセッションで直近にログインした人だけ（API キーでは断る）
      adminsByKey <- call(
        e,
        Method.PUT,
        s"/api/projects/$p/admins",
        rootKey,
        Some(Json.obj("userIds" -> List(root.id, other.id).asJson))
      )
      _ <- callAsSession(
        e,
        Method.PUT,
        s"/api/projects/$p/admins",
        rootCookie,
        Some(Json.obj("userIds" -> List(root.id, other.id).asJson))
      )
      nodeByKey <-
        call(e, Method.POST, s"/api/projects/$p/targets", rootKey, Some(Json.obj("name" -> "production".asJson)))
          .flatMap(_ =>
            call(
              e,
              Method.POST,
              s"/api/projects/$p/targets/production/nodes",
              rootKey,
              Some(Json.obj("name" -> "app1".asJson))
            )
          )
      _ <- callAsSession(
        e,
        Method.PATCH,
        s"/api/projects/$p/targets/production",
        rootCookie,
        Some(Json.obj("twoPerson" -> true.asJson))
      )
      _ <- callAsSession(
        e,
        Method.POST,
        s"/api/projects/$p/targets/production/nodes",
        rootCookie,
        Some(Json.obj("name" -> "app1".asJson))
      )
      (r1, _) <- release(e, p, token, "v1")
      req <- request(e, p, rootKey, r1, "production")
      n = int(req._2, "number")
      // 環境の一覧（プロジェクトの一覧）に、承認待ちのデプロイの数が出る
      projects <- callAsSession(e, Method.GET, "/api/projects", rootCookie)
      byKey <- call(e, Method.POST, s"/api/projects/$p/deployments/$n/approve", rootKey)
      byToken <- call(e, Method.POST, s"/api/projects/$p/deployments/$n/approve", token)
      bySelf <- callAsSession(e, Method.POST, s"/api/projects/$p/deployments/$n/approve", rootCookie)
      viewOther <- callAsSession(e, Method.GET, s"/api/projects/$p/deployments/$n", otherCookie)
      // Cookie だけ（Origin も画面のヘッダーも無い curl など）では承認できない
      byCookieOnly <- run(
        e,
        Request[IO](Method.POST, Uri.unsafeFromString(s"/api/projects/$p/deployments/$n/approve"))
          .putHeaders("Cookie" -> s"${cfg.sessionCookieName}=$otherCookie")
      )
      // Cookie に、形の違う Authorization を添えても、Cookie のセッションとしては扱わない
      byCookieAndBasic <- run(
        e,
        Request[IO](Method.POST, Uri.unsafeFromString(s"/api/projects/$p/deployments/$n/approve"))
          .putHeaders("Cookie" -> s"${cfg.sessionCookieName}=$otherCookie", "Authorization" -> "Basic eDp5")
      )
      byOther <- callAsSession(e, Method.POST, s"/api/projects/$p/deployments/$n/approve", otherCookie)
      mcp <- call(
        e,
        Method.POST,
        "/mcp",
        rootKey,
        Some(Json.obj(
          "jsonrpc" -> "2.0".asJson,
          "id" -> 1.asJson,
          "method" -> "tools/call".asJson,
          "params" -> Json.obj(
            "name" -> "request_deploy".asJson,
            "arguments" -> Json.obj("project" -> p.asJson, "release" -> r1.asJson, "target" -> "production".asJson)
          )
        ))
      )
      list <- call(e, Method.GET, s"/api/projects/$p/deployments?target=production", token)
    } yield {
      assertEquals(str(adminsByKey._2, "code"), ErrorCode.SessionOnly.code)
      assertEquals(nodeByKey._1, Status.Forbidden) // ノードのトークンは画面のセッションからだけ
      assertEquals(req._1, Status.Created, req._2.noSpaces)
      assertEquals(str(req._2, "status"), "pending")
      assertEquals(
        projects._2.asArray.flatMap(_.find(j => str(j, "name") == p)).map(int(_, "pending")),
        Some(1),
        projects._2.noSpaces
      )
      assertEquals(byKey._1, Status.Forbidden)
      assertEquals(str(byKey._2, "code"), ErrorCode.ApproveSessionOnly.code)
      assertEquals(byToken._1, Status.Forbidden)
      assertEquals(str(bySelf._2, "code"), ErrorCode.SelfApproval.code)
      assertEquals(viewOther._2.hcursor.get[Boolean]("canApprove"), Right(true))
      assertEquals(byCookieOnly._1, Status.Forbidden)
      assertEquals(str(byCookieOnly._2, "code"), ErrorCode.CrossSiteRequest.code)
      // Bearer 以外（Basic など）を添えても、Cookie があれば CSRF の確かめを飛ばさない
      assertEquals(byCookieAndBasic._1, Status.Forbidden)
      assertEquals(str(byCookieAndBasic._2, "code"), ErrorCode.CrossSiteRequest.code)
      assertEquals(byOther._1, Status.Ok, byOther._2.noSpaces)
      assertEquals(str(byOther._2, "status"), "running")
      assertEquals(str(byOther._2, "approvedBy"), "承認する人")
      assert(mcp._2.noSpaces.contains("承認待ち"), mcp._2.noSpaces)
      assertEquals(list._2.asArray.map(_.map(str(_, "status"))), Some(Vector("pending", "running")))
    }
  }

  withDb("まとめて承認: プロジェクトをまたいで承認待ちを一覧し、選んだものを承認する. 画面のセッションからだけ. 承認できないものは理由を返す") {
    xa =>
      for {
        e <- env(xa)
        root <- admin(e, "まとめる人")
        (p1, t1) <- setup(e, root)
        (p2, t2) <- setup(e, root)
        rootKey <- key(e, root)
        cookie <- session(e, root)
        _ <- target(e, p1, cookie, "production", List("app1"))
        _ <- target(e, p2, cookie, "production", List("app1"))
        (r1, _) <- release(e, p1, t1, "v1")
        (r2, _) <- release(e, p2, t2, "v1")
        n1 <- request(e, p1, rootKey, r1, "production").map(r => int(r._2, "number"))
        n2 <- request(e, p2, rootKey, r2, "production").map(r => int(r._2, "number"))
        before <- callAsSession(e, Method.GET, "/api/deployments/pending", cookie)
        byKey <- call(
          e,
          Method.POST,
          "/api/deployments/approve",
          rootKey,
          Some(Json.obj("items" -> List(Json.obj("project" -> p1.asJson, "number" -> n1.asJson)).asJson))
        )
        empty <-
          callAsSession(e, Method.POST, "/api/deployments/approve", cookie, Some(Json.obj("items" -> Json.arr())))
        items = List(p1 -> n1, p2 -> n2, p1 -> 999).map((p, n) => Json.obj("project" -> p.asJson, "number" -> n.asJson))
        res <-
          callAsSession(e, Method.POST, "/api/deployments/approve", cookie, Some(Json.obj("items" -> items.asJson)))
        d1 <- deployment(e, p1, rootKey, n1)
        after <- callAsSession(e, Method.GET, "/api/deployments/pending", cookie)
      } yield {
        def mine(j: Json) =
          j.asArray.getOrElse(Vector.empty).filter(x => Set(p1, p2)(str(x, "project")))
        assertEquals(
          mine(before._2).map(x => (str(x, "project"), int(x, "number"), x.hcursor.get[Boolean]("canApprove"))),
          Vector((p1, n1, Right(true)), (p2, n2, Right(true))).sortBy(_._1),
          before._2.noSpaces
        )
        assertEquals(byKey._1, Status.Forbidden)
        assertEquals(str(byKey._2, "code"), ErrorCode.ApproveSessionOnly.code)
        assertEquals(empty._1, Status.BadRequest)
        assertEquals(str(empty._2, "code"), ErrorCode.ApproveManyInvalid.code)
        assertEquals(res._1, Status.Ok, res._2.noSpaces)
        assertEquals(
          res._2.asArray.map(_.map(x => x.hcursor.get[Boolean]("ok").toOption.get)),
          Some(Vector(true, true, false))
        )
        assertEquals(
          res._2.asArray.flatMap(_.last.hcursor.get[String]("message").toOption),
          Some(ErrorCode.DeploymentNotFound.message)
        )
        assertEquals(str(d1, "status"), "running")
        assertEquals(mine(after._2), Vector.empty)
      }
  }

  withDb("ノードは 1 台ずつ進む. agent のトークンは自分のノードの指示・報告・取り出しだけ. 失敗したら置き終えたノードを戻す") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "運用する人")
      (p, token) <- setup(e, root)
      cookie <- session(e, root)
      tokens <- target(
        e,
        p,
        cookie,
        "staging",
        List("app1", "app2"),
        Json.obj("stuiHook" -> "https://stui.example.com/hooks/abc".asJson)
      )
      (ta, tb) = (tokens(0), tokens(1))
      (r1, id1) <- release(e, p, token, "v1")
      req <- request(e, p, token, r1, "staging")
      dep = str(req._2, "id")
      waitB <- agentPoll(e, tb)
      goA <- agentPoll(e, ta)
      dlB <- download(e, tb, id1)
      dlA <- download(e, ta, id1)
      earlyB <- agentReport(e, tb, dep, ok = true)
      _ <- agentReport(e, ta, dep, ok = true)
      goB <- agentPoll(e, tb, Some(id1))
      _ <- agentReport(e, tb, dep, ok = true)
      done <- deployment(e, p, token, int(req._2, "number"))
      targets <- call(e, Method.GET, s"/api/projects/$p/targets", token)
      agentAsApi <- call(e, Method.GET, s"/api/projects/$p/targets", ta)
      tokenAsAgent <- agentPoll(e, token)
      // 2 回目: 2 台目で失敗 → 1 台目を戻す
      (r2, id2) <- release(e, p, token, "v2")
      req2 <- request(e, p, token, r2, "staging")
      dep2 = str(req2._2, "id")
      _ <- agentPoll(e, ta).flatMap(_ => agentReport(e, ta, dep2, ok = true))
      _ <- agentPoll(e, tb).flatMap(_ => agentReport(e, tb, dep2, ok = false, rolledBack = true))
      reverting <- deployment(e, p, token, int(req2._2, "number"))
      revertA <- agentPoll(e, ta)
      _ <- agentReport(e, ta, dep2, ok = true)
      rolled <- deployment(e, p, token, int(req2._2, "number"))
    } yield {
      assertEquals(str(req._2, "status"), "running") // staging は承認なしですぐ始まる
      assertEquals(str(waitB._2, "action"), "none")
      assertEquals(str(goA._2, "action"), "deploy")
      assertEquals(str(goA._2, "release", "id"), id1)
      assertEquals(dlB._1, Status.Forbidden) // 番でないノードは取り出せない
      assertEquals(dlA._1, Status.Ok)
      assertEquals(sha256(dlA._2), str(goA._2, "release", "sha256"))
      assertEquals(earlyB._1, Status.Conflict)
      assertEquals(str(goB._2, "action"), "deploy")
      assertEquals(str(done, "status"), "succeeded")
      assertEquals(
        done.hcursor.downField("steps").as[List[Json]].map(_.map(str(_, "status"))),
        Right(List("succeeded", "succeeded"))
      )
      val t = targets._2.asArray.get.head
      assertEquals(t.hcursor.downField("current").get[Int]("number"), Right(r1))
      assertEquals(
        t.hcursor.downField("nodes").as[List[Json]].map(_.map(n => str(n, "current", "id"))),
        Right(List(id1, id1))
      )
      assertEquals(t.hcursor.get[String]("stuiHook"), Right("https://stui.example.com/…/abc")) // URL（鍵）そのものは返さない
      assertEquals(agentAsApi._1, Status.Unauthorized)
      assertEquals(tokenAsAgent._1, Status.Unauthorized)
      assertEquals((str(reverting, "status"), reverting.hcursor.get[Boolean]("rollback")), ("running", Right(true)))
      assertEquals((str(revertA._2, "action"), str(revertA._2, "release", "id")), ("revert", id1))
      assertEquals(str(rolled, "status"), "rolled_back")
      assertEquals(
        rolled.hcursor.downField("steps").as[List[Json]].map(_.map(str(_, "status"))),
        Right(List("reverted", "rolled_back"))
      )
      val sent = e.notifier.sent.toArray.toList.map(_.toString)
      assert(sent.exists(_.contains("成功")) && sent.exists(_.contains("切り戻し済み")), sent)
    }
  }

  withDb("同じ配置先で動くのは 1 つだけ. 待っている古い承認済みは新しいものに置き換え、取り消すと次が始まる") { xa =>
    for {
      e <- env(xa)
      root <- admin(e, "並べる人")
      (p, token) <- setup(e, root)
      cookie <- session(e, root)
      _ <- target(e, p, cookie, "staging", List("app1"))
      (r1, _) <- release(e, p, token, "v1")
      (r2, _) <- release(e, p, token, "v2")
      (r3, _) <- release(e, p, token, "v3")
      a <- request(e, p, token, r1, "staging")
      b <- request(e, p, token, r2, "staging")
      c <- request(e, p, token, r3, "staging")
      bAfter <- deployment(e, p, token, int(b._2, "number"))
      cancelA <- call(e, Method.POST, s"/api/projects/$p/deployments/${int(a._2, "number")}/cancel", token)
      cAfter <- deployment(e, p, token, int(c._2, "number"))
      cancelAgain <- call(e, Method.POST, s"/api/projects/$p/deployments/${int(a._2, "number")}/cancel", token)
      noNodes <-
        callAsSession(e, Method.POST, s"/api/projects/$p/targets", cookie, Some(Json.obj("name" -> "empty".asJson)))
          .flatMap(_ => request(e, p, token, r1, "empty"))
      deleteBusy <- callAsSession(e, Method.DELETE, s"/api/projects/$p/targets/staging", cookie)
    } yield {
      assertEquals(str(a._2, "status"), "running")
      assertEquals(str(b._2, "status"), "approved")
      assertEquals(str(bAfter, "status"), "cancelled") // 新しい c に置き換えた
      assertEquals(str(cancelA._2, "status"), "cancelled")
      assertEquals(str(cAfter, "status"), "running")
      assertEquals(cancelAgain._1, Status.Conflict)
      assertEquals(str(noNodes._2, "code"), ErrorCode.TargetNoNodes.code)
      assertEquals(deleteBusy._1, Status.Conflict)
    }
  }

  withDb("ほかの機械の podman（PODMAN_REMOTE）: 配布物は確かめた中身を版のボリュームに入れて載せる") { xa =>
    for {
      e <- env(xa, remote = true)
      root <- admin(e, "遠くに置く人")
      (p, token) <- setup(e, root)
      r <- put(e, s"/api/projects/$p/envs/main", token, Tgz.dist())
      envRow <- e.projects.envByNames(p, "main").map(_.get)
    } yield {
      assertEquals(r._1, Status.Ok, r._2.noSpaces)
      val app = e.podman.containers.get(EnvNames.app(envRow.id))
      val vol = EnvNames.distVolume(envRow.id, envRow.version.get)
      assertEquals(app.mounts, List(s"$vol:/app:ro"))
      assert(e.podman.imported.containsKey(vol))
    }
  }

  withDb("秘密の値: 配置先の stui の URL は伏せて返し、伏せたまま保存すると今の URL のまま. 起動のときに平文・v1 の値を v2 にし、同じ値として使う") {
    xa =>
      import doobie.implicits.*
      import doobie.postgres.implicits.*
      val hook = "https://stui.example.com/hooks/tok-12345678"
      val masked = "https://stui.example.com/…5678"
      def encOf(table: String, col: String, id: java.util.UUID): IO[Option[String]] =
        (doobie.Fragment.const(s"select $col from $table") ++ fr"where id = $id").query[Option[String]].unique.transact(
          xa
        )
      for {
        e <- env(xa)
        root <- admin(e, "秘密を移す人")
        (p, token) <- setup(e, root)
        cookie <- session(e, root)
        _ <- target(e, p, cookie, "staging", List("app1"), Json.obj("stuiHook" -> hook.asJson))
        proj <- e.projects.find(p).map(_.get)
        t <- e.deploys.target(proj.id, "staging").map(_.get)
        listed <- call(e, Method.GET, s"/api/projects/$p/targets", token)
        patched <- callAsSession(
          e,
          Method.PATCH,
          s"/api/projects/$p/targets/staging",
          cookie,
          Some(Json.obj("stuiHook" -> masked.asJson))
        )
        kept <- e.deploys.targetById(t.id).map(_.flatMap(_.stuiHook))
        // 前の形にする: プロジェクトの秘密と環境の乱数は平文、配置先の URL は v1
        used <- e.projects.usedPorts
        port = Iterator.continually(30000 + scala.util.Random.nextInt(10000)).find(!used(_)).get
        envId <- e.projects.createEnv(proj.id, "pr-old", port, "x", "人", 100000, 5)
          .map(_.toOption.flatten.get)
        _ <- sql"update project set hook_secret = 'plain-hook', hook_secret_enc = null where id = ${proj.id}".update.run
          .transact(xa)
        _ <- sql"update env set secret = 'plain-random', secret_enc = null where id = $envId".update.run.transact(xa)
        _ <- sql"update deploy_target set stui_hook = null, stui_hook_enc = ${v1(hook)} where id = ${t.id}".update.run
          .transact(xa)
        lock = new sbirds.db.JobLock(xa, "secret-test")
        _ <- StoredSecrets.run(xa, lock, testBox)
        encs <- List(
          ("project", "hook_secret_enc", proj.id),
          ("env", "secret_enc", envId),
          ("deploy_target", "stui_hook_enc", t.id)
        )
          .traverse(encOf.tupled)
        plains <- List(("project", "hook_secret", proj.id), ("env", "secret", envId)).traverse(encOf.tupled)
        found <- e.projects.findById(proj.id)
        envRow <- e.projects.envById(envId)
        target2 <- e.deploys.targetById(t.id)
        // 何度動かしても同じ
        _ <- StoredSecrets.run(xa, lock, testBox)
        again <- encOf("deploy_target", "stui_hook_enc", t.id)
      } yield {
        assertEquals(
          listed._2.asArray.flatMap(_.headOption).map(_.hcursor.get[String]("stuiHook")),
          Some(Right(masked))
        )
        assertEquals(patched._1, Status.Ok)
        assertEquals(kept, Some(hook))
        encs.foreach(x => assert(x.exists(_.startsWith(testBox.currentPrefix)), x))
        assertEquals(plains, List(None, None))
        assertEquals(found.flatMap(_.hookSecret), Some("plain-hook"))
        assertEquals(envRow.map(_.secret), Some("plain-random"))
        assertEquals(target2.flatMap(_.stuiHook), Some(hook))
        assertEquals(again, encs(2))
      }
  }
}
