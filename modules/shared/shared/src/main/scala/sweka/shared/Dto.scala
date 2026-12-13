package sweka.shared

import io.circe.*

import java.util.UUID

// バックエンド(JVM)と画面(Scala.js)の両方で使う API の型。
// 日時は Timestamp（JVM では Instant）、日付は "yyyy-MM-dd" の文字列（Scala.js で java.time を使わないため）。

object ApiScope {
  val Read = "read"
  val Write = "write"
  val all: List[String] = List(Read, Write)
}

// ------------------------------------------------------------------ ユーザー

final case class UserBrief(id: UUID, name: String, avatarUrl: Option[String]) derives Encoder.AsObject, Decoder

final case class UserDto(id: UUID,
                         name: String,
                         email: Option[String],
                         avatarUrl: Option[String],
                         isAdmin: Boolean,
                         disabled: Boolean,
                         lastLoginAt: Option[Timestamp],
                         groups: List[String],
                         idpRevoked: Boolean = false) derives Encoder.AsObject, Decoder

final case class MeDto(id: UUID,
                       name: String,
                       email: Option[String],
                       avatarUrl: Option[String],
                       isAdmin: Boolean,
                       timezone: String,
                       via: String,
                       scopes: List[String],
                       appNames: Map[String, String] = Map.empty) derives Encoder.AsObject, Decoder

final case class UpdateUserReq(isAdmin: Option[Boolean], disabled: Option[Boolean]) derives Encoder.AsObject, Decoder

final case class ApiKeyDto(id: UUID,
                           name: String,
                           prefix: String,
                           scopes: List[String],
                           createdAt: Timestamp,
                           expiresAt: Option[Timestamp],
                           lastUsedAt: Option[Timestamp]) derives Encoder.AsObject, Decoder

final case class CreateApiKeyReq(name: String, scopes: List[String], expiresInDays: Option[Int])
  derives Encoder.AsObject, Decoder

final case class CreatedApiKeyDto(key: String, info: ApiKeyDto) derives Encoder.AsObject, Decoder

final case class AuditDto(id: Long,
                          at: Timestamp,
                          actor: Option[UserBrief],
                          via: String,
                          action: String,
                          target: Option[String],
                          detail: Json) derives Encoder.AsObject, Decoder

/** 画面の初期設定. */
final case class ClientConfigDto(devLogin: Boolean, version: String) derives Encoder.AsObject, Decoder

// ------------------------------------------------------------------ プロジェクト

/** canManage は、見ている人がこのプロジェクトの管理者（かシステム管理者）か. pending は承認待ちのデプロイの数. */
final case class ProjectDto(id: UUID,
                            name: String,
                            repo: String,
                            canManage: Boolean,
                            envs: Int,
                            hookSecretSet: Boolean,
                            createdAt: Timestamp,
                            pending: Int = 0) derives Encoder.AsObject, Decoder

final case class CreateProjectReq(name: String, repo: Option[String]) derives Encoder.AsObject, Decoder

final case class UpdateProjectReq(repo: String) derives Encoder.AsObject, Decoder

final case class SetAdminsReq(userIds: List[UUID]) derives Encoder.AsObject, Decoder

/** デプロイトークン. scopes は範囲（preview・release・deploy・deploy:<配置先>）、envPrefix は扱える環境の名前の頭. */
final case class DeployTokenDto(id: UUID,
                                name: String,
                                prefix: String,
                                createdAt: Timestamp,
                                createdBy: Option[UserBrief],
                                lastUsedAt: Option[Timestamp],
                                scopes: List[String] = Nil,
                                envPrefix: Option[String] = None) derives Encoder.AsObject, Decoder

/** 発行の依頼. scopes を省くと preview だけ（プルリクエストの CI に渡してよい範囲）. */
final case class CreateDeployTokenReq(name: String,
                                      scopes: Option[List[String]] = None,
                                      envPrefix: Option[String] = None)
  derives Encoder.AsObject, Decoder

