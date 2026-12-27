"""BOXP-360: read-only /metrics for the AI ops ledger exposition file.

Serves only the low-cardinality metrics.prom written by the ledger writer (no IDs, no bodies).
A missing or stale file is reported by ai_ops_metrics_file_present / _age_seconds instead of
failing the scrape, so collector problems stay visible without touching the workload.

BOXP-372: also serves the subscription usage exposition (rate-limit windows and extra-usage
state, no IDs or bodies) with its own ai_subscription_metrics_file_present / _age_seconds.

BOXP-204: also serves the agent CLI auth expiry exposition (non-secret expiry timestamps and
enums written by agent_auth_expiry.bb, never a token) with ai_agent_auth_metrics_file_present /
_age_seconds.

BOXP-883: also serves the Task Board Waiting observation (ai-ops/wait.prom written by the
runner: record counts by state, oldest age, due-but-unprocessed count, expired by category; no
IDs) with codex_task_board_wait_metrics_file_present / _age_seconds.

BOXP-909: also serves the obsidian-git-mirror cycle observation (~/.obsidian-git-mirror/metrics.prom:
last cycle/success timestamps, consecutive failures, last result enum; no paths or bodies) with
obsidian_git_mirror_metrics_file_present / _age_seconds.

BOXP-924: also serves the non-Kubernetes delivery exposition (ai-ops/delivery.prom written by
delivery_metrics.bb collect: numbers and fixed enums only, no titles, SHAs or URLs) with
delivery_metrics_file_present / _age_seconds.

BOXP-1314: also serves the quota estimate exposition (ai-ops/quota-estimate.prom written by
quota_estimate.bb collect: estimated vs measured window usage, judgement enums, unestimated tokens
by model name; no tickets, titles or bodies) with ai_quota_estimate_metrics_file_present / _age_seconds.

BOXP-570: also serves ai_ops_ticket_title_info{ticket,title} so the authenticated Grafana
dashboard can show each ticket ID with its current title. Every ticket file and every ticket
with a run directory is listed (so no ticket in the Langfuse usage drops out of the selector),
at most TICKET_TITLE_LIMIT (newest IDs first), with the title from the ticket file's
"# BOXP-N: title" heading. A missing file or heading gives title="" (the dashboard then shows the ID only);
nothing is guessed. Titles stay inside the cluster (Prometheus, Grafana); no body is read
beyond the heading.

BOXP-769: also serves lolice_incident_* from the incident records (Incidents/Tickets/INC-N.md,
Incidents/Synthetic/SYN-N.md frontmatter, schema incident/v1). Labels are IDs and enums only;
titles and evidence text are never exported.

BOXP-1156 (INC-14 AI-2): also serves codex_review_* from the runner's review usage records
(runs/BOXP-N/<run>/codex-review-*-usage.jsonl): review attempts by model/result/window and the
number of distinct PRs stopped by a provider safety refusal. Labels are model, result and window
only; PR URLs are read only to count distinct PRs and never exported (spec: Obsidian
Projects/codex-review-refusal-monitoring/spec.md).

BOXP-1459: also serves ai_aux_* (auxiliary model evaluation calls and verdicts on synthetic cases) from
the JSONL ledger that aux_eval.bb appends to; see aux_metrics.py.
"""
import os
import json
import math
import re
import sys
from datetime import datetime, timezone
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import aux_metrics  # BOXP-1459: same file in both ai-ops-metrics

AUX_LEDGER_DIR = os.environ.get("AI_AUX_LEDGER_DIR", "")
PATH = os.environ.get("AI_OPS_METRICS_FILE", "/data/ai-ops/metrics.prom")
SUBSCRIPTION_PATH = os.environ.get("AI_SUBSCRIPTION_METRICS_FILE", "")
AGENT_AUTH_PATH = os.environ.get("AI_AGENT_AUTH_METRICS_FILE", "")
WAIT_PATH = os.environ.get("AI_WAIT_METRICS_FILE", "")
OBSIDIAN_GIT_MIRROR_PATH = os.environ.get("OBSIDIAN_GIT_MIRROR_METRICS_FILE", "")
DELIVERY_PATH = os.environ.get("DELIVERY_METRICS_FILE", "")
QUOTA_ESTIMATE_PATH = os.environ.get("QUOTA_ESTIMATE_METRICS_FILE", "")
PREPAID_DIR = os.environ.get("AI_PREPAID_DIR", "")
PORT = int(os.environ.get("PORT", "9464"))
MAX_BYTES = 1024 * 1024
TICKET_RUNS_DIR = os.environ.get("TICKET_RUNS_DIR", "")
TICKETS_DIR = os.environ.get("TICKETS_DIR", "")
TICKET_TITLE_LIMIT = 5000
TICKET_TITLE_CHARS = 60
TICKET_TITLE_TTL = 300
TICKET_ID = re.compile(r"BOXP-\d{1,6}")
_title_cache = {"at": 0.0, "body": b""}


def read_exposition(path):
    body, present, age = b"", 0, -1
    try:
        with open(path, "rb") as fh:
            body = fh.read(MAX_BYTES)
        present, age = 1, int(time.time() - os.path.getmtime(path))
    except OSError:
        pass
    if body and not body.endswith(b"\n"):
        body += b"\n"
    return body, present, age


def file_metrics(prefix, what, present, age):
    return (f"# HELP {prefix}_file_present Whether the {what} exposition file was readable.\n"
            f"# TYPE {prefix}_file_present gauge\n"
            f"{prefix}_file_present {present}\n"
            f"# HELP {prefix}_file_age_seconds Seconds since the {what} exposition file was written (-1 if missing).\n"
            f"# TYPE {prefix}_file_age_seconds gauge\n"
            f"{prefix}_file_age_seconds {age}\n").encode()


def prepaid_timestamp(value, utc_only=False):
    if not isinstance(value, str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})", value):
        raise ValueError("invalid timestamp")
    dt = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if utc_only and dt.utcoffset().total_seconds() != 0:
        raise ValueError("baseline must be UTC")
    return dt.timestamp()


def prepaid_number(value):
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError("invalid number")
    value = float(value)
    if not math.isfinite(value):
        raise ValueError("invalid number")
    return value


def prepaid_read(path):
    try:
        with open(path, "rb") as fh:
            oversized = os.fstat(fh.fileno()).st_size > MAX_BYTES
            data = fh.read(MAX_BYTES)
        return data, oversized, True
    except OSError:
        return b"", False, False


