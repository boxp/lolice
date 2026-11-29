# BOXP-815 計画: Hermes と Task Board runner から Google Drive を検索・更新する

1. Drive 専用の仲介サービス drive-broker（Babashka、namespace drive-broker）を新設する。Google の OAuth トークンは broker の Secret だけに置き、Gmail/Calendar の既存認可とは分ける。
2. 呼び出し元は Kubernetes の投影 ServiceAccount token（audience drive-broker）で認証し、broker が TokenReview で Hermes と codex-workspace の SA だけを通す。
3. 操作は状態確認・検索・取得・読み取り・作成・更新（名前と中身）の 6 つだけ。削除・ゴミ箱・共有・権限・公開・移動の道は作らない。書き込みは呼び名ごとに 10 分 20 回まで。
4. 管理画面（8081）は drive-broker.b0xp.io（Cloudflare Access + tunnel の JWT 必須、arch）からだけ。Owner が OAuth client JSON を貼り、同意して localhost の URL を貼る。
5. テスト（tests/drive-broker）は仕様の例から書き、模擬 TokenReview / Secret / Google API 相手に確認する。
6. 配備後、Owner の同意を経て、Hermes と runner 起動の Claude/Codex からテスト専用ファイルの作成・更新・読戻しと範囲外の拒否を実地確認する。既存の私的資料は変更しない。

仕様: Obsidian Projects/google-drive-broker/spec.md
