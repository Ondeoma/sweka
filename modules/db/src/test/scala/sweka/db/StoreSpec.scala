package sweka.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import munit.CatsEffectSuite
import sweka.core.*

import java.util.UUID

/** DB を使うテストの共通部分。TEST_DATABASE_URL がなければ飛ばす（例: jdbc:postgresql://localhost:54470/sweka_test）。 */
trait DbSuite extends CatsEffectSuite {

  private val cfg: Option[DbConfig] = sys.env.get("TEST_DATABASE_URL").map(url =>
    DbConfig(
      url,
      sys.env.getOrElse("TEST_DATABASE_USER", "sweka"),
      sys.env.getOrElse("TEST_DATABASE_PASSWORD", "sweka")
    )
  )

  private val xaFixture = ResourceSuiteLocalFixture(
    "xa",
    cfg.fold(Resource.eval(IO.raiseError[doobie.Transactor[IO]](new RuntimeException("no db"))))(c =>
      Resource.eval(Database.migrate(c)) *> Database.transactor(c)
    )
  )

  override def munitFixtures = if cfg.isDefined then List(xaFixture) else Nil

  protected def withDb(name: String)(body: doobie.Transactor[IO] => IO[Unit]): Unit =
    test(name) {
      if cfg.isEmpty then IO(assume(false, "TEST_DATABASE_URL が未設定")) else body(xaFixture())
    }

  /** 秘密の値の暗号化の鍵（APP_SECRET）. */
  protected val testSecret = "store-spec-app-secret-0123456789abcdef"
  protected val testBox = new sbirds.auth.SecretBox(testSecret, "sweka-secret-box:")

  /** 前の形式（v1: 鍵は SHA-256(salt + APP_SECRET)、AAD なし）の暗号文を作る（書き直しを確かめるため）. */
  protected def v1(plain: String): String = {
    import javax.crypto.Cipher
    import javax.crypto.spec.{GCMParameterSpec, SecretKeySpec}
    val key =
      java.security.MessageDigest.getInstance("SHA-256").digest(("sweka-secret-box:" + testSecret).getBytes("UTF-8"))
    val iv = new Array[Byte](12)
    new java.security.SecureRandom().nextBytes(iv)
    val c = Cipher.getInstance("AES/GCM/NoPadding")
    c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv))
    "v1:" + java.util.Base64.getEncoder.encodeToString(iv ++ c.doFinal(plain.getBytes("UTF-8")))
  }

  protected def newUser(users: UserStore, name: String, avatar: Option[String] = None): IO[User] =
    users.upsert(s"test:${UUID.randomUUID()}", name, Some(s"${UUID.randomUUID()}@example.com"), avatar).map(_.get)
}

class StoreSpec extends DbSuite {

  withDb("ユーザー: IdP のアイコンを写し、外されたら外す") { xa =>
    val users = new UserStore(xa)
    val sub = s"test:${UUID.randomUUID()}"
    for {
      a <- users.upsert(sub, "山田", None, Some("https://idp.example/avatars/1.png")).map(_.get)
      _ = assertEquals(a.avatarUrl, Some("https://idp.example/avatars/1.png"))
      b <- users.upsert(sub, "山田 太郎", None, Some("https://idp.example/avatars/2.png")).map(_.get)
      _ = assertEquals((b.id, b.name, b.avatarUrl), (a.id, "山田 太郎", Some("https://idp.example/avatars/2.png")))
      c <- users.upsert(sub, "山田 太郎", None, None).map(_.get)
      _ = assertEquals(c.avatarUrl, None)
    } yield ()
  }

  withDb("ユーザー: IdP の利用者を先に登録すると候補に出て、ログインしたときに同じ利用者になる") { xa =>
    val users = new UserStore(xa)
    val sub = s"test:${UUID.randomUUID()}"
    val name = s"先に登録${UUID.randomUUID().toString.take(8)}"
    for {
      _ <- users.preRegister(sub, name, Some("pre@example.com"))
      _ <- users.preRegister(sub, "別の名前", None) // すでにあれば何もしない
      found <- users.list(Some(name), includeDisabled = false)
      _ = assertEquals(found.map(u => (u.name, u.lastLoginAt)), List((name, None)))
      u <- users.upsert(sub, name, Some("pre@example.com"), None).map(_.get)
      _ = assertEquals(u.id, found.head.id)
    } yield ()
  }

  private def newProject(store: ProjectStore, owner: User): IO[Project] =
    store.create(s"t${UUID.randomUUID().toString.take(8)}", "ondeoma/test", owner.id).map(_.get)

  private def hash(s: String) = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"))