/** 入口だけを通れる短命のトークン（1 つの環境だけ. smoke などに渡す）. */
final case class GatewayTokenDto(token: String, expiresAt: Timestamp) derives Encoder.AsObject, Decoder

final case class CreatedDeployTokenDto(token: String, info: DeployTokenDto) derives Encoder.AsObject, Decoder

/** Webhook の秘密（作り直した直後だけ返す）. */
final case class HookSecretDto(secret: String, url: String) derives Encoder.AsObject, Decoder

// ------------------------------------------------------------------ 環境

/** 環境の状態. */
object EnvStatus {
  val Deploying = "deploying"
  val Ready = "ready"
  val Failed = "failed"
  val all: List[String] = List(Deploying, Ready, Failed)
}

/** 環境. status は deploying・ready・failed. url は入口の URL. main・postgres・s3 は最後に受け取った deploy.yml の中身. */
final case class EnvDto(id: UUID,
                        project: String,
                        name: String,
                        status: String,
                        url: String,
                        version: Option[String],
                        sha: Option[String],
                        ref: Option[String],
                        message: Option[String],
                        main: Option[String],
                        postgres: Boolean,
                        s3: Boolean,
                        createdAt: Timestamp,
                        deployedAt: Option[Timestamp],
                        lastAccessAt: Option[Timestamp]) derives Encoder.AsObject, Decoder

/** 配布の結果. logs はアプリの起動のログの末尾（失敗したときの理由を見るため）. */
final case class DeployResultDto(env: EnvDto, logs: String) derives Encoder.AsObject, Decoder

final case class LogsDto(logs: String) derives Encoder.AsObject, Decoder

final case class SqlReq(sql: String, maxRows: Option[Int] = None) derives Encoder.AsObject, Decoder

/** SQL の結果（CSV. 先頭の行は列の名前）. truncated は行数の上限で切ったか. */
final case class SqlResultDto(csv: String, rows: Int, truncated: Boolean) derives Encoder.AsObject, Decoder

// ------------------------------------------------------------------ デプロイの窓口（リリース・配置先・デプロイ・agent）

/** リリース・デプロイの短い参照（画面の r12 など）. */
final case class ReleaseRef(id: UUID, number: Int, sha: Option[String]) derives Encoder.AsObject, Decoder

/**
 * リリース: 配置先へ置く配布物（tar.gz）. number はプロジェクトの中の番号（r12）. sha256・size は配布物の SHA-256 と大きさ.
 * sourceEnv は元のプレビュー環境（プレビューから昇格したとき）. purged は配布物を片付け済み（もう置けない）.
 */
final case class ReleaseDto(id: UUID,
                            project: String,
                            number: Int,
                            sha: Option[String],
                            ref: Option[String],
                            sha256: String,
                            size: Long,
                            main: String,
                            sourceEnv: Option[String],
                            note: Option[String],
                            createdBy: String,
                            createdAt: Timestamp,
                            purged: Boolean) derives Encoder.AsObject, Decoder

/** 配置先のノード（agent）. current は agent が最後に報告した今の版. lastSeenAt は最後に見えた時刻（ハートビート）. */
final case class NodeDto(id: UUID,
                         name: String,
                         tokenPrefix: Option[String],
                         current: Option[ReleaseRef],
                         currentLabel: Option[String],
                         agentVersion: Option[String],
                         lastSeenAt: Option[Timestamp]) derives Encoder.AsObject, Decoder

/**
 * 配置先（staging・production など）. requiresApproval は承認が要るか、twoPerson は依頼した人以外の承認を求めるか（2 人の目）.
 * stuiHook は stui の受信 Webhook の URL を伏せたもの（`https://ホスト/…末尾 4 文字`. 設定したときだけ. URL そのものは鍵なので返さない）.
 * current は最後に成功したデプロイのリリース.
 */
