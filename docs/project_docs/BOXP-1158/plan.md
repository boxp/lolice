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