  withDb("プロジェクト: 作った人が管理者になり、同じ名前は作れない. 管理者の置き換えは知らない人を断る") { xa =>
    val users = new UserStore(xa); val store = new ProjectStore(xa, testBox)
    for {
      a <- newUser(users, "作る人")
      b <- newUser(users, "加える人")
      p <- newProject(store, a)
      dup <- store.create(p.name, "", a.id)
      isA <- store.isAdmin(p.id, a.id)
      isB <- store.isAdmin(p.id, b.id)
      ok <- store.setAdmins(p.id, List(b.id, a.id))
      ng <- store.setAdmins(p.id, List(UUID.randomUUID()))
      admins <- store.admins(p.id)
      listed <- store.list(b.id)
      _ <- store.setHookSecret(p.id, Some("s"))
      found <- store.find(p.name)
    } yield {
      assertEquals(dup, None)
      assert(isA && !isB)
      assert(ok && !ng)
      assertEquals(admins.map(_.name).toSet, Set("作る人", "加える人"))
      assert(listed.exists((x, admin, n, pending) => x.id == p.id && admin && n == 0 && pending == 0))
      assertEquals(found.flatMap(_.hookSecret), Some("s"))
    }
  }

  withDb("秘密の値: Webhook の秘密・環境の乱数・stui の受信 Webhook の URL は v2 で暗号化して持ち、平文を残さない. 別の行に写すと開けない") {
    xa =>
      import doobie.implicits.*
      import doobie.postgres.implicits.*
      val users = new UserStore(xa); val store = new ProjectStore(xa, testBox);
      val deploys = new DeployStore(xa, testBox)
      val hook = "https://stui.example.com/hooks/secret-token-1"
      for {
        u <- newUser(users, "秘密の人")
        p <- newProject(store, u)
        q <- newProject(store, u)
        _ <- store.setHookSecret(p.id, Some("hook-secret-1"))
        port = 20000 + scala.util.Random.nextInt(10000)
        envId <- store.createEnv(p.id, "pr-9", port, "env-random-1", "秘密の人", 100000, 5).map(_.toOption.flatten.get)
        t <- deploys.createTarget(p.id, "staging", false, false, Some(hook)).map(_.get)
        (hp, he) <- sql"select hook_secret, hook_secret_enc from project where id = ${p.id}"
          .query[(Option[String], Option[String])].unique.transact(xa)
        (ep, ee) <- sql"select secret, secret_enc from env where id = $envId"
          .query[(Option[String], Option[String])].unique.transact(xa)
        (tp, te) <- sql"select stui_hook, stui_hook_enc from deploy_target where id = ${t.id}"
          .query[(Option[String], Option[String])].unique.transact(xa)
        found <- store.findById(p.id)
        env <- store.envById(envId)
        target <- deploys.targetById(t.id)
        // 別のプロジェクトに写した暗号文は開けない（無いものとして扱う）
        _ <- sql"update project set hook_secret_enc = $he where id = ${q.id}".update.run.transact(xa)
        copied <- store.findById(q.id)
      } yield {
        assertEquals((hp, ep, tp), (None, None, None))
        List(he, ee, te).foreach(e => assert(e.exists(_.startsWith(testBox.currentPrefix)), e))
        assert(!te.exists(_.contains("secret-token-1")))
        assertEquals(found.flatMap(_.hookSecret), Some("hook-secret-1"))
        assertEquals(env.map(_.secret), Some("env-random-1"))
        assertEquals(target.flatMap(_.stuiHook), Some(hook))
        assertEquals(copied.flatMap(_.hookSecret), None)
      }
  }

  withDb("デプロイトークン: 発行・使用・失効") { xa =>
    val users = new UserStore(xa); val store = new ProjectStore(xa, testBox)
    val now = java.time.Instant.now()
    for {
      u <- newUser(users, "トークンの人")
      p <- newProject(store, u)
      t <- store.createToken(p.id, "ci", "sweka_dt_abc", hash(s"t-${p.id}"), Some(u.id), List("preview"))
      found <- store.findToken(hash(s"t-${p.id}"), now)
      list <- store.tokens(p.id)
      revoked <- store.revokeToken(p.id, t.id)
      after <- store.findToken(hash(s"t-${p.id}"), now)
    } yield {
      assertEquals(found.map(x => (x.id, x.projectId, x.name)), Some((t.id, p.id, "ci")))
      assertEquals(
        list.map(x => (x.name, x.createdBy.map(_.name), x.lastUsedAt.isDefined)),
        List(("ci", Some("トークンの人"), true))
      )
      assert(revoked)
      assertEquals(after, None)
    }
  }

