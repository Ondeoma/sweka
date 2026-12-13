-- 秘密の値を APP_SECRET の鍵で暗号化して持つ列（sbirds-lib の SecretBox の v2）
--   project.hook_secret_enc: spiwakawaka の Webhook の署名を確かめる秘密
--   deploy_target.stui_hook_enc: stui の受信 Webhook の URL（URL が鍵）
--   env.secret_enc: 環境の乱数（deploy.yml の random の置き換え・DB のパスワードの元）
-- 平文の列からの移し替えは、起動のときにコードで行う（APP_SECRET は DB から分からないため. 移したら平文の列は null にする）.
-- 平文の列は、移し終えたことを確かめられる次の版で消す.
alter table project add column hook_secret_enc text;
alter table deploy_target add column stui_hook_enc text;
alter table env add column secret_enc text, alter column secret drop not null;