def prepaid_metrics(directory):
    provider = 'provider="gemini_api"'
    scope = provider + ',scope="billing_account"'
    lines = []
    def metric(name, help_text, samples):
        lines.extend((f"# HELP {name} {help_text}", f"# TYPE {name} gauge"))
        lines.extend(f"{name}{{{labels}}} {value}" for labels, value in samples)
    def label(value, allowed):
        return value if value in allowed else "other"

    data, oversized, readable = prepaid_read(os.path.join(directory, "baseline.json"))
    baseline = None
    try:
        if not readable or oversized:
            raise ValueError("unreadable baseline")
        obj = json.loads(data)
        if not isinstance(obj, dict) or obj.get("schema") != "gemini-prepaid-baseline/v1":
            raise ValueError("invalid schema")
        amount = prepaid_number(obj.get("amount"))
        currency, source = obj.get("currency"), obj.get("source")
        if not isinstance(currency, str) or not currency or not isinstance(source, str):
            raise ValueError("invalid labels")
        observed = prepaid_timestamp(obj.get("observed_at"), utc_only=True)
        baseline = (amount, currency, source, observed)
    except (ValueError, TypeError, OverflowError, UnicodeError, OSError, RecursionError):
        pass
    # The ledger only covers usage if a producer attests that it records every call
    # since (at or before) the baseline. An empty ledger without that attestation is
    # "usage not tracked", never zero usage.
    data, oversized, coverage_readable = prepaid_read(os.path.join(directory, "coverage.json"))
    covered = False
    try:
        if coverage_readable and not oversized:
            obj = json.loads(data)
            if not isinstance(obj, dict) or obj.get("schema") != "gemini-prepaid-coverage/v1":
                raise ValueError("invalid schema")
            clients = obj.get("clients")
            if not isinstance(clients, list) or not clients or not all(isinstance(c, str) and c for c in clients):
                raise ValueError("invalid clients")
            since = prepaid_timestamp(obj.get("recording_since"), utc_only=True)
            covered = baseline is not None and since <= baseline[3]
    except (ValueError, TypeError, OverflowError, UnicodeError, OSError, RecursionError):
        covered = False
    data, oversized, ledger_present = prepaid_read(os.path.join(directory, "usage.jsonl"))
    invalid = int(oversized)
    totals = {"estimate": 0.0, "actual": 0.0}
    count, last, mismatch = 0, None, False
    for line in data.splitlines():
        if not line.strip():
            continue
        try:
            obj = json.loads(line)
            if not isinstance(obj, dict):
                raise ValueError("invalid event")
            ts = prepaid_timestamp(obj.get("ts"))
            cost = prepaid_number(obj.get("estimated_cost"))
            currency, basis = obj.get("currency"), obj.get("basis")
            if cost < 0 or not isinstance(currency, str) or not currency or basis not in totals or not isinstance(obj.get("client"), str) or not isinstance(obj.get("model"), str):
                raise ValueError("invalid event")
            last = ts if last is None else max(last, ts)
            if baseline and ts > baseline[3]:
                if currency != baseline[1]:
                    mismatch = True
                total = totals[basis] + cost
                if not math.isfinite(total):
                    raise ValueError("usage total overflow")
                totals[basis] = total
                count += 1
        except (ValueError, TypeError, OverflowError, UnicodeError, OSError, RecursionError):
            invalid += 1
    state = ("baseline_missing" if not readable and not os.path.exists(os.path.join(directory, "baseline.json")) else
             "baseline_invalid" if not baseline else
             # An absent/unreadable ledger is "unknown usage", never zero usage.
             "usage_ledger_missing" if not ledger_present else
             "usage_coverage_unconfirmed" if not covered else "currency_mismatch" if mismatch else
             "usage_ledger_invalid" if invalid else "ok")
    # Google provides no official API for the actual prepaid balance.
    metric("ai_prepaid_balance_actual_state", "Availability of the actual prepaid balance.", [(scope + ',state="unsupported"', 1)])
    metric("ai_prepaid_baseline_present", "Whether the baseline is readable and valid.", [(provider, int(baseline is not None))])
    currency_label = label(baseline[1], {"USD", "JPY", "EUR"}) if baseline else None
    metric("ai_prepaid_baseline_amount", "Owner observed baseline amount.", [(scope + f',currency="{currency_label}",source="{label(baseline[2], {"ai_studio_ui_owner"})}"', baseline[0])] if baseline else [])
    metric("ai_prepaid_baseline_observed_timestamp_seconds", "Baseline observation timestamp.", [(provider, baseline[3])] if baseline else [])
    metric("ai_prepaid_usage_ledger_present", "Whether the usage ledger is readable.", [(provider, int(ledger_present))])
    metric("ai_prepaid_usage_coverage_confirmed", "Whether a producer attests the ledger covers all usage since the baseline.", [(provider, int(covered))])
    metric("ai_prepaid_usage_ledger_invalid_lines", "Number of invalid usage ledger lines.", [(provider, invalid)])
    metric("ai_prepaid_tracked_usage_since_baseline", "Tracked usage after the baseline by basis.", [(provider + f',currency="{currency_label}",basis="{basis}"', total) for basis, total in totals.items()] if baseline and ledger_present else [])
    metric("ai_prepaid_tracked_usage_events_since_baseline", "Number of valid events after the baseline.", [(provider, count)] if baseline and ledger_present else [])
    metric("ai_prepaid_usage_last_event_timestamp_seconds", "Latest valid usage event timestamp.", [(provider, last)] if last is not None else [])
    metric("ai_prepaid_balance_estimated_remaining", "Estimated remaining balance.", [(scope + f',currency="{currency_label}"', baseline[0] - sum(totals.values()))] if state == "ok" else [])
    metric("ai_prepaid_estimate_state", "One-hot estimate state.", [(provider + f',state="{s}"', int(state == s)) for s in ("ok", "baseline_missing", "baseline_invalid", "usage_ledger_missing", "usage_ledger_invalid", "currency_mismatch", "usage_coverage_unconfirmed")])
    metric("ai_prepaid_metrics_generated_timestamp_seconds", "Collector generation timestamp.", [(provider, time.time())])
    return ("\n".join(lines) + "\n").encode()


def ticket_title(tickets_dir, ticket):
    try:
        with open(os.path.join(tickets_dir, ticket + ".md"), "rb") as fh:
            head = fh.read(16 * 1024).decode("utf-8", "replace")
    except OSError:
        return ""
    m = re.search(r"^# " + re.escape(ticket) + r":[ \t]*(.+)$", head, re.M)
    if not m:
        return ""
    # Prometheus label value and the Grafana variable regex: no quotes, backslashes or control chars.
    title = re.sub(r"[\x00-\x1f\x7f]", " ", m.group(1)).replace("\\", "＼").replace('"', "”").strip()
    title = re.sub(r"\s+", " ", title)
    return title[:TICKET_TITLE_CHARS - 1] + "…" if len(title) > TICKET_TITLE_CHARS else title


