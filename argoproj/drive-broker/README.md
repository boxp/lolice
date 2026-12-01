# drive-broker (BOXP-815)

Google Drive の仲介サービス。Hermes（`hermes-agent` namespace の `default` SA）と
codex-workspace（`codex-workspace` SA）だけが、audience `drive-broker` の投影 token で
マイドライブ全域の検索・読み取り・作成・更新を呼べる。Google の refresh token は
Secret `drive-broker-state` にだけ置く。削除・ゴミ箱・共有・権限・公開・移動の API は無い。
数 GB のファイルは `drive.sh upload` / `drive.sh download`（BOXP-886）で 8 MiB ずつ中継し、中断しても再実行で続きから、最後に sha256 を照合する（broker のメモリは大きさに依らず一定）。

- 現行仕様: Obsidian `Projects/google-drive-broker/spec.md`
- 本体: `scripts/broker.clj`（Babashka、port 8080 = API、8081 = 管理画面）
- CLI / スキル正本: `client/drive.sh`, `client/SKILL.md`（hermes-agent・codex-workspace に写し。CI が一致を確認）
- テスト: `bb tests/drive-broker/broker-test.bb`、`bb tests/drive-broker/transfer-test.bb`（大容量転送）
- 管理画面: https://drive-broker.b0xp.io（Cloudflare Access の後ろ）。DNS・Access・Tunnel の公開経路はこのリポジトリではなく arch 側で作る: https://github.com/boxp/arch/pull/15915 （`terraform/cloudflare/b0xp.io/k8s/drive_broker.tf` と k8s tunnel の ingress）。**arch の PR が merge・apply されるまで管理画面には届かず、初回連携はできない。** API（port 8080）は cluster 内だけで使うので、arch 側が無くても broker 自体は起動し、`/v1/status` は `connected=false`、他の操作は 503 `not_connected` を返す。

## 初回連携（Owner だけ）

前提: arch PR #15915 が merge され、terraform apply で `drive-broker.b0xp.io` の DNS・Access・Tunnel ルートができていること（`curl -sI https://drive-broker.b0xp.io` が Cloudflare Access のログインへ転送されれば届いている）。

1. Google Cloud Console で Drive API を有効にし、OAuth client（種類: デスクトップ アプリ）を作って JSON を取得する。
2. https://drive-broker.b0xp.io に Owner の GitHub で入り、JSON を貼って保存する。
3. 「同意 URL を作る」→ Google の同意画面で Drive（`https://www.googleapis.com/auth/drive`）を許可する。
4. 同意後に開けない `http://localhost:1/?...` の URL をアドレスバーから写し、画面 3 に貼る。

連携を最初からやり直すときは cluster 管理者が Secret `drive-broker-state` を消し、Pod を再起動する。
