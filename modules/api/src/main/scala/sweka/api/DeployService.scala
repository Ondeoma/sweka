package sweka.api

import cats.effect.*
import sweka.core.*
import sweka.db.*
import sweka.shared.*

/**
 * デプロイの窓口: 配置先・ノード（agent）・デプロイ（依頼・承認・取り消し）と、agent への指示・agent からの報告.
 * sweka は記録・承認・指示だけを持つ. 配置先の機械の操作は agent が行い、sweka は本番の秘密も、本番の機械への権限も持たない.
 *
 * 中身は段階ごとに分けてある: 配置先とノード（DeployTargets）・依頼と承認（DeployRequests）・
 * 進行と知らせ（DeployProgress）・agent とのやりとり（DeployAgent）. ここではまとめて見せるだけ.
 */
final class DeployService(projects: ProjectService,
                          deploys: DeployStore,
                          releases: ReleaseService,
                          activity: ActivityStore,
                          notifier: Notifier,
                          publicUrl: String) {

  private val progress = new DeployProgress(projects, deploys, notifier, publicUrl)
  private val targetOps = new DeployTargets(deploys, activity)
  private val requests = new DeployRequests(projects, deploys, activity, progress)
  private val agent = new DeployAgent(projects, deploys, releases, activity, progress)

  export targetOps.{
    createNode, createTarget, deleteNode, deleteTarget, regenerateNodeToken, target, targets, updateTarget
  }
  export requests.{approve, approveMany, cancel, get, list, pendingAll, request}
  export progress.advanceAll
  export agent.{download, nodeOf, poll, report}
}
