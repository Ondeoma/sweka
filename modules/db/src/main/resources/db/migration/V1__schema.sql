-- sweka のスキーマ
-- 適用済みのマイグレーションは書き換えないこと。変更は新しい番号の V<n>__*.sql を追加する。

-- ------------------------------------------------------------------ ユーザー・認証

create table app_user (
  id            uuid primary key,
  sub           text not null unique,            -- OIDC の sub
  name          text not null,
  email         text,
  avatar_url    text,                            -- IdP（sruru）で登録したアイコン。ログインのたびに写す（外されたら外す）
  is_admin      boolean not null default false,  -- 画面で付けた管理者権限（ADMIN_GROUPS の所属者は別途管理者）
  disabled      boolean not null default false,
  timezone      text not null default 'Asia/Tokyo',
  created_at    timestamptz not null default now(),
  last_login_at timestamptz
);

create table user_group (
  id   uuid primary key,
  name text not null unique
);

create table group_member (
  group_id uuid not null references user_group(id) on delete cascade,
  user_id  uuid not null references app_user(id) on delete cascade,
  primary key (group_id, user_id)
);

-- セッションは DB に置く（複数ノードのどこに来てもよい）
create table session (
  token_hash bytea primary key,
  user_id    uuid not null references app_user(id) on delete cascade,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null,
  id_token   text                                -- IdP からもログアウトするときに渡す id_token_hint（OIDC でログインしたセッションだけ）
);
create index session_expires_idx on session (expires_at);

-- OIDC のログイン途中の状態（複数ノードのどこに戻ってきてもよいよう DB に置く）
create table login_state (
  state      text primary key,
  verifier   text not null,
  nonce      text not null,
  return_to  text not null default '/',
  created_at timestamptz not null default now()
);

create table api_key (
  id           uuid primary key,
  user_id      uuid not null references app_user(id) on delete cascade,
  name         text not null,
  prefix       text not null,                    -- 画面に出す先頭部分（sweka_xxxx）
  key_hash     bytea not null unique,
  scopes       text[] not null,                  -- read / write
  created_at   timestamptz not null default now(),
  expires_at   timestamptz,
  last_used_at timestamptz,
  revoked_at   timestamptz
);
create index api_key_user_idx on api_key (user_id);

-- ------------------------------------------------------------------ プロジェクト・環境

-- プロジェクト（1 つのサービス・リポジトリ）. repo は spiwakawaka のリポジトリ（<名前空間>/<名前>. 空なら Webhook のリポジトリを確かめない）
-- hook_secret は spiwakawaka の Webhook の署名（HMAC-SHA256）を確かめる秘密（署名の計算に要るので、そのまま置く）
create table project (
  id          uuid primary key,
  name        text not null unique check (name ~ '^[a-z][a-z0-9-]{0,29}$' and name !~ '--' and name !~ '-$'),
  repo        text not null default '',
  hook_secret text,
  release_seq int not null default 0,            -- リリースの番号（r<番号>）の最後
  deploy_seq  int not null default 0,            -- デプロイの番号（#<番号>）の最後
  created_by  uuid references app_user(id) on delete set null,
  created_at  timestamptz not null default now()
);

-- プロジェクトの管理者（環境を作る・消す、デプロイトークン、Webhook の秘密）
create table project_admin (
  project_id uuid not null references project(id) on delete cascade,
  user_id    uuid not null references app_user(id) on delete cascade,
  primary key (project_id, user_id)
);
create index project_admin_user_idx on project_admin (user_id);

-- デプロイトークン（CI 用. 配布・環境の削除・入口の通過だけができる）
create table deploy_token (
  id           uuid primary key,
  project_id   uuid not null references project(id) on delete cascade,
  name         text not null,
  prefix       text not null,                    -- 画面に出す先頭部分（sweka_dt_xxxx）
  token_hash   bytea not null unique,
  created_by   uuid references app_user(id) on delete set null,
  created_at   timestamptz not null default now(),
  last_used_at timestamptz,
  revoked_at   timestamptz
);
create index deploy_token_project_idx on deploy_token (project_id);

-- 環境. pod は sweka-<id>、PostgreSQL のボリュームは sweka-<id>-pg、バケットは pv-<id の 16 進>
-- host_port は pod のアプリを出す 127.0.0.1 のポート. secret は作るときの乱数（deploy.yml の random・DB のパスワードの元. 入れ替えても変えない）
create table env (
  id             uuid primary key,
  project_id     uuid not null references project(id) on delete restrict,
  name           text not null check (name ~ '^[a-z0-9][a-z0-9-]{0,29}$' and name !~ '--' and name !~ '-$'),
  status         text not null check (status in ('deploying', 'ready', 'failed')),
  host_port      int not null unique,
  secret         text not null,
  version        text,                             -- 展開した版（WORK_DIR/envs/<id>/<版>）
  sha            text,
  ref            text,
  message        text,                             -- 失敗の理由など
  spec           jsonb,                            -- 最後に受け取った deploy.yml
  created_by     text,
  created_at     timestamptz not null default now(),
  deployed_at    timestamptz,
  last_access_at timestamptz,                      -- 入口の最後の利用（1分単位）
  unique (project_id, name)
);

-- 入口のログインの受け渡し（sweka 本体で確かめた人を、環境のホストの Cookie に写す. 1 回だけ・短い時間だけ使える）
create table gateway_code (
  code_hash  bytea primary key,
  user_id    uuid not null references app_user(id) on delete cascade,
  host       text not null,
  expires_at timestamptz not null
);