def ticket_title_metrics(runs_dir, tickets_dir, now=None):
    # Every ticket file (the Task Board's ticket set) plus every ticket with a run directory, so any
    # ticket that can appear in the Langfuse usage is selectable; a run without a file keeps title="".
    ids = set()
    for directory, suffix in ((tickets_dir, ".md"), (runs_dir, "")):
        if not directory:
            continue
        try:
            names = [e.name for e in os.scandir(directory)]
        except OSError:
            continue
        for name in names:
            tid = name[:-len(suffix)] if suffix and name.endswith(suffix) else (name if not suffix else "")
            if TICKET_ID.fullmatch(tid):
                ids.add(tid)
    ordered = sorted(ids, key=lambda t: int(t.split("-", 1)[1]), reverse=True)
    lines = ["# HELP ai_ops_ticket_title_info Current title of each Task Board ticket (empty if unknown).",
             "# TYPE ai_ops_ticket_title_info gauge"]
    lines += [f'ai_ops_ticket_title_info{{ticket="{t}",title="{ticket_title(tickets_dir, t)}"}} 1' for t in ordered[:TICKET_TITLE_LIMIT]]
    lines += ["# HELP ai_ops_ticket_title_truncated Whether tickets were left out by the series limit.",
              "# TYPE ai_ops_ticket_title_truncated gauge",
              f"ai_ops_ticket_title_truncated {int(len(ordered) > TICKET_TITLE_LIMIT)}"]
    return ("\n".join(lines) + "\n").encode()


def cached_ticket_titles():
    now = time.time()
    if now - _title_cache["at"] > TICKET_TITLE_TTL:
        _title_cache["body"] = ticket_title_metrics(TICKET_RUNS_DIR, TICKETS_DIR, now)
        _title_cache["at"] = now
    return _title_cache["body"]


# ---- BOXP-769: incident records -> lolice_incident_* (spec: Obsidian Projects/lolice-incident-recovery/spec.md) ----
INCIDENTS_DIR = os.environ.get("INCIDENTS_DIR", "")
INCIDENT_LIMIT = 2000
INCIDENT_TTL = 60
_incident_cache = {"at": 0.0, "body": b""}
INCIDENT_FILE = re.compile(r"(INC|SYN)-\d{1,6}")
INCIDENT_TIME_FIELDS = (("started", "started"), ("detected", "detected"), ("cause_deployed_at", "cause_deployed"),
                        ("recovery_at", "recovery_action"), ("impact_resolved", "impact_resolved"))
INCIDENT_ENUMS = {
    "cause": {"", "deployment", "non_deployment", "unknown"},
    "recovery": {"", "rollback", "revert", "hotfix", "forward_fix", "restart", "manual_op", "self_healed", "external",
                 "unknown"},
}
REDEPLOY = {"rollback", "revert", "hotfix", "forward_fix"}
NO_REDEPLOY = {"restart", "manual_op", "self_healed", "external"}
SAFE_LABEL = re.compile(r"[^A-Za-z0-9_.:/-]")
INCOMPLETE_REASONS = ("unreadable", "unterminated", "no_frontmatter", "bad_name", "over_limit")
# BOXP-785 (spec 7.3, 8.2): follow-up stage per record, open dedupe keys, runner-side watcher state, drill switch.
INCIDENT_WATCH_STATUS_FILE = os.environ.get("INCIDENT_WATCH_STATUS_FILE", "")
# BOXP-1439 (spec 13.1): starts the runner's disk guard holds back. Counts and times only, no ticket ids.
START_GUARD_FILE = os.environ.get("START_GUARD_FILE", "")
INCIDENT_DRILL_FILE = os.environ.get("INCIDENT_DRILL_FILE", "")
# BOXP-800 (spec 11.4): state of the hand-off pass that links open records to Task Board tickets (counts only).
INCIDENT_HANDOFF_STATUS_FILE = os.environ.get("INCIDENT_HANDOFF_STATUS_FILE", "")
INCIDENT_HANDOFF_STATES = ("active", "waiting_human", "stalled", "error")
INCIDENT_DRILL_MAX_SECONDS = 7200
# BOXP-1161 (spec 12.5): daily alert review state. Identifiers and enums only; no titles or evidence text.
ALERT_REVIEW_STATUS_FILE = os.environ.get("ALERT_REVIEW_STATUS_FILE", "")
ALERT_REVIEW_KINDS = ("repeating", "persistent", "monitoring_gap", "recurred", "new_incident")
ALERT_REVIEW_ATTENTION_SECONDS = 23 * 3600
ALERT_REVIEW_ATTENTION_LIMIT = 20
ALERT_REVIEW_LABEL = re.compile(r"[A-Za-z0-9_.:/-]{1,80}")
ALERT_REVIEW_INCIDENT = re.compile(r"(?:INC|SYN)-\d{1,9}")
INCIDENT_KEY = re.compile(r"[A-Za-z0-9_.:/-]{1,80}")
FOLLOWUP_TIME_FIELDS = ("acknowledged", "postmortem_at", "closed")


def label_value(v):
    """Prometheus text-format escaping, applied to every label value right before output (fail-closed)."""
    return str(v).replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n")


def labels(**kv):
    return ",".join(f'{k}="{label_value(v)}"' for k, v in kv.items())


def parse_incident_time(value):
    """UTC. ISO-8601 ('...Z' / offset) or the older 'YYYY-MM-DD HH:mm' (taken as UTC). None if unreadable."""
    v = value.strip()
    for fmt in ("%Y-%m-%d %H:%M", "%Y-%m-%d %H:%M:%S"):
        try:
            return int(datetime.strptime(v, fmt).replace(tzinfo=timezone.utc).timestamp())
        except ValueError:
            pass
    try:
        d = datetime.fromisoformat(v.replace("Z", "+00:00"))
    except ValueError:
        return None
    if d.tzinfo is None:
        d = d.replace(tzinfo=timezone.utc)
    return int(d.timestamp())


YAML_NULL = {"", "~", "null", "Null", "NULL"}
UNSUPPORTED = object()
UNSUPPORTED_KEYS = "\0unsupported"


def yaml_scalar(raw):
    """One frontmatter value -> str (spec 2 章 0). fail-closed: only a plain scalar, a '...' or "..." string is read;
    YAML null forms and comment-only values are blank; any other YAML syntax (block scalar, flow collection,
    anchor/alias/tag, unterminated quote) is UNSUPPORTED, never taken as a non-empty value."""
    v = raw.strip()
    if v.startswith('"'):
        try:
            end = json.JSONDecoder().raw_decode(v)
        except ValueError:
            return UNSUPPORTED
        rest = v[end[1]:].strip()
        if not isinstance(end[0], str) or (rest and not rest.startswith("#")):
            return UNSUPPORTED
        return end[0].strip()
    if v.startswith("'"):
        m = re.fullmatch(r"'((?:[^']|'')*)'\s*(#.*)?", v)
        return m.group(1).replace("''", "'").strip() if m else UNSUPPORTED
    if v.startswith("#"):
        return ""
    v = re.split(r"\s#", v, maxsplit=1)[0].strip()
    if v in YAML_NULL:
        return ""
    if v[0] in "|>[]{}&*!%@`" or v.startswith(("- ", "? ")):
        return UNSUPPORTED
    return v