final case class TargetDto(id: UUID,
                           name: String,
                           requiresApproval: Boolean,
                           twoPerson: Boolean,
                           stuiHook: Option[String],
                           nodes: List[NodeDto],
                           current: Option[ReleaseRef],
                           createdAt: Timestamp) derives Encoder.AsObject, Decoder

/** 配置先を作る・変える. stuiHook は空文字で外す（省くと変えない）. name は作るときだけ使う. */
final case class SaveTargetReq(name: Option[String] = None,
                               requiresApproval: Option[Boolean] = None,
                               twoPerson: Option[Boolean] = None,
                               stuiHook: Option[String] = None) derives Encoder.AsObject, Decoder

final case class CreateNodeReq(name: String) derives Encoder.AsObject, Decoder

/** ノードのトークン（作った・作り直した直後だけ返す）. */
final case class NodeTokenDto(token: String, node: NodeDto) derives Encoder.AsObject, Decoder

/** デプロイの状態. */
object DeployState {
  val Pending = "pending"
  val Approved = "approved"
  val Running = "running"
  val Succeeded = "succeeded"
  val Failed = "failed"
  val RolledBack = "rolled_back"
  val Cancelled = "cancelled"
  val all: List[String] = List(Pending, Approved, Running, Succeeded, Failed, RolledBack, Cancelled)

  /** 終わった（もう変わらない）状態. */
  val finished: Set[String] = Set(Succeeded, Failed, RolledBack, Cancelled)
}

/** デプロイの中の、ノードごとの進み具合. */
object StepState {
  val Waiting = "waiting"
  val Running = "running"
  val Succeeded = "succeeded"
  val Failed = "failed"
  val RolledBack = "rolled_back"
  val Reverting = "reverting"
  val Reverted = "reverted"
  val Skipped = "skipped"
  val all: List[String] = List(Waiting, Running, Succeeded, Failed, RolledBack, Reverting, Reverted, Skipped)
}

final case class StepDto(node: String,
                         position: Int,
                         status: String,
                         message: Option[String],
                         startedAt: Option[Timestamp],
                         finishedAt: Option[Timestamp]) derives Encoder.AsObject, Decoder

/**
 * デプロイ（リリース → 配置先）. number はプロジェクトの中の番号（#12）. rollback は前のノードを戻している途中・戻したか.
 * canApprove は、見ている人が今これを承認できるか（画面のボタン用）. approveHint は承認できない理由（承認待ちのとき）.
 */
final case class DeploymentDto(id: UUID,
                               project: String,
                               number: Int,
                               target: String,
                               release: ReleaseRef,
                               status: String,
                               rollback: Boolean,
                               needsApproval: Boolean,
                               requestedBy: String,
                               requestedVia: String,
                               approvedBy: Option[String],
                               approvedAt: Option[Timestamp],
                               cancelledBy: Option[String],
                               message: Option[String],
                               note: Option[String],
                               createdAt: Timestamp,
                               startedAt: Option[Timestamp],
                               finishedAt: Option[Timestamp],
                               steps: List[StepDto],
                               canApprove: Boolean = false,
                               approveHint: Option[String] = None) derives Encoder.AsObject, Decoder

/** デプロイの依頼. release はリリースの番号、target は配置先の名前. */
final case class RequestDeployReq(release: Int, target: String, note: Option[String] = None)
  derives Encoder.AsObject, Decoder

/** まとめて承認するデプロイ（プロジェクトの名前と番号）. */
final case class DeploymentRef(project: String, number: Int) derives Encoder.AsObject, Decoder

final case class ApproveManyReq(items: List[DeploymentRef]) derives Encoder.AsObject, Decoder

/** まとめて承認した結果（1 件ごと. 承認できなければ message に理由）. */
final case class ApproveResultDto(project: String, number: Int, ok: Boolean, message: Option[String] = None)
  derives Encoder.AsObject, Decoder

/** agent の問い合わせ（ハートビートを兼ねる）. current は今の版（APP_DIR/current が指すリリースの ID）. */
final case class AgentPollReq(current: Option[String], version: Option[String]) derives Encoder.AsObject, Decoder

