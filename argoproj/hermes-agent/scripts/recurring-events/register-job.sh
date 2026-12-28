#!/usr/bin/env bash
# BOXP-1181: 定期イベントの cron 2 本を Hermes に登録する（同名・同じ script があれば更新。有効・停止の状態は変えない。同名で script が違えば何もせず拒否。仕様 決まり 15）。
#   argoproj/hermes-agent/scripts/recurring-events/register-job.sh [--dry-run|--pause|--resume]
# 旧 Codex Cron job recurring-events-apply を disable してから実行する（起動元は常に 1 つ。仕様 決まり 13）。
#   旧 job が有効なまま、または確かめられないときは --dry-run と --pause 以外を拒否する。
# 08:00 は静音時間なので配送も失敗の配送も local。10:00 は拾い直しと異常の報告。
# 戻すとき: --pause の後に codex_cron_jobs.bb enable recurring-events-apply。state.md は消さない。
set -euo pipefail
cd "$(dirname "$0")"
NS=hermes-agent
MODE=${1:-}
case "$MODE" in ""|--dry-run|--pause|--resume) ;; *) echo "usage: register-job.sh [--dry-run|--pause|--resume]" >&2; exit 64 ;; esac
JOBS=${CODEX_CRON_JOBS:-$HOME/Documents/obsidian-headless/BOXP/Infrastructure/Codex Cron/jobs.edn}
OLD=$(bb -e '(let [jobs (:jobs (clojure.edn/read-string (slurp (first *command-line-args*))))
                   old (filter #(= "recurring-events-apply" (:id %)) jobs)]
               (println (if (and (= 1 (count old)) (false? (:enabled (first old)))) "disabled" "enabled-or-unknown")))' "$JOBS" 2>/dev/null || echo enabled-or-unknown)
if [ "$OLD" != disabled ] && [ "$MODE" != --dry-run ] && [ "$MODE" != --pause ]; then
  echo "refuse: Codex Cron recurring-events-apply is $OLD; disable it first" >&2
  exit 1
fi
POD=$(kubectl get pods -n "$NS" -l app=hermes-agent -o jsonpath='{.items[0].metadata.name}')
kubectl exec -i -n "$NS" "$POD" -c hermes-agent -- env MODE="$MODE" OLD="$OLD" /command/s6-setuidgid hermes sh -c 'cd /opt/hermes && exec python3 -I -c "$0"' '
import os, sys
sys.path.insert(0, "/opt/hermes")
from cron.jobs import create_job, list_jobs, pause_job, resume_job, update_job
SCRIPT = "recurring_events_gate.sh"
BIN = "/opt/boxp/hermes-agent/recurring-events/recurring_events.bb"
STATE = "/home/boxp/Documents/obsidian-headless/BOXP/Infrastructure/Recurring Events/state.md"
prompt = sys.stdin.read()
common = dict(prompt=prompt, script=SCRIPT, enabled_toolsets=["terminal"])
JOBS = {
    "定期イベントの起票と担当の割り振り（毎日8時・通知なし）":
        dict(common, schedule="0 8 * * *", deliver="local", failure_deliver="local"),
    "定期イベントの拾い直しと異常の報告（毎日10時）":
        dict(common, schedule="0 10 * * *", deliver="boxp_notify:cron", failure_deliver="boxp_notify:cron"),
}
mode = os.environ["MODE"]
jobs = list_jobs(include_disabled=True)
others = [j["id"] for j in jobs if j.get("script") == SCRIPT and j.get("name") not in JOBS]
same = {name: [j for j in jobs if j.get("name") == name] for name in JOBS}
if others or any(len(v) > 1 for v in same.values()):
    sys.exit("refuse: duplicate jobs for %s: other=%s" % (SCRIPT, others))
foreign = [(j["id"], j.get("script")) for v in same.values() for j in v if j.get("script") != SCRIPT]
if foreign:
    sys.exit("refuse: same name but not our script: %s" % foreign)
missing = [p for p in (BIN, STATE, "/opt/data/scripts/" + SCRIPT) if not os.path.exists(p)]
if missing and mode not in ("--dry-run", "--pause"):
    sys.exit("refuse: not deployed or not migrated yet: %s" % missing)
for name, fields in JOBS.items():
    job = same[name][0] if same[name] else None
    if mode == "--dry-run":
        print("dry-run:", "update" if job else "create", name, "old=" + os.environ["OLD"], "missing=%s" % missing,
              {k: v for k, v in fields.items() if k != "prompt"})
        continue
    if mode in ("--pause", "--resume"):
        if job is None:
            print("absent:", name)
            continue
        job = pause_job(job["id"], "BOXP-1181 rollback") if mode == "--pause" else resume_job(job["id"])
    elif job:
        # 時刻は本人が変えていることがあるので触らない。
        job = update_job(job["id"], {k: v for k, v in fields.items() if k != "schedule"})
    else:
        job = create_job(name=name, timezone="Asia/Tokyo", **fields)
    print(job["id"], job["name"], "enabled=%s" % job.get("enabled"), job.get("schedule_display"), job.get("timezone"),
          job.get("deliver"), job.get("failure_deliver"), job.get("script"), job.get("next_run_at"))
' < recurring_events_prompt.md