-- ------------------------------------------------------------------ デプロイの窓口（ステージング・本番）
-- sweka は記録・承認・指示だけを持つ. 配置先の機械には agent が動き、置くべき版を取りに来る（本番の秘密・権限は持たない）

-- リリース: 配置先へ置く配布物. 中身は共用の S3 の RELEASE_BUCKET に <プロジェクトの ID>/<リリースの ID>.tar.gz で置く
create table release (
  id            uuid primary key,
  project_id    uuid not null references project(id) on delete cascade,
  number        int not null,                    -- プロジェクトの中の番号（r<番号>）
  sha           text,
  ref           text,
  sha256        text not null,                   -- 配布物の SHA-256（16 進. agent が確かめる）
  size          bigint not null,
  spec          jsonb not null,                  -- 配布物の deploy.yml
  source_env    text,                            -- 元のプレビュー環境の名前（プレビューから昇格したとき）
  note          text,
  created_by    uuid references app_user(id) on delete set null,
  created_label text not null,                   -- 作った人（ユーザー名か「トークン: 名前」）
  created_via   text not null,
  created_at    timestamptz not null default now(),
  purged_at     timestamptz,                     -- 配布物を片付けた（古いリリース. 記録は残す）
  unique (project_id, number)
);
create index release_sha256_idx on release (project_id, sha256);

-- 配置先（staging・production など）. stui_hook は stui の受信 Webhook の URL（URL が鍵）
create table deploy_target (
  id                uuid primary key,
  project_id        uuid not null references project(id) on delete cascade,
  name              text not null check (name ~ '^[a-z][a-z0-9-]{0,29}$' and name !~ '--' and name !~ '-$'),
  requires_approval boolean not null,
  two_person        boolean not null,            -- 依頼した人以外の承認を求める（2 人の目）
  stui_hook         text,
  created_at        timestamptz not null default now(),
  unique (project_id, name)
);

-- 配置先のノード（agent が 1 つ動く機械）. 入れ替える順は名前の順. トークンはハッシュだけを置く
create table deploy_node (
  id              uuid primary key,
  target_id       uuid not null references deploy_target(id) on delete cascade,
  name            text not null check (name ~ '^[a-z][a-z0-9-]{0,29}$' and name !~ '--' and name !~ '-$'),
  token_prefix    text not null,
  token_hash      bytea not null unique,
  current_release uuid references release(id) on delete set null,  -- agent が最後に報告した今の版
  current_label   text,                                             -- 報告された今の版（リリースでなければそのまま）
  agent_version   text,
  last_seen_at    timestamptz,                                      -- 最後に見えた時刻（1分単位）
  created_at      timestamptz not null default now(),
  unique (target_id, name)
);

-- デプロイ（リリース → 配置先）. 状態: pending（承認待ち）→ approved（承認済み）→ running → succeeded / failed / rolled_back、
-- または cancelled. rollback は失敗したあと、置き終えたノードを前の版に戻している（戻した）こと
create table deployment (
  id              uuid primary key,
  project_id      uuid not null references project(id) on delete cascade,
  number          int not null,                  -- プロジェクトの中の番号（#<番号>）
  target_id       uuid not null references deploy_target(id) on delete cascade,
  release_id      uuid not null references release(id) on delete cascade,
  status          text not null check (status in ('pending', 'approved', 'running', 'succeeded', 'failed', 'rolled_back', 'cancelled')),
  rollback        boolean not null default false,
  needs_approval  boolean not null,
  requested_by    uuid references app_user(id) on delete set null,
  requested_label text not null,
  requested_via   text not null,
  approved_by     uuid references app_user(id) on delete set null,
  approved_label  text,
  approved_at     timestamptz,
  cancelled_label text,
  message         text,
  note            text,
  created_at      timestamptz not null default now(),
  started_at      timestamptz,
  finished_at     timestamptz,
  unique (project_id, number)
);
-- 同じ配置先で動くデプロイは 1 つだけ
create unique index deployment_running_idx on deployment (target_id) where status = 'running';
create index deployment_target_idx on deployment (target_id, created_at desc);
create index deployment_project_idx on deployment (project_id, number desc);

-- デプロイの中の、ノードごとの進み具合（始めたときに作る）. previous_release は始めたときにノードにあった版（戻す先）
create table deployment_step (
  deployment_id    uuid not null references deployment(id) on delete cascade,
  node_id          uuid not null references deploy_node(id) on delete cascade,
  position         int not null,
  node_name        text not null,
  status           text not null check (status in ('waiting', 'running', 'succeeded', 'failed', 'rolled_back', 'reverting', 'reverted', 'skipped')),
  previous_release uuid references release(id) on delete set null,
  message          text,
  started_at       timestamptz,
  finished_at      timestamptz,
  primary key (deployment_id, node_id)
);

-- ------------------------------------------------------------------ 運用

-- 複数ノードで1つだけ動かす定期処理のリース
create table job_lock (
  name       text primary key,
  holder     text not null,
  expires_at timestamptz not null
);

create table audit_log (
  id       bigserial primary key,
  at       timestamptz not null default now(),
  actor_id uuid,
  via      text not null,
  action   text not null,
  target   text,
  detail   jsonb not null default '{}',
  project_id uuid                                -- プロジェクトの操作なら、そのプロジェクト
);
create index audit_log_at_idx on audit_log (at desc);
create index audit_log_project_idx on audit_log (project_id, id desc) where project_id is not null;