final case class AgentReleaseDto(id: UUID, number: Int, sha256: String, size: Long, sha: Option[String])
  derives Encoder.AsObject, Decoder

/** agent への指示. action は none（今のまま）・deploy（release を置く）・revert（前の版 release に戻す）. */
final case class AgentAssignmentDto(action: String, deployment: Option[UUID], release: Option[AgentReleaseDto])
  derives Encoder.AsObject, Decoder

object AgentAction {
  val Idle = "none"
  val Deploy = "deploy"
  val Revert = "revert"
}

/** agent の報告. ok は置けたか. rolledBack は失敗したあと前の版に戻せたか. current は報告するときの今の版. */
final case class AgentReportReq(deployment: UUID,
                                ok: Boolean,
                                rolledBack: Boolean = false,
                                message: Option[String] = None,
                                current: Option[String] = None) derives Encoder.AsObject, Decoder

// ------------------------------------------------------------------ 名前の決まり（画面・サーバー・tools/preview.sh で同じものを使う）

object Rules {
  private val ProjectName = "^[a-z][a-z0-9-]{0,29}$".r
  private val EnvName = "^[a-z0-9][a-z0-9-]{0,29}$".r
  private val Repo = "^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$".r
  private val EnvPrefix = "^[a-z0-9][a-z0-9-]{0,28}$".r

  val MaxName = 30

  private def label(s: String): Boolean = !s.contains("--") && !s.endsWith("-")

  /** プロジェクトの名前: 英小文字・数字・ハイフン（先頭は英小文字. -- と末尾の - は不可）、30 文字まで. */
  def projectName(s: String): Boolean = ProjectName.matches(s) && label(s)

  /** 環境の名前: 英小文字・数字・ハイフン（-- と末尾の - は不可）、30 文字まで. ホスト名 <環境>--<プロジェクト> の一部になる. */
  def envName(s: String): Boolean = EnvName.matches(s) && label(s)

  /** 配置先・ノードの名前: 英小文字・数字・ハイフン（先頭は英小文字. -- と末尾の - は不可）、30 文字まで. */
  def targetName(s: String): Boolean = projectName(s)

  /** spiwakawaka のリポジトリ（<名前空間>/<名前>）. 空はリポジトリを確かめない. */
  def repo(s: String): Boolean = s.isEmpty || (s.length <= 200 && Repo.matches(s))

  /** デプロイトークンで絞る環境の名前の頭（例: pr-）: 英小文字・数字・ハイフン（先頭は英小文字か数字. -- は不可）、29 文字まで. */
  def envPrefix(s: String): Boolean = EnvPrefix.matches(s) && !s.contains("--")

  /** プルリクエストの環境の名前. */
  def prEnv(number: Int): String = s"pr-$number"

  /** 環境のホスト名（ポートは含まない）. */
  def host(env: String, project: String, domain: String): String = s"$env--$project.$domain"

  /** ホスト名（ポートは含まない）を（環境, プロジェクト）に分ける. PREVIEW_DOMAIN の直下でなければ None. */
  def parseHost(host: String, domain: String): Option[(String, String)] = {
    val h = host.toLowerCase.stripSuffix(".")
    val suffix = "." + domain.toLowerCase
    Option.when(h.endsWith(suffix))(h.dropRight(suffix.length)).filter(l => !l.contains('.')).flatMap { l =>
      l.indexOf("--") match {
        case -1 => None
        case i =>
          val (e, p) = (l.take(i), l.drop(i + 2))
          Option.when(envName(e) && projectName(p))((e, p))
      }
    }
  }
}

/** 画面の URL. */
object Paths {
  def projectSettings(name: String): String = s"/p/$name/settings"
  def env(project: String, env: String): String = s"/p/$project/e/$env"
  def deploys(project: String): String = s"/p/$project/deploy"
  def deployment(project: String, number: Int): String = s"/p/$project/deploy/$number"
  val approvals: String = "/approvals"
}
