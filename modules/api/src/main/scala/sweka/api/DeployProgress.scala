package sweka.api

import cats.effect.*
import cats.syntax.all.*
import sbirds.links.StuiMessage
import sweka.core.*
import sweka.db.*
import sweka.shared.*

/** デプロイの進行: 承認済みのものを始める・次へ進める・stui に知らせる（依頼・承認・取り消し・agent の報告から呼ぶ）. */
private[api] final class DeployProgress(projects: ProjectService,
                                        deploys: DeployStore,
                                        notifier: Notifier,
                                        publicUrl: String) {

  /** 承認済みにしたデプロイを始める（同じ配置先で待っている古い承認済みのものは置き換える）. */
  def launch(p: Project, t: Target, row: DeploymentRow): IO[Unit] =
    IO.realTimeInstant.flatMap(now => deploys.supersede(t.id, row.d.id, row.d.number, now)) *> advance(t)

  /** 配置先で次のデプロイを始め、始めたものを知らせる. */
  def advance(t: Target): IO[Unit] =
    IO.realTimeInstant.flatMap(deploys.startNext(t.id, _)).flatMap(_.traverse_ { id =>
      deploys.deploymentById(id).flatMap(_.traverse_ { row =>
        projects.byId(row.d.projectId).flatMap(_.traverse_(p =>
          if row.d.status == DeployState.Failed then
            announce(p, t, row, s"失敗: r${row.release.number} を ${t.name} へ（${row.message.getOrElse("")}）")
          else announce(p, t, row, s"開始: r${row.release.number} を ${t.name} へ")
        ))
      })
    })

  /** 定期的に: 承認済みで待っているデプロイを始める（agent の問い合わせでも始めるので、取りこぼしの手当て）. */
  def advanceAll: IO[Unit] =
    deploys.targetsWithApproved.flatMap(_.traverse_(id => deploys.targetById(id).flatMap(_.traverse_(advance))))

  /** stui に知らせる（配置先に受信 Webhook があるときだけ）. */
  def announce(p: Project, t: Target, row: DeploymentRow, text: String): IO[Unit] =
    t.stuiHook.traverse_(h =>
      notifier.send(
        h,
        StuiMessage(
          s"${p.name} #${row.d.number}: $text",
          row.release.sha.fold("")(s => s"コミット `${s.take(12)}`"),
          s"${publicUrl.stripSuffix("/")}${Paths.deployment(p.name, row.d.number)}"
        )
      )
    )
}
