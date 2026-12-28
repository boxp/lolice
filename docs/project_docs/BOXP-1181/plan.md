# BOXP-1181 定期イベントの起動元を Hermes cron へ移す（lolice 側）

仕様の正本は vault `Projects/recurring-events/spec.md` 決まり 12・13、切替手順は boxp/arch `docs/project_docs/BOXP-1181/plan.md`。

- `scripts/recurring-events/recurring_events_gate.sh`: cron の前処理。Pod 起動時に `/opt/data/scripts` へ置く。候補も未報告の異常も無ければ LLM を起動しない。
- `recurring_events_prompt.md`: コハコへの指示（担当の選び方、本人専用の作業を渡さないこと）。
- `register-job.sh`: 08:00（配送なし）と 10:00（拾い直し・異常の報告）の 2 本を登録する。旧 Codex Cron job が disabled と確かめられなければ登録しない。

merge だけでは job は作られない。評価器は Hermes image（boxp/arch）に入る。
戻し方: `register-job.sh --pause` → `codex_cron_jobs.bb enable recurring-events-apply`。`state.md` は消さない。

Lean / TLA+ は使わない（配線と設定、拒否条件は直接テストした）。
