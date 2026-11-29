# drive-broker (BOXP-815)

Google Drive の仲介サービス。Hermes（`hermes-agent` namespace の `default` SA）と
codex-workspace（`codex-workspace` SA）だけが、audience `drive-broker` の投影 token で
マイドライブ全域の検索・読み取り・作成・更新を呼べる。Google の refresh token は
Secret `drive-broker-state` にだけ置く。削除・ゴミ箱・共有・権限・公開・移動の API は無い。

- 現行仕様: Obsidian `Projects/google-drive-broker/spec.md`
- 本体: `scripts/broker.clj`（Babashka、port 8080 = API、8081 = 管理画面）
- CLI / スキル正本: `client/drive.sh`, `client/SKILL.md`（hermes-agent・codex-workspace に写し。CI が一致を確認）
- テスト: `bb tests/drive-broker/broker-test.bb`
- 管理画面: https://drive-broker.b0xp.io（arch `terraform/cloudflare/b0xp.io/k8s/drive_broker.tf`、Cloudflare Access の後ろ）

## 初回連携（Owner だけ）

1. Google Cloud Console で Drive API を有効にし、OAuth client（種類: デスクトップ アプリ）を作って JSON を取得する。
2. https://drive-broker.b0xp.io に Owner の GitHub で入り、JSON を貼って保存する。
3. 「同意 URL を作る」→ Google の同意画面で Drive（`https://www.googleapis.com/auth/drive`）を許可する。
4. 同意後に開けない `http://localhost:1/?...` の URL をアドレスバーから写し、画面 3 に貼る。

連携を最初からやり直すときは cluster 管理者が Secret `drive-broker-state` を消し、Pod を再起動する。