def read_frontmatter(path):
    try:
        with open(path, "rb") as fh:
            text = fh.read(64 * 1024).decode("utf-8", "replace")
    except OSError:
        return None
    lines = text.lstrip("\ufeff").split("\n")
    if lines[0].strip() != "---":
        # 開始区切りが無い（空ファイル・破損）: legacy と見なすと黙って集計外になるため、読めない記録として扱う
        return NO_FRONTMATTER
    out = {}
    for line in lines[1:]:
        if line.strip() == "---":
            break
        if line[:1] in (" ", "\t", "-") or ":" not in line:
            continue
        k, v = line.split(":", 1)
        v = yaml_scalar(v)
        if v is UNSUPPORTED:
            out.setdefault(UNSUPPORTED_KEYS, set()).add(k.strip())
            v = ""
        out[k.strip()] = v
    else:
        # 閉じの --- が先頭 64KiB に無い: 途中で切れた可能性があり、正しく読めたとは言えない
        return UNTERMINATED
    return out


UNTERMINATED = object()
NO_FRONTMATTER = object()


def classify_incident(iid, f):
    """One record -> dict (spec 2 章 1-6). Problems are a set of enum names."""
    g = lambda k: (f.get(k) or "").strip()
    r = {"id": iid, "service": SAFE_LABEL.sub("_", g("service"))[:60], "problems": set(), "times": {},
         "synthetic": iid.startswith("SYN-") or g("synthetic").lower() == "true",
         "cause": g("cause") or "unknown", "recovery": g("recovery") or "unknown",
         "key": g("dedupe_key") or g("service"), "app": SAFE_LABEL.sub("_", g("cause_app"))[:60]}
    # 列挙外の値はラベルに出さない（legacy でも。引用符などでスクレイプ全体が壊れるため）
    bad_enum = [k for k, allowed in INCIDENT_ENUMS.items() if g(k) not in allowed]
    for k in bad_enum:
        r[k] = "unknown"
    if g("schema") != "incident/v1":
        r.update(state="legacy", recovery_state="legacy", cause_state="legacy")
        return r
    for field, point in INCIDENT_TIME_FIELDS:
        if g(field):
            t = parse_incident_time(g(field))
            if t is None:
                r["problems"].add("bad_time")
            else:
                r["times"][point] = t
    if bad_enum or f.get(UNSUPPORTED_KEYS):
        r["problems"].add("bad_value")
    t = r["times"]
    # 4: recovered only with a confirmed time AND evidence; an alert resolved / recovery action is not the end
    if "impact_resolved" in t and g("impact_resolved_evidence"):
        rs = "recovered"
        if any(p in t and t["impact_resolved"] < t[p] for p in ("started", "cause_deployed")):
            r["problems"].add("time_order")
    elif "impact_resolved" in t:
        rs = "unconfirmed"
        r["problems"].add("resolved_without_evidence")
    else:
        rs = "unrecovered"
    # 5
    if r["cause"] == "deployment":
        if r["app"] and "cause_deployed" in t and g("cause_evidence"):
            cs = "deployment"
        else:
            cs = "deployment_unconfirmed"
            r["problems"].add("cause_incomplete")
    elif r["cause"] == "non_deployment":
        cs = "non_deployment"
    else:
        cs = "unknown"
    r.update(recovery_state=rs, cause_state=cs, duplicate_of=g("duplicate_of"))
    # BOXP-785 (spec 8.2): where the record is waiting after filing. Unreadable follow-up fields make the record
    # invalid (shown as a problem) instead of guessing a stage.
    ft = {}
    for field in FOLLOWUP_TIME_FIELDS:
        if g(field):
            v = parse_incident_time(g(field))
            if v is None:
                r["problems"].add("bad_time")
            else:
                ft[field] = v
    pending = 0
    for field in ("actions_open", "actions_unverified"):
        if g(field):
            if re.fullmatch(r"\d{1,4}", g(field)):
                pending += int(g(field))
            else:
                r["problems"].add("bad_value")
    due = None
    if g("actions_next_due"):
        try:
            d = datetime.strptime(g("actions_next_due"), "%Y-%m-%d").replace(tzinfo=timezone.utc)
            due = int(d.timestamp()) + 86400  # 期限の日の終わり（UTC）
        except ValueError:
            r["problems"].add("bad_time")
    if "closed" in ft:
        stage, since = "closed", ft["closed"]
    elif rs == "recovered":
        if not g("postmortem"):
            stage, since = "needs_postmortem", t["impact_resolved"]
        else:
            stage = "actions_pending" if pending else "ready_to_close"
            since = ft.get("postmortem_at")
    elif "acknowledged" in ft:
        stage, since = "responding", ft["acknowledged"]
    else:
        stage, since = "needs_ack", t.get("detected")
    # The due date is exported at every stage but closed: actions can be added before the postmortem.
    r.update(stage=stage, stage_since=since, action_due=due if stage != "closed" else None)
    r["state"] = "invalid" if r["problems"] & {"bad_time", "bad_value", "time_order"} else "counted"
    return r


