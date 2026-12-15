package sweka.api

import sbirds.auth.Crypto
import sweka.core.uuidOpt

import java.util.UUID

/** 名前の決まり（pod・コンテナ・ボリューム・バケット・展開先）. */
object EnvNames {
  val Prefix = "sweka-"
  val BucketPrefix = "pv-"
  def pod(id: UUID): String = s"$Prefix$id"
  def app(id: UUID): String = s"$Prefix$id-app"
  def pg(id: UUID): String = s"$Prefix$id-pg"
  def relay(id: UUID): String = s"$Prefix$id-relay"
  def pgVolume(id: UUID): String = s"$Prefix$id-pg"

  /** 版ごとの配布物のボリューム（ほかの機械の podman のとき）. */
  def distVolumePrefix(id: UUID): String = s"$Prefix$id-v"
  def distVolume(id: UUID, version: String): String = distVolumePrefix(id) + version

  /** 環境に渡す truststore のボリューム（ほかの機械の podman のとき. 後ろは中身の印. 環境の ID を持たないので残骸と見なさない）. */
  val TrustVolumePrefix = s"${Prefix}trust-"
  def bucket(id: UUID): String = BucketPrefix + id.toString.replace("-", "")

  /** pod・ボリュームの名前から環境の ID. */
  def idOf(name: String): Option[UUID] =
    Option.when(name.startsWith(Prefix))(name.drop(Prefix.length).take(36)).flatMap(uuidOpt)

  def idOfBucket(name: String): Option[UUID] =
    Option.when(
      name.startsWith(BucketPrefix) && name.length == BucketPrefix.length + 32
    )(name.drop(BucketPrefix.length))
      .flatMap(h => uuidOpt(s"${h.take(8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.drop(20)}"))

  /** PostgreSQL のユーザー・DB と、読み取り専用のロール（env_sql 用）. */
  val PgUser = "app"
  val PgReadOnly = "sweka_ro"

  /** DB のパスワード（環境の乱数から作る. 入れ替えても変えない）. */
  def pgPassword(secret: String): String = Crypto.hex(Crypto.sha256(s"$secret:postgres")).take(32)
}
