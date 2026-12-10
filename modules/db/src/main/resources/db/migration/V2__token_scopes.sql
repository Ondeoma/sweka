-- デプロイトークンの範囲（スコープ）・入口のセッションの印・索引

-- デプロイトークンの範囲. preview: 環境の配布・削除・入口の通過 / release: リリースを作る /
-- deploy: すべての配置先へのデプロイの依頼・取り消し / deploy:<配置先>: その配置先だけ / gateway: 入口の通過だけ（短命のトークン）.
-- これまでのトークンは、これまでと同じこと（preview・release・deploy）ができるままにする（発行し直して絞るのを勧める）.
alter table deploy_token add column scopes text[] not null default '{preview,release,deploy}';
alter table deploy_token alter column scopes drop default;
-- 環境の名前の頭（例: pr-）. あれば、その頭の環境だけを扱える
alter table deploy_token add column env_prefix text;
-- 1 つの環境だけに使えるトークン（gateway. smoke などに渡す短命のもの）と、その期限
alter table deploy_token add column env_name text;
alter table deploy_token add column expires_at timestamptz;
create index deploy_token_expires_idx on deploy_token (expires_at) where expires_at is not null;

-- 入口のセッション（環境のホストの Cookie）の印. 本体でログアウトしたら、その人の入口のセッションも消す
alter table session add column gateway boolean not null default false;
create index session_user_idx on session (user_id);

-- 索引（定期の処理・外部キーの cascade・set null）
create index deployment_active_idx on deployment (target_id) where status in ('pending', 'approved');
create index deployment_release_idx on deployment (release_id);
create index deployment_step_previous_idx on deployment_step (previous_release);
create index deploy_node_current_idx on deploy_node (current_release);
create index gateway_code_expires_idx on gateway_code (expires_at);
