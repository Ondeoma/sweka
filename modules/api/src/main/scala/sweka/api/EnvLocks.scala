package sweka.api

import cats.effect.*
import cats.effect.std.Mutex

import java.util.UUID

/**
 * 環境ごとに配布・削除を順に処理するためのロック. 新しい配布が来たら、待っている古い配布は捨てる（番号が最新でなければ取りやめ）.
 * ロックは 1 つの sweka の中だけに効く（sweka は 1 ノードで動かす. pod はその機械の podman に置く）.
 */
final class EnvLocks private (slots: Ref[IO, Map[(UUID, String), (Mutex[IO], Long)]]) {

  /** 番号を取ってからロックを待つ. ロックが取れたときに、もっと新しい番号が出ていれば superseded を返す. */
  def run[A](key: (UUID, String))(superseded: => IO[A])(f: => IO[A]): IO[A] =
    for {
      fresh <- Mutex[IO]
      ticket <- slots.modify { m =>
        val (mx, n) = m.getOrElse(key, (fresh, 0L))
        (m.updated(key, (mx, n + 1)), (mx, n + 1))
      }
      (mx, mine) = ticket
      r <- mx.lock.surround(slots.get.map(_.get(key).exists(_._2 == mine)).flatMap(latest =>
        if latest then f else superseded
      ).guarantee(
        // あとから待つ人がいなければ、表から外す（試した名前の分だけ表が増え続けないように）
        slots.update(m => if m.get(key).exists(_._2 == mine) then m - key else m)
      ))
    } yield r
}

object EnvLocks {
  def create: IO[EnvLocks] = Ref.of[IO, Map[(UUID, String), (Mutex[IO], Long)]](Map.empty).map(new EnvLocks(_))
}