  withDb("環境: 作る・状態を変える・名前で引く・使われない環境を探す. 環境が残っているプロジェクトは消せない") { xa =>
    val users = new UserStore(xa); val store = new ProjectStore(xa, testBox)
    val spec = DeploySpec("skea.app.Main", 8090, preview = PreviewSpec(postgres = true))
    for {
      u <- newUser(users, "環境の人")
      p <- newProject(store, u)
      port = 20000 + scala.util.Random.nextInt(10000)
      id <- store.createEnv(p.id, "pr-1", port, "secret", "環境の人", 100000, 2).map(_.toOption.flatten.get)
      dup <- store.createEnv(p.id, "pr-1", port + 1, "secret", "環境の人", 100000, 2)
      // プロジェクトの上限（2 個）・全体の上限
      second <- store.createEnv(p.id, "pr-2", port + 2, "secret", "環境の人", 100000, 2)
      third <- store.createEnv(p.id, "pr-3", port + 3, "secret", "環境の人", 100000, 2)
      total <- store.createEnv(p.id, "pr-4", port + 4, "secret", "環境の人", 0, 10)
      _ <- second.toOption.flatten.traverse_(store.deleteEnv)
      _ <- store.markDeploying(id, Some("abc"), Some("feature/x"))
      deploying <- store.envById(id)
      now = java.time.Instant.now()
      _ <- store.markReady(id, "v1", spec, now)
      ready <- store.envByNames(p.name, "pr-1")
      _ <- store.markFailed(id, "だめでした", Some("v2"), None, now)
      failed <- store.env(p.id, "pr-1")
      used <- store.usedPorts
      idleNow <- store.idleEnvs(7, now)
      idleLater <- store.idleEnvs(7, now.plusSeconds(8 * 86400))
      _ <- store.touch(id, now.plusSeconds(8 * 86400))
      idleTouched <- store.idleEnvs(7, now.plusSeconds(8 * 86400))
      cannot <- store.delete(p.id)
      _ <- store.deleteEnv(id)
      can <- store.delete(p.id)
    } yield {
      assertEquals(dup, Right(None))
      assert(second.exists(_.isDefined), second.toString)
      assertEquals(third, Left(EnvLimitHit.Project))
      assertEquals(total, Left(EnvLimitHit.Total))
      assertEquals(deploying.map(e => (e.status, e.sha, e.ref)), Some(("deploying", Some("abc"), Some("feature/x"))))
      assertEquals(ready.map(e => (e.status, e.version, e.spec)), Some(("ready", Some("v1"), Some(spec))))
      // 失敗しても、読めた deploy.yml は残す（後始末に使う）
      assertEquals(
        failed.map(e => (e.status, e.message, e.version, e.spec.isDefined)),
        Some(("failed", Some("だめでした"), Some("v2"), true))
      )
      assert(used.contains(port))
      assert(!idleNow.exists(_.id == id))
      assert(idleLater.exists(_.id == id))
      assert(!idleTouched.exists(_.id == id))
      assert(!cannot && can)
    }
  }

  withDb("入口のログインの受け渡し: 1 回だけ、発行したホストでだけ使える") { xa =>
    val users = new UserStore(xa)
    val now = java.time.Instant.now()
    for {
      u <- newUser(users, "入口の人")
      _ <- users.saveGatewayCode(hash(s"a-${u.id}"), u.id, "pr-1--skea.localhost", now.plusSeconds(60))
      _ <- users.saveGatewayCode(hash(s"b-${u.id}"), u.id, "pr-1--skea.localhost", now.plusSeconds(60))
      _ <- users.saveGatewayCode(hash(s"c-${u.id}"), u.id, "pr-1--skea.localhost", now.minusSeconds(1))
      other <- users.takeGatewayCode(hash(s"a-${u.id}"), "pr-2--skea.localhost", now)
      reused <- users.takeGatewayCode(hash(s"a-${u.id}"), "pr-1--skea.localhost", now)
      ok <- users.takeGatewayCode(hash(s"b-${u.id}"), "pr-1--skea.localhost", now)
      again <- users.takeGatewayCode(hash(s"b-${u.id}"), "pr-1--skea.localhost", now)
      expired <- users.takeGatewayCode(hash(s"c-${u.id}"), "pr-1--skea.localhost", now)
    } yield {
      assertEquals(other, None) // ほかのホストで出されたら、そのコードは捨てる
      assertEquals(reused, None)
      assertEquals(ok, Some(u.id))
      assertEquals(again, None)
      assertEquals(expired, None)
    }
  }
}
