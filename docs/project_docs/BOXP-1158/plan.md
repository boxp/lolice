# BOXP-1158: コハコの道具構成の不一致警告を解消し、更新時の再発を防ぐ

## 原因
- 2026-12-08 23:54 JST から家 BFF が `hermes_toolsets_warning reason=mismatch added=mobile_device missing=` を出していた。
- 上流 Hermes 0.23.6 の公開プラグインカタログで `hermes-mobile-app-connector`（道具集 `mobile_device`: 端末の予定・リマインダ・健康・位置・連絡先・アラーム、push relay、dashboard 経路）が `default: true` になり、Hermes が起動時（12/08 12:44Z）に背景で自動インストール・有効化。14:45Z の再起動で読み込まれ `/v1/toolsets` に `mobile_device` が増えた。イメージ（sha-9d4638f）も lolice の設定も変わっていない。
- 本人が許可した道具ではないため、BFF の許可リストに足すのではなく Hermes 側で止める。

## 変更
1. `argoproj/hermes-agent/configmap.yaml` に `default_plugins.json`（上流の既定 plugin ごとの決定表: disabled / accepted）。今は `hermes-mobile-app-connector` を disabled、accepted は空。
2. `argoproj/hermes-agent/deployment.yaml` bootstrap-config に `PYDEFAULTS`: disabled の plugin を config.yaml の `plugins.disabled` に入れ `plugins.enabled` から外す（上流は disabled を優先し、既定インストールもしない）。ファイル・plugin-data・インストール記録は消さない。読めない形は書き換えず WARNING。
3. 回帰検査
   - `tests/hermes-agent/test_kohako_toolsets_contract.py`: 家と G2 の `KOHAKO_HERMES_TOOLSETS` が同じで、Hermes の api_server 道具 − `search` ＋ `kohako-hikae` と一致すること（PR ごと、既存の Manifest Validation）。
   - `scripts/hermes-default-plugins-check.bb` + `.github/workflows/hermes-default-plugins.yaml`: 公開カタログの `default: true` がすべて決定表に載っていること（関係 PR と毎日）。未決定・読めない時は失敗。
4. 警告・アラート（KohakoHermesToolsetsWarning）は抑止しない。権限追加なし。

## 仕様
- vault `Projects/kohako-home/toolset-check-spec.md` 決まり 9〜12 と例。Lean / TLA+ は不要（設定の決定表と 1 回の書き換えで、順序・並行で変わる状態がない）。

## 確認
- 配備後: bootstrap ログに `disabled default plugin hermes-mobile-app-connector`、Hermes の再起動後に家/G2 BFF の警告が出ない、ruler の KohakoHermesToolsetsWarning が inactive に戻る、家/G2 の会話が届く。

---

## 方針変更（2026-12-09、本人返信・CD-01）
「無効にするのではなく、あたらしい標準のプラグインは有効にして揃えるようにしたいです。今後増えるときも同様に」。上の無効化（#1806）を撤回し、公式既定 plugin は有効にして Hermes と家・G2 の BFF の道具構成を揃える。

### 変更
1. `default_plugins.json` を `{"accepted": {名前: {"toolsets": [...], "source": ...}}}` に変更。`hermes-mobile-app-connector` → `["mobile_device"]`。disabled の仕組みは削除。
2. bootstrap `PYDEFAULTS`: accepted の plugin を `plugins.disabled` から外し、ディレクトリがあれば `plugins.enabled` に足す（上流は記録済みの既定を自動で再有効化しないため）。読めない形は WARNING で書き換えない。
3. 家・G2 の `KOHAKO_HERMES_TOOLSETS` に `mobile_device` を追加（15 個）。
4. 回帰: 静的検査は「api_server − search ＋ kohako-hikae ＋ accepted の道具集」と両 BFF の一致。カタログ検査は default が accepted に無ければ失敗。
5. 取り込み経路: `scripts/hermes-default-plugins-check.bb --write` が新しい公式既定をカタログ固定 commit のソースの `toolset=` から読んで表と両 BFF に足す。毎日の workflow の `take-in` job がブランチ `hermes-default-plugins/update` に push して PR を作る（作れない時は compare URL を出して失敗）。verified tier（第三者）は自動で取り込まず失敗のまま。
6. 認証・操作承認（G2 gate 等）、端末ペアリング、push relay 設定は変えない。plugin は未ペアリング・relay 未設定では送信しない。

### 確認
- 配備後: bootstrap ログ `enabled default plugin hermes-mobile-app-connector`、Hermes `/v1/toolsets` が mobile_device を含む 15 個、両 BFF の許可リストと一致、警告 0 件・アラートなし、家/G2 の会話継続。
- 差分検知: 一時的なコピーで mobile を外すと検査が失敗し、`--write` が実カタログ・実ソースから mobile_device を読んで元の表・BFF と同じ値に戻すことを確認済み。