def watch_metrics(now):
    """Runner-side watcher state file -> lolice_incident_watch_* (numbers only; the error text is not exported)."""
    lines = []
    def metric(name, help_text, value):
        lines.append(f"# HELP {name} {help_text}")
        lines.append(f"# TYPE {name} gauge")
        if value is not None:
            lines.append(f"{name} {value}")
    if INCIDENT_WATCH_STATUS_FILE:
        try:
            with open(INCIDENT_WATCH_STATUS_FILE, "rb") as fh:
                st = json.loads(fh.read(64 * 1024).decode("utf-8", "replace"))
            if not isinstance(st, dict):
                st = None
        except (OSError, ValueError):
            st = None
        flag = lambda v: None if not isinstance(v, bool) else int(v)
        ts = lambda v: parse_incident_time(v) if isinstance(v, str) else None
        st_ = st or {}
        cons = st_.get("consecutive")
        metric("lolice_incident_watch_status_present", "1 when the runner-side incident watcher state file could be read.",
               int(st is not None))
        metric("lolice_incident_watch_heartbeat_timestamp_seconds", "Last measurement by the runner-side incident watcher.",
               ts(st_.get("heartbeat")))
        metric("lolice_incident_watch_consecutive_low", "Consecutive measurements below the new-work guard.",
               cons if isinstance(cons, int) and not isinstance(cons, bool) and 0 <= cons < 10**9 else None)
        metric("lolice_incident_watch_blocked", "1 while the new-work guard condition has held long enough to file.",
               flag(st_.get("blocked")))
        metric("lolice_incident_watch_measurement_ok", "1 when the last check could decide blocked or not (both values measured, or one below its guard).", flag(st_.get("measurement_ok")))
        metric("lolice_incident_watch_start_guard_ok", "1 when the runner's start guard state was fresh and decided at the last check.",
               flag(st_.get("start_guard_ok")))
        metric("lolice_incident_watch_last_file_ok", "1 when the last automatic filing succeeded, 0 when it failed.",
               flag(st_.get("last_file_ok")))
        metric("lolice_incident_watch_last_file_timestamp_seconds", "Last automatic filing attempt.", ts(st_.get("last_file_at")))
        metric("lolice_incident_watch_last_unfiled_timestamp_seconds",
               "Last time the new-work guard condition ended while the automatic filing had not succeeded.",
               ts(st_.get("last_unfiled_at")))
    if START_GUARD_FILE:
        try:
            with open(START_GUARD_FILE, "rb") as fh:
                sg = json.loads(fh.read(256 * 1024).decode("utf-8", "replace"))
        except (OSError, ValueError):
            sg = None
        sg = sg if isinstance(sg, dict) else {}
        # An undecided or unreadable state is unknown: no count rather than zero.
        waiting = sg.get("waiting") if sg.get("decided") is True and isinstance(sg.get("waiting"), list) else None
        episode = sg.get("episode") if waiting and isinstance(sg.get("episode"), dict) else {}
        prunes = episode.get("prunes")
        metric("codex_task_board_start_guard_heartbeat_timestamp_seconds", "Last start decision written by the runner.",
               ts(sg.get("heartbeat")))
        metric("codex_task_board_start_guard_waiting", "Tickets the runner did not start because of free space or inodes.",
               len(waiting) if waiting is not None else None)
        metric("codex_task_board_start_guard_since_timestamp_seconds", "Start of the current stop (absent when nothing waits).",
               ts(episode.get("started_at")))
        metric("codex_task_board_start_guard_prunes", "Early prunes started during the current stop.",
               prunes if isinstance(prunes, int) and not isinstance(prunes, bool) and 0 <= prunes < 10**6 else None)
    if INCIDENT_HANDOFF_STATUS_FILE:
        # BOXP-800（spec 11.4）: 引継ぎの巡回の状態。数だけを出し、記録・票の ID や失敗の本文は出さない。
        try:
            with open(INCIDENT_HANDOFF_STATUS_FILE, "rb") as fh:
                hs = json.loads(fh.read(256 * 1024).decode("utf-8", "replace"))
            if not isinstance(hs, dict):
                hs = None
        except (OSError, ValueError):
            hs = None
        hs_ = hs or {}
        ok = hs_.get("ok")
        hb = hs_.get("heartbeat")
        hb_ts = parse_incident_time(hb) if isinstance(hb, str) else None
        # 必須項目（heartbeat と ok）が読めない JSON は「読めていない」。present が 1 のまま他の系列が消えると警告が出ない。
        metric("lolice_incident_handoff_status_present",
               "1 when the incident hand-off state file could be read and carries a heartbeat and a result.",
               int(hs is not None and hb_ts is not None and isinstance(ok, bool)))
        metric("lolice_incident_handoff_heartbeat_timestamp_seconds", "Last incident hand-off pass.", hb_ts)
        metric("lolice_incident_handoff_ok", "1 when the last hand-off pass handled every open record, 0 when one failed.",
               int(ok) if isinstance(ok, bool) else None)
        lines.append("# HELP lolice_incident_handoff_records Open incident records by who holds the response (stalled = ticket limit reached, needs a person).")
        lines.append("# TYPE lolice_incident_handoff_records gauge")
        for state in INCIDENT_HANDOFF_STATES:
            n = hs_.get("errors" if state == "error" else state)
            if isinstance(n, int) and not isinstance(n, bool) and 0 <= n < 10**6:
                lines.append('lolice_incident_handoff_records{state="%s"} %d' % (state, n))
    if ALERT_REVIEW_STATUS_FILE:
        # BOXP-1161（spec 12.5）: 日次のアラート確認の状態。通知する項目は確認の時刻から 23 時間だけ出す
        # （Alertmanager の専用 route が 1 日 1 通にまとめる。翌日の確認と重ならない）。
        try:
            with open(ALERT_REVIEW_STATUS_FILE, "rb") as fh:
                rs = json.loads(fh.read(1024 * 1024).decode("utf-8", "replace"))
            if not isinstance(rs, dict):
                rs = None
        except (OSError, ValueError):
            rs = None
        rs_ = rs or {}
        rts = lambda v: parse_incident_time(v) if isinstance(v, str) else None
        next_run, last_run, rok = rts(rs_.get("next_run_at")), rts(rs_.get("run_at")), rs_.get("ok")
        # 予定（next_run_at）が読めない状態は「読めていない」。present が 1 のまま予定が消えると欠測の警告が出ない。
        metric("lolice_alert_review_status_present",
               "1 when the daily alert review state file could be read and carries the next scheduled run.",
               int(rs is not None and next_run is not None))
        metric("lolice_alert_review_next_run_timestamp_seconds", "Next scheduled daily alert review (or retry).", next_run)
        metric("lolice_alert_review_last_run_timestamp_seconds", "Last successful daily alert review.", last_run)
        metric("lolice_alert_review_ok", "1 when the last daily alert review attempt succeeded, 0 when it failed.",
               int(rok) if isinstance(rok, bool) else None)
        lines.append("# HELP lolice_alert_review_items Items found by the last successful daily alert review, by kind.")
        lines.append("# TYPE lolice_alert_review_items gauge")
        lines.append("# HELP lolice_alert_review_attention_info New or worsened items of the last successful daily alert review (exported for 23h).")
        lines.append("# TYPE lolice_alert_review_attention_info gauge")
        if last_run is not None:
            items = rs_.get("items")
            items = [i for i in items if isinstance(i, dict)] if isinstance(items, list) else []
            for kind in ALERT_REVIEW_KINDS:
                lines.append('lolice_alert_review_items{kind="%s"} %d' % (kind, sum(1 for i in items if i.get("kind") == kind)))
            attention = rs_.get("attention")
            if isinstance(attention, list) and 0 <= now - last_run < ALERT_REVIEW_ATTENTION_SECONDS:
                safe = lambda v: v if isinstance(v, str) and ALERT_REVIEW_LABEL.fullmatch(v) else "?"
                seen = set()
                for a in attention:
                    if not isinstance(a, dict) or a.get("kind") not in ALERT_REVIEW_KINDS:
                        continue
                    inc = a.get("incident")
                    labels = (a["kind"], safe(a.get("subject")), safe(a.get("namespace")),
                              a.get("severity") if a.get("severity") in ("warning", "critical") else "warning",
                              inc if isinstance(inc, str) and ALERT_REVIEW_INCIDENT.fullmatch(inc) else "")
                    if labels in seen or len(seen) >= ALERT_REVIEW_ATTENTION_LIMIT:
                        continue
                    seen.add(labels)
                    lines.append('lolice_alert_review_attention_info{kind="%s",subject="%s",subject_namespace="%s",'
                                 'subject_severity="%s",incident="%s"} 1' % labels)
    if INCIDENT_DRILL_FILE:
        # 訓練（spec 10 章）: Owner 側の人・票が置くファイルで、期限つき（最長 2 時間）。読めない・期限切れは 0。
        active = 0
        try:
            with open(INCIDENT_DRILL_FILE, "rb") as fh:
                until = parse_incident_time(str(json.loads(fh.read(4096).decode("utf-8", "replace")).get("until", "")))
            if until is not None and 0 < until - now <= INCIDENT_DRILL_MAX_SECONDS:
                active = 1
        except (OSError, ValueError, AttributeError):
            pass
        metric("lolice_incident_drill_active", "1 while a synthetic incident drill is requested (never a real outage).", active)
    return ("\n".join(lines) + "\n").encode() if lines else b""


