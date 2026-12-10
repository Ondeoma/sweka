package sweka.api

import sbirds.shared.AppError
import sweka.core.*
import sweka.shared.*

import Res.fail

import scala.concurrent.duration.*

/**
 * 環境の DB に読み取り専用で SQL を流す（CSV. 行数の上限つき）.
 * psql には -c で 1 つの文字列として渡す（標準入力で渡すと `\!` ・`\c` などの psql のコマンドが効き、コンテナの中のシェルや
 * ほかのロールに抜けられるため. -c の文字列は、先頭が `\` でなければそのまま DB に送られる）.
 * 文は 1 つだけ（`SET statement_timeout = 0; …` のように、同じ文字列の中で上限を外させない）. 1 つの文は 1 つの読み取り専用の
 * トランザクションで動く. 読み取り専用のロール（pg_read_all_data だけ）・10 秒・同時接続 3 の上限付き（ロールの既定値でも掛ける）.
 * psql が切れたら（20 秒で止める）、サーバーの問い合わせも止まる（client_connection_check_interval）.
 */
final class EnvSql(podman: Podman) {

  def run(env: Env, query: String, maxRows: Int): Res[SqlResultDto] =
    if query.trim.isEmpty || query.length > 10000 then fail(ErrorCode.EnvSqlInvalid)
    else if query.trim.startsWith("\\") then fail(ErrorCode.EnvSqlInvalid, "psql のコマンド（\\ で始まるもの）は使えません。SQL だけを書いてください")
    else if !EnvSql.single(query) then fail(ErrorCode.EnvSqlInvalid, "SQL は 1 つの文だけにしてください（; で区切った複数の文は流せません）")
    else if !env.spec.exists(_.preview.postgres) then fail(ErrorCode.EnvSqlUnavailable)
    else
      podman.isRunning(EnvNames.pg(env.id)).flatMap {
        case false => fail(ErrorCode.EnvSqlUnavailable)
        case true =>
          podman.exec(
            EnvNames.pg(env.id),
            List("psql", "-X", "-q", "--csv", "-U", EnvNames.PgReadOnly, "-d", EnvNames.PgUser, "-c", query),
            env = Map("PGOPTIONS" -> EnvSql.Options),
            maxBytes = 1 << 20,
            timeout = 20.seconds
          ).map { r =>
            if r.code != 0 then Left(AppError(ErrorCode.EnvSqlFailed, Some(r.out.take(1000).trim)))
            else {
              val lines = r.out.linesIterator.take(maxRows + 2).toList
              val rows = (lines.size - 1).max(0)
              Right(SqlResultDto(
                lines.take(maxRows + 1).mkString("\n"),
                rows.min(maxRows),
                rows > maxRows || r.truncated
              ))
            }
          }
      }
}

object EnvSql {

  /** 接続ごとの設定（ロールの既定値と同じ. 古い版で作ったロールにも効かせる）. */
  val Options: String =
    "-c default_transaction_read_only=on -c statement_timeout=10000 -c client_connection_check_interval=1000"

  /** 読み取り専用のロールを用意する SQL（環境の DB の持ち主で流す）. */
  val readOnlyRole: String =
    s"""do $$$$ begin
       |  if not exists (select from pg_roles where rolname = '${EnvNames.PgReadOnly}') then
       |    create role ${EnvNames.PgReadOnly} login;
       |  end if;
       |end $$$$;
       |grant pg_read_all_data to ${EnvNames.PgReadOnly};
       |alter role ${EnvNames.PgReadOnly} nosuperuser nocreatedb nocreaterole noinherit connection limit 3;
       |alter role ${EnvNames.PgReadOnly} set default_transaction_read_only = on;
       |alter role ${EnvNames.PgReadOnly} set statement_timeout = '10s';
       |alter role ${EnvNames.PgReadOnly} set idle_in_transaction_session_timeout = '10s';
       |alter role ${EnvNames.PgReadOnly} set client_connection_check_interval = '1s';
       |revoke temporary on database ${EnvNames.PgUser} from public;
       |""".stripMargin

  /**
   * 文が 1 つだけか（末尾の ; と空白は除いて、文字列・識別子・ドル記号の引用・コメントの外に ; が無いか）.
   * 判断に迷う形（閉じていない引用など）は断る.
   */
  def single(sql: String): Boolean = {
    val s = sql.trim.reverse.dropWhile(c => c == ';' || c.isWhitespace).reverse
    var i = 0
    var ok = true
    def skipTo(end: String, from: Int): Int = s.indexOf(end, from) match {
      case -1 => ok = false; s.length
      case j => j + end.length
    }
    while (ok && i < s.length) {
      s(i) match {
        case ';' => ok = false
        case '\'' => i = skipTo("'", i + 1)
        case '"' => i = skipTo("\"", i + 1)
        case '-' if s.startsWith("--", i) => i = s.indexOf('\n', i) match { case -1 => s.length; case j => j + 1 }
        case '/' if s.startsWith("/*", i) => i = skipTo("*/", i + 2)
        case '$' =>
          // ドル記号の引用（$$…$$・$tag$…$tag$）. $1 などはそのまま
          val tag = "^\\$[A-Za-z_]*\\$".r.findPrefixOf(s.substring(i))
          i = tag.fold(i + 1)(t => skipTo(t, i + t.length))
        case _ => i += 1
      }
    }
    ok
  }
}
