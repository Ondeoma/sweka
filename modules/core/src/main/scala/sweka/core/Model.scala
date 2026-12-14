package sweka.core

import java.time.Instant
import java.util.UUID

/** UUID として読めれば Some（読めなければ None）。 */
def uuidOpt(s: String): Option[UUID] = scala.util.Try(UUID.fromString(s.trim)).toOption

/** APIキーのスコープ（read: 見る、write: 環境を作る・消すなど）。 */
enum Scope {
  case Read, Write
}

object Scope {
  def parse(s: String): Option[Scope] = s.trim.toLowerCase match {
    case "read" => Some(Read)
    case "write" => Some(Write)
    case _ => None
  }
  extension (s: Scope) {
    def asString: String = s match {
      case Read => "read"
      case Write => "write"
    }
  }
}

final case class User(id: UUID,
                      sub: String,
                      name: String,
                      email: Option[String],
                      avatarUrl: Option[String],
                      isAdmin: Boolean,
                      disabled: Boolean,
                      timezone: String)
final case class Group(id: UUID, name: String)

/** 認証手段。 */
enum AuthVia {
  case Session

  /** 人の APIキー。scopes はキーのスコープ。 */
  case ApiKey(
    id: UUID,
    scopes: Set[Scope])
}

/**
 * 認証済みの利用者。isAdmin はシステム管理者（ADMIN_GROUPS の所属、または画面で管理者にしたユーザー）。
 * loginAt は画面のセッションを作った時刻（ログインした時刻. API キーでは None）。
 */
final case class AuthSession(user: User,
                             groups: List[Group],
                             isAdmin: Boolean,
                             via: AuthVia = AuthVia.Session,
                             loginAt: Option[Instant] = None) {

  /** 更新系の操作ができるか（read スコープだけのキーは不可）。 */
  def canWrite: Boolean = via match {
    case AuthVia.ApiKey(_, scopes) => scopes.contains(Scope.Write)
    case _ => true
  }

  /** システム管理の操作ができるか。 */
  def canAdmin: Boolean = isAdmin

  def viaString: String = via match {
    case AuthVia.Session => "web"
    case _: AuthVia.ApiKey => "api"
  }

  def isSession: Boolean = via == AuthVia.Session

  /** 画面のセッションで、within のあいだにログインしたか（承認の設定など、弱めると困る操作の前に確かめる）。 */
  def recentLogin(now: Instant, within: java.time.Duration): Boolean =
    isSession && loginAt.exists(t => !t.isBefore(now.minus(within)))

  def scopeStrings: List[String] = via match {
    case AuthVia.ApiKey(_, s) => s.toList.map(_.asString).sorted
    case _ => List("read", "write")
  }
}

/** プロジェクト（1 つのサービス・リポジトリ）. repo は spiwakawaka のリポジトリ（<名前空間>/<名前>. 空なら Webhook のリポジトリを確かめない）. */
final case class Project(id: UUID, name: String, repo: String, hookSecret: Option[String], createdAt: Instant)

/**
 * デプロイトークンの範囲（スコープ）.
 * Preview: 環境の配布・削除・入口の通過. Release: リリースを作る. Deploy: デプロイの依頼・取り消し（target が None ならすべての配置先）.
 * Gateway: 入口の通過だけ（1 つの環境に結び付けた短命のトークン. smoke などに渡す）.
 */
enum DeployScope {
  case Preview, Release, Gateway
  case Deploy(target: Option[String])

  def asString: String = this match {
    case Preview => "preview"
    case Release => "release"
    case Gateway => "gateway"
    case Deploy(None) => "deploy"
    case Deploy(Some(t)) => s"deploy:$t"
  }
}

object DeployScope {

  /** 文字列から（deploy:<配置先> の配置先は名前の決まりを確かめる）. */
  def parse(s: String): Option[DeployScope] = s.trim.toLowerCase match {
    case "preview" => Some(Preview)
    case "release" => Some(Release)
    case "gateway" => Some(Gateway)
    case "deploy" => Some(Deploy(None))
    case d if d.startsWith("deploy:") && sweka.shared.Rules.targetName(d.drop(7)) => Some(Deploy(Some(d.drop(7))))
    case _ => None
  }

