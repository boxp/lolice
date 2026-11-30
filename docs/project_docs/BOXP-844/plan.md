# BOXP-844: Hermes 再起動で中断した Task Board 通知を安全に回収する

- 現行仕様: vault `Projects/task-board-events/spec.md`（この票で新設。規則 A・B・C）
- 調査: vault `Projects/task-board-events/BOXP-843-hermes-restart-notify-loss.md`（BOXP-843）
- 承認: BOXP-843 の通知への Owner の「はい」（家経由、A→B→C を別票で実装）

## 問題

Hermes は同じ event id を新しい処理にせず、再起動で切れた受付もやり直さない（設計どおり）。
配送係は送るたびに本文の `attempt`・`redelivery` を変えていたため、送り直しが `admission_conflict`（503）で拒否され続け、
40 回で `failed/` に入り、誰にも知らされなかった（BOXP-815・BOXP-395）。

## 変更

| 規則 | 内容 | 場所 |
|---|---|---|
| A | 送り直しで本文を変えない（`attempt`・`redelivery` を本文と文面から外し、回数は header `x-delivery-attempt`。`notify_mode` は配送の最初の送信で固定） | arch `task_board_events.bb`、lolice `configmap.yaml` |
| B | handled も受領記録も無いまま timeout した id は、取り置き印（`delivery-claims`、owner `redelivery`）→ 猶予 → 派生 id `<元 id>-rd<N>` で再配送。猶予中の記録が優先。朝のまとめも同じ | arch、lolice gate（取り置き印の id は家にも写さない） |
| C | 送信・再配送を使い切って送信の記録が無い通知は、全 id に取り置き印を出してから、Hermes を通さず家の受信箱へ `<元 id>.lost` を 1 件と ERROR log `notify-lost`。この版で `failed/`・`unhandled/` に入ったもの（`:lost-check`）だけが対象 | arch |

対象外（票の Acceptance Criteria のとおり）: Hermes 本体への patch、過去の実通知の一括再送、権限拡大、既存の重複防止の緩和。
過去に `failed/`・`unhandled/` へ入った event は `:lost-check` が無いので知らせない（一括の再通知にならない）。

## 仕様先行・モデル

- TLA+ を使う: `tests/codex-workspace/tla-notify-redelivery-model/`。配送係・Hermes（再起動）・gate の交互実行で、
  二重に届かない・黙って失わない・知らせた後に届かない・終わる・再起動 1 回なら届く、を 6 版 × 5 性質で検査。
  `expected.tsv` は TLC 実行前に記入し、small・large とも一致。
- Lean は使わない: 1 操作ずつの規則は reconcile の分岐（入力 → 判定）で、黒箱テストで直接確かめる。
- テスト（先に失敗を確認）: arch `tests/codex-workspace/task-board-events-test.sh` に 4 件追加・2 件更新（偽 Hermes に
  「同じ id で本文が違えば 503」「受け付けて応答を返さない」を追加）。lolice `boxp_notify_check.py` に 2 件、
  `tests/hermes-agent/test_bootstrap.py` に文面の検査 1 件。

## 反映の順序（保留通知を失わないため）

1. **lolice を先に merge**（文面から `{attempt}`・`{redelivery}` を外す + gate）。Argo CD の同期で Hermes が 1 回再起動する。
   - 同期の前に `outbox/pending/` に `:accepted` で handled 待ちの event が無いことを確かめる（あれば handled を待つ）。
     再起動と重なると、その event はこの票の前の版の扱い（同じ id の再配送）になる。
   - 古い配送係は本文に `attempt` を入れ続けるが、文面は使わないだけなので害はない（送り直しの 503 は手順 2 の反映まで続く）。
2. **arch を merge** → codex-workspace の image 更新で配送係が再起動する。
   - 切替の前に `outbox/pending/` に `:pending` で `:attempts` が 1 以上の event（送り直し中）が無いことを確かめる。
     あると、古い本文で受け付けられた id に新しい本文を送るので 503 が続く（従来と同じ失敗で、切替後に増えはしない）。
3. 復帰確認: 次の通知が `accepted` → handled で `done/` に入ること、`[events] tick` に `:lost` が出ること、
   Loki に `notify-lost` が無いこと（あれば内容を確認）。

## 保証の強さと残る限界

- 仕様が正しい: Owner と担当が読む。
- モデルの性質: 通知 1 件・小さい上限での TLC。vault の同期の遅れ（猶予 300 秒より短いと仮定）・`uncertain`・[SILENT]・
  朝のまとめ自身の再送・複数通知は扱わない。
- 実装とモデル: 黒箱テストの代表手順だけで一致を見ている（全手順の再生はしていない）。本当の並行は見ていない。
- 残る二重の可能性: vault の同期が猶予（300 秒）より遅れたとき、取り置き印が gate に見える前に元の返答が送られうる
  （朝のまとめの取り置きと同じ前提）。
