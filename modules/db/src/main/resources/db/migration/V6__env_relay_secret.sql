-- 入口だけが知る、環境ごとの乱数（pod の中の中継が、入口から来た要求かを確かめる. sbirds-lib の SecretBox の v2 で暗号化する）.
-- null は、この列が無かった版で作った環境（次の配布のときに作り、中継も作り直す. それまでは中継が確かめない）.
alter table env add column relay_secret_enc text;