  /** 発行するときに選べるもの（gateway は sweka が発行する短命のトークンだけ）. */
  def issuable(s: DeployScope): Boolean = s != Gateway
}

/**
 * デプロイトークン（CI 用. 1 つのプロジェクトに属し、scopes の操作だけができる）.
 * envPrefix があれば、その頭の名前の環境だけ. envName があれば、その環境だけ（入口の短命のトークン）.
 * createdBy は発行した人（2 人の目では、トークンで依頼したものを発行した人の依頼とみなす）.
 */
final case class DeployToken(id: UUID,
                             projectId: UUID,
                             name: String,
                             scopes: Set[DeployScope] = Set(DeployScope.Preview),
                             envPrefix: Option[String] = None,
                             envName: Option[String] = None,
                             createdBy: Option[UUID] = None) {

  /** 環境の名前が、このトークンの絞り込みに合うか. */
  def envAllowed(env: String): Boolean = envName.forall(_ == env) && envPrefix.forall(env.startsWith)

  /** プロジェクトの情報・リリース・デプロイを見られるか（入口だけのトークンは不可）. */
  def canView: Boolean = scopes.exists(_ != DeployScope.Gateway)

  def canPreview(env: String): Boolean = scopes(DeployScope.Preview) && envAllowed(env)

  def canRelease: Boolean = scopes(DeployScope.Release)

  /** その配置先へのデプロイを依頼・取り消しできるか. */
  def canRollout(target: String): Boolean =
    scopes(DeployScope.Deploy(None)) || scopes(DeployScope.Deploy(Some(target)))

  def canRolloutAny: Boolean = scopes.exists {
    case DeployScope.Deploy(_) => true
    case _ => false
  }

  /** 入口を通れるか（自分のプロジェクトの、絞り込みに合う環境だけ）. */
  def canPass(env: String): Boolean = (scopes(DeployScope.Preview) || scopes(DeployScope.Gateway)) && envAllowed(env)
}

/**
 * 環境. hostPort は pod のアプリのポートを出す 127.0.0.1 のポート. secret は作るときの乱数（${random}・DB のパスワードの元. 入れ替えても変えない）.
 * spec は最後に受け取った deploy.yml（JSON. ポート・health・postgres・s3 を後で使う）.
 * relaySecret は入口だけが知る乱数（pod の中の中継が、入口から来た要求かを確かめる. アプリには渡さない）.
 * None は古い版で作った環境で、次の配布のときに作る（それまでの中継は確かめない）.
 */
final case class Env(id: UUID,
                     projectId: UUID,
                     project: String,
                     name: String,
                     status: String,
                     hostPort: Int,
                     secret: String,
                     version: Option[String],
                     sha: Option[String],
                     ref: Option[String],
                     message: Option[String],
                     spec: Option[DeploySpec],
                     createdAt: Instant,
                     deployedAt: Option[Instant],
                     lastAccessAt: Option[Instant],
                     relaySecret: Option[String] = None) {

  /** 最後に使われた時刻（配布・入口の利用のうち新しいほう）. */
  def lastUsed: Instant = (deployedAt.toList ++ lastAccessAt.toList :+ createdAt).max
}

/** API の呼び出し元: 人（セッション・人の API キー）か、プロジェクトのデプロイトークン. */
enum Caller {
  case Person(s: AuthSession)
  case Token(t: DeployToken)

  /** 監査ログの via. */
  def via: String = this match {
    case Person(s) => s.viaString
    case Token(_) => "token"
  }

  def userId: Option[UUID] = this match {
    case Person(s) => Some(s.user.id)
    case Token(_) => None
  }

  /** 更新系の操作ができるか（人の read スコープのキー・入口だけのトークンは不可. 細かい範囲は API が確かめる）. */
  def canWrite: Boolean = this match {
    case Person(s) => s.canWrite
    case Token(t) => t.canView
  }

  /** 依頼した人（2 人の目の判定に使う. トークンなら、そのトークンを発行した人）. */
  def requester: Option[UUID] = this match {
    case Person(s) => Some(s.user.id)
    case Token(t) => t.createdBy
  }

  /** 記録に残す名前（人はユーザー名、トークンは「トークン: 名前」）. */
  def label: String = this match {
    case Person(s) => s.user.name
    case Token(t) => s"トークン: ${t.name}"
  }

}
