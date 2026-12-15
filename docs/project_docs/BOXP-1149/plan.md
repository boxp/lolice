# BOXP-1149: 監視 cron の登録票照合を未確認のまま次回へ持ち越して自動再試行する

> 仕様の正本: Obsidian vault `Projects/task-board-monitor-reconcile/spec.md`。Kohako への引継ぎ: 同 `hermes-handoff.md`。

## 背景

監視 cron の登録票照合は、その場で書いたインライン script による比較が無人実行の承認ゲートで止まると
「一部未完了」で終わり、未照合分を次回へ持ち越す仕組みが無かった。

## 変更（この PR）

1. `argoproj/hermes-agent/scripts/supervision-reconcile/supervision_reconcile.bb`（collect / ack / status）。
   比較の基準を「最後に ack した指紋」にし、止まった回・ack されなかった回の変化を次の collect に `retry` で自動的に再度出す。
   vault・runbook は読むだけ、書くのは `/opt/data/cache/supervision-reconcile/` だけ。heredoc・`-c` を使わない 1 コマンド。
2. init container が Pod 起動ごとに `/opt/data/scripts/supervision_reconcile.bb` へ上書きで置く（既存 incident.bb と同じ形）。
3. テスト: 仕様の例 E1-E10 と、Lean モデル（`tests/hermes-agent/lean/Reconcile.lean`）が出した深さ 4 の全 1296 事象列の表を実装へ流す。

## 対象外

- cron の prompt・頻度・model の変更（Kohako が正規経路で prompt に段落を足す。BOXP-395 の取り決め）、新規 cron、承認設定（`approvals.cron_mode`）の緩和、票の再投入。

## 反映後の確認

- Kohako が prompt に段落を足した後の cron の回で、collect → ack が通り heredoc の拒否が無いこと、変化が retry で持ち越され重複通知が無いことを Langfuse の trace と配送の写しで確認する。
