# BOXP-1298: Hermes の旧 Web Dashboard を gateway Webapp に移す

現行仕様: vault `Projects/hermes-webapp-migration/spec.md`

## 方針（本人承認 CD-03）
- URL `https://hermes-agent.b0xp.io`、Cloudflare Access の本人限定（GitHub）、cloudflared の転送先 `127.0.0.1:9119` と uid は変えない。
- Hermes 側のサインインは self-hosted OIDC provider で行う。IdP は Cloudflare Access for SaaS。provider が 1 つだけなので自動 SSO になり、利用者の追加入力はない。
- 秘密値は Terraform が SSM に書き、ExternalSecret が gateway の env として渡す。人は見ず、登録もしない。

## 手順
1. boxp/arch: `terraform/cloudflare/b0xp.io/hermes-agent/oidc.tf` を追加する（SaaS アプリと SSM `hermes-agent-webapp-oidc-credentials`）→ PR → apply。
2. 確認: SSM パラメータが存在すること（値は見ない）。
3. boxp/lolice（この PR）:
   - ExternalSecret `hermes-agent-webapp-oidc` を追加し、gateway の `envFrom` で渡す。
   - bootstrap `PYWEBAPP` で `config.yaml` に `webapp`（enabled、127.0.0.1:9119、public_url）を追記する。
   - `HERMES_DASHBOARD`・`_HOST`・`_PORT` の env を外し、旧 dashboard スロットを止める。
4. マージ → Argo CD で同期 → Pod の再作成（Recreate）。
5. 確認:
   - bootstrap のログ。
   - gateway が `dashboard-auth-self-hosted: registered provider` を出していること。
   - 旧 `HERMES_DASHBOARD_READY` が出ていないこと。
   - 9119 で待ち受けているのが Webapp であること。
   - 未ログインの `/` が `/auth/login` へ 302 すること。
   - 外部の URL が Access で守られていること。
   - gateway・kohako-home・Telegram・cron が戻っていること。
6. 本人のブラウザでしか確かめられない点: Access から自動 SSO を経て Webapp に入れること。

## 戻し方
- この PR を revert すると、旧 dashboard の env が戻る。
- `config.yaml` の `webapp` ブロックは残るので、手で `enabled: false` にするか削除する。
