#!/usr/bin/env bash
# BOXP-797: 起床前の空調予約を Hermes の cron job として登録する（同名があれば更新）。
#   argoproj/hermes-agent/scripts/nature-remo/register-job.sh [--dry-run]
# - 本人が wakeup-spec.md 6 の項目を確かめ、wakeup.edn を :enabled true にした PR が配備された後に一度だけ実行する。
#   配備中の設定が無効（:enabled false）なら --dry-run 以外は登録を拒否する（本番予約を先に作らない）。
# - LLM は起動しない（no_agent、script だけ）。配送は local・失敗の配送も local（起床前に通知音を出さない）。
# - 時刻は設定の :wake-time − :lead-minutes（Asia/Tokyo）。grace は 0（遅れた分を取り戻して後から送らない）。
# - 同じ script を使う job が別名で残っていたら登録を止める（重複 job を作らない）。
set -euo pipefail
NS=hermes-agent
POD=$(kubectl get pods -n "$NS" -l app=hermes-agent -o jsonpath='{.items[0].metadata.name}')
DRY=${1:-}
SCHED=$(kubectl exec -n "$NS" "$POD" -c hermes-agent -- /command/s6-setuidgid hermes /opt/data/scripts/nature_remo_wakeup.sh schedule)
STATE=${SCHED%% *}
CRON=${SCHED#* }
if [ "$STATE" != "enabled" ] && [ "$DRY" != "--dry-run" ]; then
  echo "refuse: /etc/nature-remo/wakeup.edn is :enabled false (本人確認後の PR で有効にしてから登録する)" >&2
  exit 1
fi
kubectl exec -i -n "$NS" "$POD" -c hermes-agent -- env DRY="$DRY" CRON="$CRON" STATE="$STATE" /command/s6-setuidgid hermes sh -c 'cd /opt/hermes && exec python3 -I -c "$0"' '
import os, sys
sys.path.insert(0, "/opt/hermes")
from cron.jobs import create_job, list_jobs, update_job
NAME = "Nature Remo 起床前の空調（寝室・通知なし）"
SCRIPT = "nature_remo_wakeup.sh"
fields = dict(prompt="", schedule=os.environ["CRON"], deliver="local", failure_deliver="local",
              script=SCRIPT, no_agent=True, grace_minutes=0)
jobs = list_jobs(include_disabled=True)
same = [j for j in jobs if j.get("name") == NAME]
others = [j["id"] for j in jobs if j.get("script") == SCRIPT and j.get("name") != NAME]
if others or len(same) > 1:
    sys.exit("refuse: duplicate jobs for %s: same-name=%s other=%s" % (SCRIPT, [j.get("id") for j in same], others))
if os.environ.get("DRY"):
    print("dry-run:", "update" if same else "create", NAME, "config=" + os.environ["STATE"],
          {k: v for k, v in fields.items() if k != "prompt"})
    sys.exit(0)
if same:
    job = update_job(same[0]["id"], fields)
else:
    job = create_job(name=NAME, timezone="Asia/Tokyo", **fields)
print(job["id"], job["name"], job.get("schedule_display"), job.get("deliver"), job.get("failure_deliver"),
      job.get("no_agent"), job.get("script"), job.get("timezone"), job.get("next_run_at"))
'