def incident_metrics(root, now=None):
    now = int(time.time() if now is None else now)
    recs = []
    present = 0
    # 母集団ごとの収集成否（仕様 4 章）: 置き場が読めて、正しく数えられない記録が 1 件もないときだけ 1
    dir_ok = {"false": 0, "true": 0}
    unreadable = {"false": 0, "true": 0}
    # fail-closed（仕様 4 章）: 記録を正しく数えられたと言えない理由はすべてここに数え、本番に 1 件でもあれば収集失敗
    incomplete = {(reason, s): 0 for reason in INCOMPLETE_REASONS for s in ("false", "true")}
    for sub in ("Tickets", "Synthetic"):
        d = os.path.join(root, sub)
        try:
            names = sorted(e.name for e in os.scandir(d))
            # 本番の Tickets が読めたときだけ収集成功（Synthetic だけでは障害ゼロと誤表示する）
            if sub == "Tickets":
                present = 1
        except OSError:
            continue
        syn = sub == "Synthetic"
        skey = "true" if syn else "false"
        dir_ok[skey] = 1
        for name in names:
            iid = name[:-3] if name.endswith(".md") else ""
            if not INCIDENT_FILE.fullmatch(iid):
                if name.endswith(".md") and name.startswith(("INC-", "SYN-")):
                    incomplete[("bad_name", skey)] += 1  # 記録らしいのに ID の形でない: 黙って捨てない
                continue
            f = read_frontmatter(os.path.join(d, name))
            if f is None or f is UNTERMINATED or f is NO_FRONTMATTER:
                # 読めない・途中で切れた・区切りの無い記録は黙って除外しない: 問題として出し、本番なら収集失敗（件数を「不明」にする）
                reason = "unreadable" if f is None else "unterminated" if f is UNTERMINATED else "no_frontmatter"
                incomplete[(reason, skey)] += 1
                if f is None:
                    unreadable[skey] += 1
                recs.append({"id": iid, "service": "", "problems": {reason}, "times": {}, "synthetic": syn,
                             "cause": "unknown", "recovery": "unknown", "key": "", "app": "", "state": "invalid",
                             "recovery_state": "unknown", "cause_state": "unknown", "duplicate_of": "",
                             "stage": None, "stage_since": None, "action_due": None})
                continue
            recs.append(classify_incident(iid, f))
    # 上限は記録ごとの系列の数だけに効かせる。集計は全件から数え、上限超えは収集失敗として出す
    if len(recs) > INCIDENT_LIMIT:
        incomplete[("over_limit", "false")] = 1
    if any(v for (_, s), v in incomplete.items() if s == "false"):
        present = 0
    collection_ok = {k: int(dir_ok[k] and not any(v for (_, s), v in incomplete.items() if s == k)) for k in dir_ok}
    by_id = {r["id"]: r for r in recs}
    # 3: duplicates. 集計から外すのは除外の根拠が確かなときだけ（fail-closed）: 重複先が存在し、自分ではなく、
    # それ自体が重複を指していない（1 段だけ）。そうでなければ数えたまま問題を付ける（循環で両方消えない）
    # 外してよいのは次を全部満たすときだけ（許可リスト）: 重複先が自分でなく、同じ母集団（本番↔本番・合成↔合成）、
    # それ自体が数える対象（counted、legacy/invalid でない）、かつそれ自体が重複を指していない
    countable = {r["id"] for r in recs if r["state"] == "counted"}
    for r in recs:
        dup = r.get("duplicate_of")
        if r["state"] != "counted" or not dup:
            continue
        target = by_id.get(dup)
        if target is None:
            r["problems"].add("duplicate_target_missing")
        elif (dup != r["id"] and dup in countable and target["synthetic"] == r["synthetic"]
              and not target.get("duplicate_of")):
            r["state"] = "duplicate"
        else:
            r["problems"].add("duplicate_target_invalid")
    # 7: overlapping open intervals with the same dedupe_key -> possible_duplicate on the later one
    counted = [r for r in recs if r["state"] == "counted"]
    def span(r):
        t = r["times"]
        s = t.get("started", t.get("detected"))
        e = t["impact_resolved"] if r["recovery_state"] == "recovered" else now
        return s, e
    for r in counted:
        s, e = span(r)
        if s is None or not r["key"]:
            continue
        for o in counted:
            if o is r or o["key"] != r["key"]:
                continue
            os_, oe = span(o)
            if os_ is None:
                continue
            if (os_, o["id"]) < (s, r["id"]) and os_ <= e and s <= oe:
                r["problems"].add("possible_duplicate")
    lines = []
    def metric(name, help_text, samples):
        lines.append(f"# HELP {name} {help_text}")
        lines.append(f"# TYPE {name} gauge")
        for lbl, v in samples:
            lines.append(f"{name}{{{lbl}}} {v}" if lbl else f"{name} {v}")
    syn = lambda r: "true" if r["synthetic"] else "false"
    def redeploy(r):
        return "true" if r["recovery"] in REDEPLOY else "false" if r["recovery"] in NO_REDEPLOY else "unknown"
    # 記録ごとの系列だけ上限で切る（超えたら over_limit で収集失敗になり、パネルは「不明」）
    shown = recs[:INCIDENT_LIMIT]
    metric("lolice_incident_info", "Incident record (state: counted, legacy, duplicate, invalid).",
           [(labels(incident=r["id"], service=r["service"], state=r["state"], recovery_state=r["recovery_state"],
                    cause_state=r["cause_state"], recovery=r["recovery"], redeploy=redeploy(r), synthetic=syn(r)), 1)
            for r in shown])
    live = [r for r in shown if r["state"] in ("counted", "duplicate", "invalid")]
    metric("lolice_incident_timestamp_seconds", "Recorded incident time points (UTC epoch).",
           [(labels(incident=r["id"], point=p, synthetic=syn(r)), t) for r in live for p, t in sorted(r["times"].items())])
    ok = [r for r in shown if r["state"] == "counted" and r["recovery_state"] == "recovered"]
    metric("lolice_incident_restore_seconds", "Impact start to confirmed impact resolution (all causes).",
           [(labels(incident=r["id"], service=r["service"], synthetic=syn(r)), r["times"]["impact_resolved"] - r["times"]["started"])
            for r in ok if "started" in r["times"]])
    metric("lolice_incident_failed_deployment_recovery_seconds",
           "DORA failed deployment recovery time: causing deployment deployedAt to confirmed impact resolution.",
           [(labels(incident=r["id"], app=r["app"], synthetic=syn(r)), r["times"]["impact_resolved"] - r["times"]["cause_deployed"])
            for r in ok if r["cause_state"] == "deployment"])
    metric("lolice_incident_record_problem", "Problems found in an incident record.",
           [(labels(incident=r["id"], problem=p, synthetic=syn(r)), 1) for r in shown for p in sorted(r["problems"])])
    # BOXP-785 (spec 8.2): follow-up stage of every counted record, and the dedupe keys that have an open record
    tracked = [r for r in shown if r["state"] == "counted"]
    metric("lolice_incident_followup_info",
           "Where a counted incident record is waiting (needs_ack, responding, needs_postmortem, actions_pending, ready_to_close, closed).",
           [(labels(incident=r["id"], stage=r["stage"], synthetic=syn(r)), 1) for r in tracked])
    metric("lolice_incident_followup_since_seconds", "When the record entered its current follow-up stage (UTC epoch).",
           [(labels(incident=r["id"], synthetic=syn(r)), r["stage_since"]) for r in tracked if r["stage_since"] is not None])
    metric("lolice_incident_action_next_due_timestamp_seconds",
           "End of the earliest due date among preventive actions not yet verified or dropped (UTC epoch).",
           [(labels(incident=r["id"], synthetic=syn(r)), r["action_due"]) for r in tracked if r["action_due"] is not None])
    open_keys = sorted({(r["key"] if INCIDENT_KEY.fullmatch(r["key"]) else "invalid", syn(r))
                        for r in recs if r["state"] == "counted" and r["recovery_state"] != "recovered"})
    metric("lolice_incident_open_key_info", "Dedupe keys that have a counted record without confirmed impact resolution.",
           [(labels(key=k, synthetic=s), 1) for k, s in open_keys])
    states = ("counted", "legacy", "duplicate", "invalid")
    metric("lolice_incident_records", "Incident records by state (all records, not capped).",
           [(labels(state=s), sum(1 for r in recs if r["state"] == s)) for s in states])
    metric("lolice_incident_unreadable_records", "Incident record files that could not be read.",
           [(labels(synthetic=k), v) for k, v in sorted(unreadable.items())])
    metric("lolice_incident_incomplete", "Reasons the records could not all be counted correctly (fail-closed).",
           [(labels(reason=k, synthetic=s), v) for (k, s), v in sorted(incomplete.items())])
    metric("lolice_incident_collection_ok",
           "1 when the population's directory and every record in it could be read and counted (per synthetic).",
           [(labels(synthetic=k), v) for k, v in sorted(collection_ok.items())])
    metric("lolice_incident_dir_present",
           "1 when the production incident directory and every record in it could be read and counted.",
           [("", present)])
    metric("lolice_incident_metrics_generated_timestamp_seconds", "When the incident metrics were generated.", [("", now)])
    return ("\n".join(lines) + "\n").encode()


