# BOXP-852: arch・lolice の Renovate 監視漏れの棚卸しと是正

## 目的
固定依存 (版・commit・digest・checksum) を Renovate の **実抽出** と照合し、監視漏れを是正する。
今後追加される固定も追加 PR の時点で検出し、漏れていれば merge 前に止める (TD-01)。

## 方式
1. `scripts/renovate-coverage/run.sh`: `renovate --platform=local --dry-run=extract` の report と
   `check.bb` の候補 (pin / checksum / image / url / action) を照合。
2. 判定: covered / excepted (台帳) / checksum-companion / detected-skipped / uncovered。
   uncovered・detected-skipped・陳腐化した台帳項目は失敗。report が取れなければ fail-closed (exit 2)。
3. 例外台帳 `.github/renovate-coverage-exceptions.yaml` は reason / alternative / review 必須。
4. CI: `chainsaw.yaml` の job `renovate-coverage` (必須 status-check の needs)。
5. 既存漏れは custom manager 追加 (checksum 併置・pstack は automerge しない) か台帳で是正。
6. boxp/arch にも同じ検査を置く (boxp/arch#15932)。

## 守ること
- pstack (cursor/plugins) は PR 作成までで自動 merge しない。
- 署名・checksum の検証は弱めない。既存の手動 merge・承認制 (K8S-HOLD 等) を変えない。
- 依存そのものの一括更新はしない (監視設定だけを変える)。

## 検証
- 仕様の具体例テスト: `bb tests/renovate-coverage/check_test.bb`。
- 実 repo: 現行 main + 本変更で exit 0、未監視の `ARG PROBE_TOOL_VERSION=1.2.3` を足すと uncovered で exit 1。
- 週次 lookup 検査: `bb tests/renovate-coverage/lookup_test.bb`、`.github/workflows/renovate-coverage-weekly.yaml` (schedule・PR) が `scripts/renovate-coverage/lookup.sh` を実行し、lookup 失敗 (lookup-exceptions に無いもの) で失敗、更新停滞は job summary に報告のみ (仕様 9 章)。
- Lean / TLA+ は使わない: 状態・順序・並行の無い入力→判定の関数のため、具体例テストと実抽出で確かめる。

仕様の正本: Obsidian `Projects/renovate-coverage-audit/coverage-gate-spec.md`。
