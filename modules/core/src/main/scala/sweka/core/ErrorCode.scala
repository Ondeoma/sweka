package sweka.core

/**
 * sweka のエラーコード（すべてのエラーをここにまとめる）.
 * 1xxx: 認証・APIキー・共通（要求の形・回数の制限）, 2xxx: プロジェクト・デプロイトークン・Webhook, 3xxx: 環境・配布,
 * 4xxx: 入口（Gateway）, 5xxx: ユーザーの管理, 6xxx: MCP, 7xxx: リリース・配置先・デプロイ, 8xxx: agent,
 * 9xxx: サーバー内部・バックグラウンドの処理.
 */
enum ErrorCode(val code: String, val status: Int, val message: String) extends sbirds.shared.ErrorCode {
  case OidcNotConfigured extends ErrorCode("SWEKA-1002", 503, "OIDC が設定されていません")
  case LoginExpired extends ErrorCode("SWEKA-1003", 400, "ログインの有効期限が切れました。もう一度ログインしてください")
  case LoginFailed extends ErrorCode("SWEKA-1004", 401, "ログインできませんでした。もう一度ログインしてください")
  case UserDisabled extends ErrorCode("SWEKA-1005", 403, "このユーザーは無効にされています")
  case LoginCodeStateRequired extends ErrorCode("SWEKA-1006", 400, "code と state が必要です")
  case NameRequired extends ErrorCode("SWEKA-1007", 400, "名前を入力してください")
  case NameTooLong extends ErrorCode("SWEKA-1008", 400, "名前は100文字までにしてください")
  case ApiKeyExpiryTooLong extends ErrorCode("SWEKA-1009", 400, "有効期限は3650日までにしてください")
  case ApiKeyScopeInvalid extends ErrorCode("SWEKA-1010", 400, "スコープは read / write から選んでください")
  case ApiKeyNotFound extends ErrorCode("SWEKA-1012", 404, "APIキーが見つかりません")
  case NotLoggedIn extends ErrorCode("SWEKA-1014", 401, "ログインしてください")
  case ApiKeyNeedsWrite extends ErrorCode("SWEKA-1015", 403, "このAPIキーは参照専用です（write スコープが必要です）")
  case AdminOnly extends ErrorCode("SWEKA-1016", 403, "システム管理者だけが使えます")
  case SessionOnly extends ErrorCode("SWEKA-1017", 403, "この操作は画面からのみ行えます")
  case RequestBodyInvalid extends ErrorCode("SWEKA-1018", 400, "リクエストの内容が正しくありません")
  case TooManyRequests extends ErrorCode("SWEKA-1019", 429, "短い時間に要求が多すぎます。しばらく待ってからもう一度試してください")
  case CrossSiteRequest extends ErrorCode("SWEKA-1020", 403, "別のサイトからの要求は受け付けません")
  case BodyTooLarge extends ErrorCode("SWEKA-1021", 413, "本文が大きすぎます")
  case PageNotFound extends ErrorCode("SWEKA-1023", 404, "ページが見つかりません")
  case TokenNotAllowed extends ErrorCode("SWEKA-1024", 403, "デプロイトークンでは使えない操作です")
  case TokenScopeMissing extends ErrorCode("SWEKA-1025", 403, "このデプロイトークンには、この操作の範囲（スコープ）がありません")
  case ReauthRequired
    extends ErrorCode("SWEKA-1026", 403, "安全のため、ログインし直してから（ログインして15分以内に）この操作をしてください")
  case ProjectNotFound extends ErrorCode("SWEKA-2001", 404, "プロジェクトが見つかりません")
  case ProjectNameInvalid
    extends ErrorCode("SWEKA-2002", 400, "プロジェクトの名前は、英小文字・数字・ハイフンで30文字までにしてください（先頭は英小文字。-- は使えません）")
  case ProjectNameTaken extends ErrorCode("SWEKA-2003", 409, "同じ名前のプロジェクトがあります")
  case ProjectForbidden extends ErrorCode("SWEKA-2004", 403, "このプロジェクトでその操作をする権限がありません")
  case ProjectDeleteConfirm extends ErrorCode("SWEKA-2005", 400, "確認のため、confirm にプロジェクトの名前を指定してください")
  case ProjectHasEnvs extends ErrorCode("SWEKA-2006", 409, "環境が残っているプロジェクトは消せません。先に環境を消してください")
  case RepoInvalid extends ErrorCode("SWEKA-2007", 400, "リポジトリは <名前空間>/<名前> の形で200文字までにしてください")
  case AdminUserNotFound extends ErrorCode("SWEKA-2008", 400, "管理者に指定したユーザーが見つかりません")
  case AdminNeeded extends ErrorCode("SWEKA-2009", 400, "プロジェクトの管理者を1人以上残してください")
  case DeployTokenNotFound extends ErrorCode("SWEKA-2010", 404, "デプロイトークンが見つかりません")
  case DeployTokenTooMany extends ErrorCode("SWEKA-2011", 400, "デプロイトークンは1つのプロジェクトに50件までです")
  case HookSignatureInvalid extends ErrorCode("SWEKA-2013", 401, "Webhook の署名が正しくありません")
  case HookRepoMismatch extends ErrorCode("SWEKA-2014", 400, "Webhook のリポジトリが、プロジェクトのリポジトリと違います")
  case DeployTokenScopeInvalid extends ErrorCode(
      "SWEKA-2015",
      400,
      "デプロイトークンの範囲は preview・release・deploy・deploy:<配置先> から選んでください（環境の名前の頭は英小文字・数字・ハイフンで29文字まで）"
    )
  case AdminsTooMany extends ErrorCode("SWEKA-2016", 400, "プロジェクトの管理者は100人までにしてください")
  case EnvNotFound extends ErrorCode("SWEKA-3001", 404, "環境が見つかりません")
  case EnvNameInvalid
    extends ErrorCode("SWEKA-3002", 400, "環境の名前は、英小文字・数字・ハイフンで30文字までにしてください（先頭と末尾は英小文字か数字。-- は使えません）")
  case EnvLimit extends ErrorCode("SWEKA-3003", 409, "同時に置ける環境の数の上限に達しています。使っていない環境を消してください")
  case DistTooLarge extends ErrorCode("SWEKA-3004", 413, "配布物が大きすぎます")
  case DistInvalid extends ErrorCode("SWEKA-3005", 400, "配布物（tar.gz）を展開できませんでした")
  case DeploySpecMissing extends ErrorCode("SWEKA-3006", 400, "配布物に .sbirds/deploy.yml がありません")
  case DeploySpecInvalid extends ErrorCode("SWEKA-3007", 400, ".sbirds/deploy.yml の内容が正しくありません")
  case DeploySuperseded extends ErrorCode("SWEKA-3008", 409, "新しい配布が届いたため、この配布は取りやめました")
  case EnvSqlUnavailable extends ErrorCode("SWEKA-3009", 409, "この環境には DB がないか、まだ動いていません")
  case EnvSqlInvalid extends ErrorCode("SWEKA-3010", 400, "SQL を指定してください（10000文字まで）")
  case EnvSqlFailed extends ErrorCode("SWEKA-3011", 400, "SQL を実行できませんでした")
  case EnvProjectLimit extends ErrorCode("SWEKA-3012", 409, "このプロジェクトで同時に置ける環境の数の上限に達しています。使っていない環境を消してください")
  case PreviewEgressOpen extends ErrorCode(
      "SWEKA-3013",
      503,
      "環境のアプリから内部のアドレスへ届く状態のため、配布を止めています（sweka の管理者が外向きの通信を絞るまで待ってください）"
    )
  case PreviewS3KeyMissing extends ErrorCode(
      "SWEKA-3014",
      409,
      "環境用の S3 の鍵（PREVIEW_S3_ACCESS_KEY）が sweka に設定されていないため、preview.s3: true の配布は受け付けません"
    )
  case GatewayNotLoggedIn extends ErrorCode("SWEKA-4001", 401, "この環境を開くには、ログインするか X-Sweka-Token を付けてください")
  case GatewayForbidden extends ErrorCode("SWEKA-4002", 403, "このトークンでは、この環境を開けません")
  case GatewayEnvNotFound extends ErrorCode("SWEKA-4003", 404, "環境が見つかりません")
  case GatewayNotReady extends ErrorCode("SWEKA-4004", 503, "環境がまだ準備できていないか、止まっています")
  case GatewayUpstreamFailed extends ErrorCode("SWEKA-4005", 502, "環境のアプリにつなげませんでした")
  case GatewayCodeInvalid extends ErrorCode("SWEKA-4006", 400, "入口のログインの有効期限が切れました。もう一度開いてください")
  case GatewayTargetInvalid extends ErrorCode("SWEKA-4007", 400, "環境の URL が正しくありません")
  case GatewayCrossOrigin extends ErrorCode("SWEKA-4008", 403, "ほかのサイトからの要求は、この環境に中継しません")
  case UserSelfDemotion extends ErrorCode("SWEKA-5001", 400, "自分自身を無効にしたり、管理者権限を外したりはできません")
  case UserNotFound extends ErrorCode("SWEKA-5002", 404, "ユーザーが見つかりません")
  case McpApiKeyRequired extends ErrorCode("SWEKA-6001", 401, "APIキーかデプロイトークンを Authorization: Bearer で指定してください")
  case McpToolFailed extends ErrorCode("SWEKA-6002", 500, "MCP のツールの実行に失敗しました")
  case ReleaseStorageMissing extends ErrorCode("SWEKA-7001", 503, "リリースを置く S3 が設定されていません（S3_ENDPOINT など）")
  case ReleaseNotFound extends ErrorCode("SWEKA-7002", 404, "リリースが見つかりません")
  case ReleaseSourceMissing extends ErrorCode("SWEKA-7003", 409, "この環境の版の配布物が残っていません。配布し直してからリリースにしてください")
  case ReleaseEnvNotReady extends ErrorCode("SWEKA-7004", 409, "動いている環境の版だけをリリースにできます")
  case ReleasePurged extends ErrorCode("SWEKA-7005", 409, "このリリースの配布物は片付け済みのため、置けません")
  case ReleaseInvalid extends ErrorCode("SWEKA-7006", 400, "配布物をリリースにできませんでした")
  case TargetNotFound extends ErrorCode("SWEKA-7010", 404, "配置先が見つかりません")
  case TargetNameInvalid
    extends ErrorCode("SWEKA-7011", 400, "配置先・ノードの名前は、英小文字・数字・ハイフンで30文字までにしてください（先頭は英小文字。-- は使えません）")
  case TargetNameTaken extends ErrorCode("SWEKA-7012", 409, "同じ名前の配置先・ノードがあります")
  case TargetBusy extends ErrorCode("SWEKA-7013", 409, "この配置先には、終わっていないデプロイがあります")
  case StuiHookInvalid extends ErrorCode("SWEKA-7014", 400, "stui の受信 Webhook の URL（…/hooks/<トークン>）を指定してください")
  case NodeNotFound extends ErrorCode("SWEKA-7015", 404, "ノードが見つかりません")
  case TargetNoNodes extends ErrorCode("SWEKA-7016", 409, "配置先にノードがありません。先にノード（agent）を登録してください")
  case TargetTooMany extends ErrorCode("SWEKA-7017", 400, "配置先は1つのプロジェクトに20個、ノードは1つの配置先に20台までです")
  case DeploymentNotFound extends ErrorCode("SWEKA-7020", 404, "デプロイが見つかりません")
  case DeploymentNotPending extends ErrorCode("SWEKA-7021", 409, "承認待ちのデプロイではありません")
  case SelfApproval extends ErrorCode("SWEKA-7022", 403, "この配置先では、依頼した本人は承認できません（2 人の目）")
  case ApproveSessionOnly
    extends ErrorCode("SWEKA-7023", 403, "承認は画面からだけ行えます（APIキー・デプロイトークン・MCP では承認できません）")
  case DeploymentFinished extends ErrorCode("SWEKA-7024", 409, "終わったデプロイは取り消せません")
  case ApproveManyInvalid extends ErrorCode("SWEKA-7025", 400, "まとめて承認するデプロイを、1〜100 件で指定してください")
  case AgentTokenInvalid extends ErrorCode("SWEKA-8001", 401, "agent のトークンを Authorization: Bearer で指定してください")
  case AgentNotAssigned extends ErrorCode("SWEKA-8002", 409, "このノードの番のデプロイではありません")
  case AgentReleaseForbidden extends ErrorCode("SWEKA-8003", 403, "このノードに割り当てられていないリリースです")
  case Unexpected extends ErrorCode("SWEKA-9001", 500, "サーバーでエラーが発生しました")
  case PurgeFailed extends ErrorCode("SWEKA-9002", 500, "古いデータの掃除に失敗しました")
  case DeployFailed extends ErrorCode("SWEKA-9003", 500, "環境を作れませんでした")
  case CleanupFailed extends ErrorCode("SWEKA-9004", 500, "環境の後始末に失敗しました")
  case PodmanFailed extends ErrorCode("SWEKA-9005", 500, "podman の操作に失敗しました")
  case HealthCheckFailed extends ErrorCode("SWEKA-9007", 503, "ヘルスチェックで DB に接続できませんでした")
  case NotifyFailed extends ErrorCode("SWEKA-9008", 500, "stui への通知に失敗しました")
  case ReleaseStoreFailed extends ErrorCode("SWEKA-9009", 500, "リリースの配布物の保存・片付けに失敗しました")
  case PreviewTrustFailed extends ErrorCode("SWEKA-9010", 500, "環境に渡す CA の信頼（PREVIEW_CA_FILE の truststore）を作れませんでした")
}
