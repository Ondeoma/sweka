package sweka.api

import cats.effect.*

/**
 * 短い時間だけ覚える表（入口の中継で、要求ごとに DB を読まないため）. 覚えるのは ttlMillis のあいだ.
 * 数が max を超えたら、まとめて忘れる（覚える量を区切る）.
 */
final class TtlCache[K, V] private (ttlMillis: Long, max: Int, entries: Ref[IO, Map[K, (Long, V)]]) {

  /** 覚えていればそれを、なければ load して覚える. */
  def get(key: K)(load: => IO[V]): IO[V] =
    IO.realTime.map(_.toMillis).flatMap { now =>
      entries.get.map(_.get(key).filter(_._1 > now)).flatMap {
        case Some((_, v)) => IO.pure(v)
        case None =>
          load.flatTap(v =>
            entries.update(m => (if m.size >= max then Map.empty else m).updated(key, (now + ttlMillis, v)))
          )
      }
    }
}

object TtlCache {
  def create[K, V](ttlMillis: Long, max: Int = 1000): IO[TtlCache[K, V]] =
    Ref.of[IO, Map[K, (Long, V)]](Map.empty).map(new TtlCache(ttlMillis, max, _))
}
