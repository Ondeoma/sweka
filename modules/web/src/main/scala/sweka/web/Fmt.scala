package sweka.web

import sweka.shared.*

import io.github.ondeoma.scalactive.routes.Router

import scala.scalajs.js

/** 表示の補助. */
object Fmt {

  // 日時の表示（2026/11/15 09:30・「3分前」）は sbirds-lib
  export sbirds.web.Dates.{ago, dateTime}

  /** アイコン（parts/Avatar）に出す人. */
  def person(u: UserBrief): Person = Person(u.id.toString, u.name, u.avatarUrl)

  private val actions = Map(
    "auth.login" -> "ログイン",
    "auth.denied" -> "ログインの拒否",
    "user.update" -> "ユーザーの変更",
    "api_key.create" -> "APIキーの発行",
    "api_key.revoke" -> "APIキーの失効",
    "project.create" -> "プロジェクトの作成",
    "project.update" -> "プロジェクトの変更",
    "project.delete" -> "プロジェクトの削除",
    "project.admins" -> "管理者の変更",
    "token.create" -> "デプロイトークンの発行",
    "token.revoke" -> "デプロイトークンの失効",
    "hook.secret" -> "Webhook の秘密の作り直し",
    "hook.clear" -> "Webhook の秘密の削除",
    "env.create" -> "環境の作成",
    "env.deploy" -> "配布",
    "env.failed" -> "配布の失敗",
    "env.delete" -> "環境の削除",
    "release.create" -> "リリースの作成",
    "target.create" -> "配置先の作成",
    "target.update" -> "配置先の変更",
    "target.delete" -> "配置先の削除",
    "node.create" -> "ノードの追加",
    "node.token" -> "ノードのトークンの作り直し",
    "node.delete" -> "ノードの削除",
    "deploy.request" -> "デプロイの依頼",
    "deploy.approve" -> "デプロイの承認",
    "deploy.cancel" -> "デプロイの取り消し",
    "deploy.node" -> "ノードへの配置",
    "deploy.node_failed" -> "ノードへの配置の失敗"
  )

  /** 監査ログの操作の名前（知らないものはそのまま）. */
  def action(a: String): String = actions.getOrElse(a, a)

  /** 監査ログの経路. */
  def via(v: String): String = v match {
    case "web" => "画面"
    case "api" => "APIキー"
    case "token" => "デプロイトークン"
    case "hook" => "Webhook"
    case "system" => "システム"
    case "agent" => "agent"
    case x => x
  }

  /** 有効期限の表示と、付ける badge のクラス（過ぎた・14日以内なら知らせる）. */
  def expiry(e: Option[Timestamp]): (String, String) = e match {
    case None => ("無期限", "")
    case Some(t) =>
      val d = (t.toDate.getTime() - js.Date.now()) / 86400000.0
      if (d < 0) ("期限切れ", "badge danger")
      else if (d < 14) (s"あと ${math.ceil(d).toInt} 日", "badge warn")
      else (dateTime(t), "")
  }
}

/** 環境の状態の表示. */
object EnvState {
  def label(status: String): String = status match {
    case EnvStatus.Ready => "動いています"
    case EnvStatus.Deploying => "配布中"
    case EnvStatus.Failed => "失敗"
    case x => x
  }

  def badge(status: String): String = status match {
    case EnvStatus.Ready => "badge ok"
    case EnvStatus.Deploying => "badge warn"
    case _ => "badge danger"
  }
}

/** デプロイ・ノードの手順の状態の表示. */
object DeployLabel {
  def state(s: String): String = s match {
    case DeployState.Pending => "承認待ち"
    case DeployState.Approved => "承認済み（待機中）"
    case DeployState.Running => "実行中"
    case DeployState.Succeeded => "成功"
    case DeployState.Failed => "失敗"
    case DeployState.RolledBack => "切り戻し済み"
    case DeployState.Cancelled => "取り消し"
    case x => x
  }

  def badge(s: String): String = s match {
    case DeployState.Succeeded => "badge ok"
    case DeployState.Pending | DeployState.Approved | DeployState.Running => "badge warn"
    case DeployState.Cancelled => "badge"
    case _ => "badge danger"
  }

  def step(s: String): String = s match {
    case StepState.Waiting => "待ち"
    case StepState.Running => "配置中"
    case StepState.Succeeded => "成功"
    case StepState.Failed => "失敗"
    case StepState.RolledBack => "失敗（前の版に戻した）"
    case StepState.Reverting => "前の版に戻し中"
    case StepState.Reverted => "前の版に戻した"
    case StepState.Skipped => "飛ばした"
    case x => x
  }

  def stepBadge(s: String): String = s match {
    case StepState.Succeeded => "badge ok"
    case StepState.Running | StepState.Reverting | StepState.Waiting => "badge warn"
    case StepState.Skipped | StepState.Reverted => "badge"
    case _ => "badge danger"
  }

  def release(r: ReleaseRef): String = s"r${r.number}" + r.sha.fold("")(s => s" (${s.take(8)})")

  /** ノードが最後に見えてから 2 分を過ぎたか（agent が止まっているかもしれない）. */
  def stale(n: NodeDto): Boolean = n.lastSeenAt.forall(t => js.Date.now() - t.toDate.getTime() > 120000)
}

/** 配置先を選んでデプロイを依頼する（リリースの一覧・環境の詳細で使う）. 依頼したらデプロイの画面へ. */
object RequestDeploy {

  def apply(project: String, release: ReleaseDto): Unit =
    Toasts.report(Api.targets(project)) {
      case Nil => Toasts.show("配置先がありません。デプロイの画面の「配置先」で作ってください", error = true)
      case ts =>
        val choices = ts.map(t => t.name -> (t.name + (if (t.requiresApproval) "（承認が要ります）" else "")))
        Dialog.choose(s"r${release.number} をどこへ置きますか？", choices, ok = "依頼する", radio = true) { target =>
          Toasts.report(Api.requestDeploy(project, release.number, target)) { d =>
            Toasts.show(
              if (d.status == DeployState.Pending) s"#${d.number} を依頼しました。承認を待っています"
              else s"#${d.number} を始めました"
            )
            Router.go(Paths.deployment(project, d.number))
          }
        }
    }
}
