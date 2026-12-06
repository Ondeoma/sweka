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

/** 認証済みの利用者。isAdmin はシステム管理者（ADMIN_GROUPS の所属、または画面で管理者にしたユーザー）。 */
final case class AuthSession(user: User, groups: List[Group], isAdmin: Boolean, via: AuthVia = AuthVia.Session) {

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

  def scopeStrings: List[String] = via match {
    case AuthVia.ApiKey(_, s) => s.toList.map(_.asString).sorted
    case _ => List("read", "write")
  }
}

/** プロジェクト（1 つのサービス・リポジトリ）. repo は spiwakawaka のリポジトリ（<名前空間>/<名前>. 空なら Webhook のリポジトリを確かめない）. */
final case class Project(id: UUID, name: String, repo: String, hookSecret: Option[String], createdAt: Instant)

/** デプロイトークン（CI 用. 1 つのプロジェクトに属し、配布・環境の削除・入口の通過だけができる）. */
final case class DeployToken(id: UUID, projectId: UUID, name: String)

/**
 * 環境. hostPort は pod のアプリのポートを出す 127.0.0.1 のポート. secret は作るときの乱数（${random}・DB のパスワードの元. 入れ替えても変えない）.
 * spec は最後に受け取った deploy.yml（JSON. ポート・health・postgres・s3 を後で使う）.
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
                     lastAccessAt: Option[Instant]) {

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

  /** 記録に残す名前（人はユーザー名、トークンは「トークン: 名前」）. */
  def label: String = this match {
    case Person(s) => s.user.name
    case Token(t) => s"トークン: ${t.name}"
  }

  /** 更新系の操作ができるか（人の read スコープのキーは不可. デプロイトークンは配布・削除ができる）. */
  def canWrite: Boolean = this match {
    case Person(s) => s.canWrite
    case Token(_) => true
  }
}