def cached_incidents():
    now = time.time()
    if now - _incident_cache["at"] > INCIDENT_TTL:
        _incident_cache["body"] = incident_metrics(INCIDENTS_DIR, now)
        _incident_cache["at"] = now
    return _incident_cache["body"]


# ---- BOXP-1156: review usage records -> codex_review_* (spec: Obsidian Projects/codex-review-refusal-monitoring/spec.md) ----
REVIEW_TTL = 60
REVIEW_WINDOWS = (("24h", 86400), ("7d", 7 * 86400))
REVIEW_SCAN_SECONDS = 8 * 86400
REVIEW_FUTURE_SKEW = 300
REVIEW_MODEL_LIMIT = 20
REVIEW_RESULTS = ("ok", "provider_refusal", "other_failure")
# Same values as the provider-refusal row of Projects/task-board-review-command-failure/spec.md rule 3.
REVIEW_REFUSAL_CODES = {"cyber_policy", "bio_policy", "misalignment_policy_violation"}
REVIEW_MODEL = re.compile(r"[A-Za-z0-9._:-]{1,64}")
REVIEW_USAGE_FILE = re.compile(r"codex-review-.*-usage\.jsonl")
_review_cache = {"at": 0.0, "body": b""}


def review_time(value):
    if not isinstance(value, str):
        return None
    m = re.fullmatch(r"(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(\.\d+)?Z", value)
    if not m:
        return None
    try:
        return datetime.strptime(m.group(1), "%Y-%m-%dT%H:%M:%S").replace(tzinfo=timezone.utc).timestamp()
    except ValueError:
        return None


def review_model(value):
    if value is None or value == "":
        return "unknown"
    # "other" is reserved for the over-limit aggregate, so a model really named that cannot mix into it.
    return value if isinstance(value, str) and value != "other" and REVIEW_MODEL.fullmatch(value) else "invalid"


def review_run_recent(entry, horizon):
    """Run directories are named <UTC start>Z-<id>; without that name the directory mtime decides."""
    m = re.match(r"(\d{8}T\d{6})Z", entry.name)
    if m:
        try:
            # A run lasts far less than a day, so a start a day before the horizon cannot write inside it.
            return datetime.strptime(m.group(1), "%Y%m%dT%H%M%S").replace(tzinfo=timezone.utc).timestamp() >= horizon - 86400
        except ValueError:
            pass
    return entry.stat(follow_symlinks=False).st_mtime >= horizon


def review_unreadable(errors, exc):
    """An entry that vanished during the scan holds nothing to count; any other read error leaves the counts unknown."""
    if not isinstance(exc, FileNotFoundError):
        errors.append(type(exc).__name__)


