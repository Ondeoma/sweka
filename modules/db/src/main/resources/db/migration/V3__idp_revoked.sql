-- IdP（sruru）で使えなくなった利用者の印（管理者が手で付ける disabled とは別. IdP で戻したら・ログインしたら外す）.
-- 印がある間は、画面・入口のセッションと人の API キーを断る（キーは消さないので、戻せばそのまま使える）
alter table app_user add column idp_revoked_at timestamptz, add column idp_revoked_reason text;
