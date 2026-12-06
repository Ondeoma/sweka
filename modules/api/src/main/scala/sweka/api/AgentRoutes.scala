package sweka.api

import cats.effect.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.{`Content-Length`, `Content-Type`}
import sbirds.http.HttpParts
import sweka.core.*
import sweka.shared.*

import java.util.UUID

/**
 * agent（配置先のノードで動く実行役）の API. 認証は agent のトークン（Bearer sweka_ag_…）だけ.
 * トークンは 1 つのノードに属し、そのノードへの指示を受け取り、そのノードの結果を報告し、指示にあるリリースを取り出すことだけができる.
 */
final class AgentRoutes(deploys: DeployService, val sessions: SessionAuth) extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ POST -> Root / "api" / "agent" / "poll" => postPoll(req)
    case req @ POST -> Root / "api" / "agent" / "report" => postReport(req)
    case req @ GET -> Root / "api" / "agent" / "releases" / UuidVar(id) => getRelease(req, id)
  }

  private def agent(req: Request[IO])(f: Node => IO[Response[IO]]): IO[Response[IO]] =
    HttpParts.bearer(req).fold(IO.pure(Option.empty[Node]))(deploys.nodeOf).flatMap {
      case None => err(ErrorCode.AgentTokenInvalid)
      case Some(n) => sbirds.observe.Telemetry.withUser(s"agent:${n.id}", n.name)(f(n))
    }

  /** 問い合わせ（ハートビート）. このノードの番なら、置く（戻す）版を返す. */
  private def postPoll(req: Request[IO]): IO[Response[IO]] =
    agent(req)(n => body[AgentPollReq](req)(r => deploys.poll(n, r).flatMap(Ok(_))))

  private def postReport(req: Request[IO]): IO[Response[IO]] =
    agent(req)(n => body[AgentReportReq](req)(r => respond(deploys.report(n, r))(_ => NoContent())))

  /** 配布物（tar.gz）. X-Sweka-Sha256 に SHA-256 を付ける（agent が確かめる）. */
  private def getRelease(req: Request[IO], id: UUID): IO[Response[IO]] =
    agent(req)(n =>
      respond(deploys.download(n, id)) { (r, content) =>
        content.allocated.flatMap {
          case (None, release) => release *> err(ErrorCode.ReleaseNotFound)
          case (Some(in), release) =>
            IO.pure(
              Response[IO](Status.Ok)
                .withBodyStream(fs2.io.readInputStream(
                  IO.pure(in),
                  64 * 1024,
                  closeAfterUse = false
                ).onFinalize(release))
                .putHeaders(
                  `Content-Type`(MediaType.application.gzip),
                  `Content-Length`.unsafeFromLong(r.size),
                  "X-Sweka-Sha256" -> r.sha256
                )
            )
        }
      }
    )
}