def review_usage_files(runs_dir, now, errors):
    """Usage files of ticket runs touched within the scan horizon. Raises OSError if runs_dir is unreadable;
    read errors below it are appended to errors."""
    horizon = now - REVIEW_SCAN_SECONDS
    for ticket in os.scandir(runs_dir):
        try:
            # A new run directory updates the ticket directory's mtime, so an older one holds no recent run.
            if not (TICKET_ID.fullmatch(ticket.name) and ticket.is_dir(follow_symlinks=False)
                    and ticket.stat(follow_symlinks=False).st_mtime >= horizon):
                continue
            runs = list(os.scandir(ticket.path))
        except OSError as exc:
            review_unreadable(errors, exc)
            continue
        for run in runs:
            try:
                # Checked per run, so one run vanishing or unreadable does not drop the ticket's other runs.
                if not (run.is_dir(follow_symlinks=False) and review_run_recent(run, horizon)):
                    continue
                entries = list(os.scandir(run.path))
            except OSError as exc:
                review_unreadable(errors, exc)
                continue
            for e in entries:
                try:
                    if (REVIEW_USAGE_FILE.fullmatch(e.name) and e.is_file(follow_symlinks=False)
                            and e.stat(follow_symlinks=False).st_mtime >= horizon):
                        yield e.path
                except OSError as exc:
                    review_unreadable(errors, exc)
                    continue


def review_refusal_metrics(runs_dir, now=None):
    now = time.time() if now is None else now
    rows, invalid, ok, errors = [], 0, 1, []
    try:
        files = list(review_usage_files(runs_dir, now, errors)) if runs_dir else []
        if not runs_dir:
            ok = 0
    except OSError:
        files, ok = [], 0
    for path in files:
        try:
            with open(path, "rb") as fh:
                data = fh.read(MAX_BYTES)
        except OSError as exc:
            review_unreadable(errors, exc)
            continue
        for raw in data.decode("utf-8", "replace").splitlines():
            if not raw.strip():
                continue
            try:
                row = json.loads(raw)
            except ValueError:
                invalid += 1
                continue
            t = review_time(row.get("recorded_at")) if isinstance(row, dict) else None
            if t is None or t > now + REVIEW_FUTURE_SKEW:
                invalid += 1
                continue
            if row.get("exit_code") == 0:
                result = "ok"
            elif row.get("review_failure_code") in REVIEW_REFUSAL_CODES:
                result = "provider_refusal"
            else:
                result = "other_failure"
            rows.append((t, review_model(row.get("model")), result, str(row.get("pr_url"))))
    if errors:
        ok = 0
    counts = {}
    for _, model, _, _ in rows:
        counts[model] = counts.get(model, 0) + 1
    ranked = sorted(counts, key=lambda m: (-counts[m], m))
    kept = set(ranked[:REVIEW_MODEL_LIMIT])
    truncated = len(ranked) > REVIEW_MODEL_LIMIT
    models = sorted(kept | ({"other"} if truncated else set()))
    attempts, prs = {}, {}
    for t, model, result, pr in rows:
        model = model if model in kept else "other"
        for window, seconds in REVIEW_WINDOWS:
            if t > now - seconds:
                attempts[(model, result, window)] = attempts.get((model, result, window), 0) + 1
                if result == "provider_refusal":
                    prs.setdefault((model, window), set()).add(pr)
    lines = []

    def metric(name, help_text, samples):
        lines.extend([f"# HELP {name} {help_text}", f"# TYPE {name} gauge"])
        lines.extend(f"{name}{{{lbl}}} {v}" if lbl else f"{name} {v}" for lbl, v in samples)

    metric("codex_review_attempts", "Review runs in the window by model and result (ok, provider_refusal, other_failure).",
           [(labels(model=m, result=r, window=w), attempts.get((m, r, w), 0))
            for m in models for w, _ in REVIEW_WINDOWS for r in REVIEW_RESULTS])
    metric("codex_review_provider_refusal_prs", "Distinct PRs with a provider safety refusal in the window by model.",
           [(labels(model=m, window=w), len(prs.get((m, w), ()))) for m in models for w, _ in REVIEW_WINDOWS])
    metric("codex_review_usage_scan_ok", "Whether every review usage record in scope could be read (0 = counts are unknown).", [("", ok)])
    metric("codex_review_usage_invalid_lines", "Unreadable review usage lines in the scanned files.", [("", invalid)])
    metric("codex_review_usage_models_truncated", "Whether models beyond the limit were merged into model=\"other\".",
           [("", int(truncated))])
    metric("codex_review_usage_generated_timestamp_seconds", "When the review usage records were scanned.", [("", int(now))])
    return ("\n".join(lines) + "\n").encode()


def cached_review_refusal():
    now = time.time()
    if now - _review_cache["at"] > REVIEW_TTL:
        _review_cache["body"] = review_refusal_metrics(TICKET_RUNS_DIR, now)
        _review_cache["at"] = now
    return _review_cache["body"]


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == "/healthz":
            return self._send(200, b"ok\n")
        if self.path != "/metrics":
            return self._send(404, b"not found\n")
        body, present, age = read_exposition(PATH)
        out = body + file_metrics("ai_ops_metrics", "ledger", present, age)
        if SUBSCRIPTION_PATH:
            sub_body, sub_present, sub_age = read_exposition(SUBSCRIPTION_PATH)
            out += sub_body + file_metrics("ai_subscription_metrics", "subscription usage", sub_present, sub_age)
        if AGENT_AUTH_PATH:
            auth_body, auth_present, auth_age = read_exposition(AGENT_AUTH_PATH)
            out += auth_body + file_metrics("ai_agent_auth_metrics", "agent auth expiry", auth_present, auth_age)
        if WAIT_PATH:
            wait_body, wait_present, wait_age = read_exposition(WAIT_PATH)
            out += wait_body + file_metrics("codex_task_board_wait_metrics", "task board wait", wait_present, wait_age)
        if OBSIDIAN_GIT_MIRROR_PATH:
            mirror_body, mirror_present, mirror_age = read_exposition(OBSIDIAN_GIT_MIRROR_PATH)
            out += mirror_body + file_metrics("obsidian_git_mirror_metrics", "obsidian git mirror", mirror_present, mirror_age)
        if DELIVERY_PATH:
            delivery_body, delivery_present, delivery_age = read_exposition(DELIVERY_PATH)
            out += delivery_body + file_metrics("delivery_metrics", "delivery", delivery_present, delivery_age)
        if QUOTA_ESTIMATE_PATH:
            quota_body, quota_present, quota_age = read_exposition(QUOTA_ESTIMATE_PATH)
            out += quota_body + file_metrics("ai_quota_estimate_metrics", "quota estimate", quota_present, quota_age)
        if PREPAID_DIR:
            out += prepaid_metrics(PREPAID_DIR)
        if TICKETS_DIR:
            out += cached_ticket_titles()
        if INCIDENTS_DIR:
            out += cached_incidents()
        if TICKET_RUNS_DIR:
            out += cached_review_refusal()
        out += aux_metrics.cached(AUX_LEDGER_DIR)
        out += watch_metrics(int(time.time()))
        self._send(200, out, "text/plain; version=0.0.4")

    def _send(self, code, body, ctype="text/plain"):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    # BOXP-1030: PID 1 ignores SIGTERM unless a handler is set, which held Pod shutdown
    # until the 60s grace period ended in SIGKILL.
    import signal
    import sys
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
