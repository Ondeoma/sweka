package sweka.api

import cats.effect.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import sbirds.shared.AppError
import sweka.core.*
import sweka.shared.*

/**
 * デプロイの窓口: リリース（作る・一覧）・配置先とノード（管理者）・デプロイ（依頼・承認・取り消し）.
 * 承認と、承認を弱める配置先の変更・配置先の削除は、画面のセッション（直近のログイン）からだけ
 * （API キー・デプロイトークン・MCP ではできない）.
 */
final class DeployRoutes(projects: ProjectService,
                         envs: EnvService,
                         releases: ReleaseService,
                         deploys: DeployService,
                         val sessions: SessionAuth)
  extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "projects" / p / "releases" => getReleases(req, p)
    case req @ PUT -> Root / "api" / "projects" / p / "releases" => putRelease(req, p)
    case req @ GET -> Root / "api" / "projects" / p / "releases" / IntVar(n) => getRelease(req, p, n)
    case req @ POST -> Root / "api" / "projects" / p / "envs" / e / "release" => postEnvRelease(req, p, e)
    case req @ GET -> Root / "api" / "projects" / p / "targets" => getTargets(req, p)
    case req @ POST -> Root / "api" / "projects" / p / "targets" => postTarget(req, p)
    case req @ PATCH -> Root / "api" / "projects" / p / "targets" / t => patchTarget(req, p, t)
    case req @ DELETE -> Root / "api" / "projects" / p / "targets" / t => deleteTarget(req, p, t)
    case req @ POST -> Root / "api" / "projects" / p / "targets" / t / "nodes" => postNode(req, p, t)
    case req @ POST -> Root / "api" / "projects" / p / "targets" / t / "nodes" / n / "token" =>
      postNodeToken(req, p, t, n)
    case req @ DELETE -> Root / "api" / "projects" / p / "targets" / t / "nodes" / n => deleteNode(req, p, t, n)
    case req @ GET -> Root / "api" / "deployments" / "pending" => getPendingAll(req)
    case req @ POST -> Root / "api" / "deployments" / "approve" => postApproveMany(req)
    case req @ GET -> Root / "api" / "projects" / p / "deployments" => getDeployments(req, p)
    case req @ POST -> Root / "api" / "projects" / p / "deployments" => postDeployment(req, p)
    case req @ GET -> Root / "api" / "projects" / p / "deployments" / IntVar(n) => getDeployment(req, p, n)
    case req @ POST -> Root / "api" / "projects" / p / "deployments" / IntVar(n) / "approve" => postApprove(req, p, n)
    case req @ POST -> Root / "api" / "projects" / p / "deployments" / IntVar(n) / "cancel" => postCancel(req, p, n)
  }

  // ---------------------------------------------------------------- リリース

  private def getReleases(req: Request[IO], p: String): IO[Response[IO]] =
    callerOf(req)(c =>
      okJson(projects.withProject(p, c, Need.View)(pr =>
        releases.list(pr, intParam(req, "limit", 50, 200)).map(Right(_))
      ))
    )

  /** 配布物（tar.gz）を受け取ってリリースにする（CI の main 用）. 新しく作ったら 201、同じ中身があれば 200. */
  private def putRelease(req: Request[IO], p: String): IO[Response[IO]] =
    callerOf(req)(c =>
      respond(projects.withProject(p, c, Need.Release(None))(pr =>
        releases.upload(pr, c, req.body, param(req, "sha"), param(req, "ref"), param(req, "note"))
      ))(created)
    )

  private def created(r: (ReleaseDto, Boolean)): IO[Response[IO]] = if r._2 then Created(r._1) else Ok(r._1)

  private def getRelease(req: Request[IO], p: String, n: Int): IO[Response[IO]] =
    callerOf(req)(c =>
      okJson(projects.withProject(p, c, Need.View)(pr => releases.get(pr, n).map(_.map(releases.dto(pr, _)))))
    )

  /** プレビュー環境の今の版をリリースにする（「この版をリリースにする」）. */
  private def postEnvRelease(req: Request[IO], p: String, e: String): IO[Response[IO]] =
    callerOf(req)(c =>
      respond(projects.withProject(p, c, Need.Release(Some(e)))(pr =>
        envs.get(pr, e).flatMap {
          case Left(x) => IO.pure(Left(x))
          case Right(env) => releases.fromEnv(pr, c, env, param(req, "note"))
        }
      ))(created)
    )

  // ---------------------------------------------------------------- 配置先・ノード

  private def getTargets(req: Request[IO], p: String): IO[Response[IO]] =
    callerOf(req)(c => okJson(projects.withProject(p, c, Need.View)(pr => deploys.targets(pr).map(Right(_)))))

  private def manage[A](s: AuthSession, p: String)(f: Project => Res[A]): Res[A] =
    projects.withProject(p, Caller.Person(s), Need.Manage)(f)

  private def postTarget(req: Request[IO], p: String): IO[Response[IO]] =
    authed(req)(s =>
      body[SaveTargetReq](req)(r => respond(manage(s, p)(deploys.createTarget(_, s, r)))(Created(_)))
    )

  private def patchTarget(req: Request[IO], p: String, t: String): IO[Response[IO]] =
    authed(req)(s => body[SaveTargetReq](req)(r => okJson(manage(s, p)(deploys.updateTarget(_, s, t, r)))))

  private def deleteTarget(req: Request[IO], p: String, t: String): IO[Response[IO]] =
    authed(req)(s => respond(manage(s, p)(deploys.deleteTarget(_, s, t)))(_ => NoContent()))

  private def postNode(req: Request[IO], p: String, t: String): IO[Response[IO]] =
    authed(req)(s =>
      body[CreateNodeReq](req)(r => respond(manage(s, p)(deploys.createNode(_, s, t, r)))(Created(_)))
    )

  private def postNodeToken(req: Request[IO], p: String, t: String, n: String): IO[Response[IO]] =
    authed(req)(s => okJson(manage(s, p)(deploys.regenerateNodeToken(_, s, t, n))))

  private def deleteNode(req: Request[IO], p: String, t: String, n: String): IO[Response[IO]] =
    authed(req)(s => respond(manage(s, p)(deploys.deleteNode(_, s, t, n)))(_ => NoContent()))

  // ---------------------------------------------------------------- デプロイ

  private def getDeployments(req: Request[IO], p: String): IO[Response[IO]] =
    callerOf(req)(c =>
      okJson(projects.withProject(p, c, Need.View)(pr =>
        deploys.list(
          pr,
          c,
          param(req, "target"),
          param(req, "active").contains("true"),
          intParam(req, "limit", 50, 200)
        )
      ))
    )

  /** 依頼する. 承認が要る配置先なら承認待ちで止まる. */
  private def postDeployment(req: Request[IO], p: String): IO[Response[IO]] =
    callerOf(req)(c =>
      body[RequestDeployReq](req)(r =>
        respond(projects.withProject(p, c, Need.Rollout(Some(r.target.trim)))(deploys.request(_, c, r)))(Created(_))
      )
    )

  private def getDeployment(req: Request[IO], p: String, n: Int): IO[Response[IO]] =
    callerOf(req)(c => okJson(projects.withProject(p, c, Need.View)(deploys.get(_, c, n))))

  /** 承認する（画面のセッションからだけ. API キー・デプロイトークン・MCP は断る）. */
  private def postApprove(req: Request[IO], p: String, n: Int): IO[Response[IO]] =
    callerOf(req) {
      case Caller.Person(s) if s.isSession =>
        okJson(projects.withProject(p, Caller.Person(s), Need.Manage)(deploys.approve(_, Caller.Person(s), n)))
      case _ => fail(AppError(ErrorCode.ApproveSessionOnly))
    }

  /** すべてのプロジェクトの承認待ち（人だけ. デプロイトークンは自分のプロジェクトの一覧を使う）. */
  private def getPendingAll(req: Request[IO]): IO[Response[IO]] =
    callerOf(req) {
      case Caller.Person(s) => deploys.pendingAll(s).flatMap(Ok(_))
      case _ => fail(AppError(ErrorCode.ApproveSessionOnly))
    }

  /** まとめて承認する（画面のセッションからだけ）. 結果は 1 件ずつ返す. */
  private def postApproveMany(req: Request[IO]): IO[Response[IO]] =
    callerOf(req) {
      case Caller.Person(s) if s.isSession =>
        body[ApproveManyReq](req)(r => okJson(deploys.approveMany(s, r.items)))
      case _ => fail(AppError(ErrorCode.ApproveSessionOnly))
    }

  private def postCancel(req: Request[IO], p: String, n: Int): IO[Response[IO]] =
    callerOf(req)(c => okJson(projects.withProject(p, c, Need.Rollout(None))(deploys.cancel(_, c, n))))
}
