"""AI ops observer (BOXP-360 Plan A stage 1).

Metadata-only ledger of Hermes turns and approvals in the shared ai-ops-event/v0 schema
(see boxp/arch docs/project_docs/BOXP-360/tools/ai_ops_sli.bb):

- pre_llm_call -> run.started (once per session turn)
- on_session_end -> run.finished (succeeded / failed / interrupted)
- pre_approval_request -> approval.requested, post_approval_response -> approval.resolved
  (approval_key is a salted hash of the pattern key, so repeated requests of the same approval
  in one session can be counted without storing the command)
- api_request_error -> counter only
- post_auxiliary_call -> aux-ledger call record; smart approval hooks -> aux-ledger verdict record
  (BOXP-1459, vault Projects/hermes-aux-model-metrics/spec.md). These carry the task, provider and
  model name, outcome, latency and token counts, and no session, request or pattern identifier.

Privacy: every callback declares only the identifier / status arguments it needs, so the hook
dispatcher never passes message bodies, history, tool args or commands to this module. Session,
turn and pattern identifiers are reduced to salted SHA-256 hashes (local random salt under the
ledger dir, never exported); platform user IDs and text are not recorded, and model names only in the
aux-ledger, which has no identifiers.

Observation must never slow or stop the agent: callbacks only enqueue a small dict
(put_nowait on a bounded queue) and a daemon worker writes the JSONL ledger. Queue overflow,
day-file cap and write errors are counted and exported in metrics.prom. Ledger counts and
per-process loss statistics are aggregated across processes without exporting identifiers.
"""
import atexit
import fcntl
import hashlib
import json
import logging
import os
import queue
import re
import signal
import sqlite3
import threading
import time
from collections import OrderedDict
from datetime import datetime, timezone, timedelta
from urllib.parse import quote

_log = logging.getLogger(__name__)

SCHEMA = "ai-ops-event/v0"
DEFINITION = "hermes-observer/v1"
_DIR = os.environ.get("BOXP_AI_OPS_DIR", "/opt/data/ai-ops")
_MAX_BYTES = int(os.environ.get("BOXP_AI_OPS_LEDGER_MAX_BYTES", str(8 * 1024 * 1024)))
_RETENTION_DAYS = int(os.environ.get("BOXP_AI_OPS_LEDGER_RETENTION_DAYS", "90"))
_QUEUE_MAX = 1000
_TURNS_MAX = 512

_lock = threading.Lock()
_write_lock = threading.Lock()  # worker and exit flush both append
_save_lock = threading.Lock()  # serializes proc-stats saves (worker vs exit flush)
_exiting = False  # set by the exit flush: later worker saves must not replace its snapshot
_inflight = 0  # events taken from the queue by the worker and not yet written or counted
_abandoned = False  # the exit flush gave up on the worker and counted its in-flight events lost
_exit_once = threading.Lock()  # SIGTERM flusher and atexit both flush; only the first runs
_exit_done = threading.Event()  # set when that flush has finished
_term_requested = threading.Event()  # set by the SIGTERM handler to wake the flusher thread
_term_kill = False  # the flusher is done: the next SIGTERM terminates with the default action
_queue = queue.Queue(maxsize=_QUEUE_MAX)
_wake = threading.Event()  # set on enqueue; the worker waits on it instead of blocking in get()
_turns = OrderedDict()  # (session hash, turn hash) -> run_id
_stats = {"emitted": 0, "dropped_queue_full": 0, "dropped_file_full": 0, "write_errors": 0,
          "api_request_errors": 0, "by_type": {}, "run_finished": {}, "last_emit": None}
_worker = None
_salt = None
_metrics_lock = None  # open fd holding the metrics writer flock
_ledger_offsets = {}  # file name -> (inode, byte offset)
_ledger_counts = {"by_type": {}, "run_finished": {}, "malformed": 0, "last_emit": 0}
_ledger_state_loaded = False
_EVENT_TYPES = ("run.started", "run.finished", "approval.requested", "approval.resolved")
_STATUSES = ("succeeded", "failed", "interrupted", "unknown")
_LOSS_KEYS = ("dropped_queue_full", "dropped_file_full", "write_errors", "api_request_errors")


def register(ctx):
    ctx.register_hook("pre_llm_call", _turn_started)
    ctx.register_hook("on_session_end", _turn_finished)
    ctx.register_hook("pre_approval_request", _approval_requested)
    ctx.register_hook("post_approval_response", _approval_resolved)
    ctx.register_hook("api_request_error", _api_error)
    ctx.register_hook("post_auxiliary_call", _aux_called)
    _aux_mark_since()
    _start_worker()


# ---------------------------------------------------------------------------
# identifiers

def _get_salt():
    global _salt
    if _salt is None:
        path = os.path.join(_DIR, "salt")
        try:
            with open(path) as fh:
                _salt = fh.read().strip()
        except OSError:
            _salt = os.urandom(16).hex()
            try:
                os.makedirs(_DIR, exist_ok=True)
                fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                with os.fdopen(fd, "w") as fh:
                    fh.write(_salt)
            except FileExistsError:
                with open(path) as fh:
                    _salt = fh.read().strip()
            except OSError:
                pass  # in-memory salt: hashes stay opaque, only cross-restart joins are lost
    return _salt


def _hex(kind, value, n):
    return hashlib.sha256(f"{_get_salt()}:{kind}:{value}".encode()).hexdigest()[:n]


def _conv(kind, value):
    h = _hex(kind, value, 32)
    return f"conv-{h[:8]}-{h[8:12]}-{h[12:16]}-{h[16:20]}-{h[20:32]}"


def _now():
    return datetime.now(timezone.utc)


def _iso(dt):
    return dt.strftime("%Y-%m-%dT%H:%M:%S.%fZ")


def _base(task_id, event_type):
    now = _iso(_now())
    return {"schema_version": SCHEMA, "source": "hermes-observer", "runtime": "hermes",
            "task_id": task_id, "request_id": task_id, "event_type": event_type,
            "occurred_at": now, "observed_at": now, "occurred_precision": "ns",
            "cost_source": "unknown"}


# ---------------------------------------------------------------------------
# hooks. Each callback declares only metadata parameters and no **kwargs: the dispatcher
# passes just the declared names, so bodies / history / commands never reach this module.

def _turn_started(session_id=None, turn_id=None):
    try:
        if not session_id:
            return None
        task = _conv("session", session_id)
        key = (task, _hex("turn", turn_id, 16))
        with _lock:
            if key in _turns:
                return None
            run_id = _now().strftime("%Y%m%dT%H%M%SZ") + "-" + _hex("turn", turn_id, 8)
            _turns[key] = run_id
            while len(_turns) > _TURNS_MAX:
                _turns.popitem(last=False)
        e = _base(task, "run.started")
        e.update(run_id=run_id, event_id=f"{task}/{run_id}:started")
        _enqueue(e)
    except Exception:  # never affect the turn
        _count("write_errors")
    return None


def _turn_finished(session_id=None, turn_id=None, completed=None, failed=None, interrupted=None):
    try:
        if not session_id:
            return None
        task = _conv("session", session_id)
        with _lock:
            run_id = _turns.pop((task, _hex("turn", turn_id, 16)), None)
        status = "interrupted" if interrupted else "failed" if failed else "succeeded" if completed else None
        e = _base(task, "run.finished")
        if status:
            e["status"] = status
        if run_id:
            e.update(run_id=run_id, event_id=f"{task}/{run_id}:finished")
        else:
            # Start not seen (plugin restart / sampling): keep the fact without a run link.
            e["event_id"] = f"{task}/{_hex('fin', f'{turn_id}:{time.time_ns()}', 16)}:finished"
        _enqueue(e)
    except Exception:
        _count("write_errors")
    return None


def _approval_key(pattern_key, pattern_keys):
    keys = sorted(str(k) for k in (pattern_keys or []) if k) or ([str(pattern_key)] if pattern_key else [])
    return "approval:" + _hex("approval", "|".join(keys), 16) if keys else None


def _approval(event_type, word, session_key, pattern_key, pattern_keys):
    if not session_key:
        return
    task = _conv("session-key", session_key)
    e = _base(task, event_type)
    akey = _approval_key(pattern_key, pattern_keys)
    if akey:
        e["approval_key"] = akey
    e["event_id"] = f"{task}/{_hex('approval', f'{akey}:{time.time_ns()}', 16)}:approval:{word}"
    _enqueue(e)


def _approval_requested(session_key=None, pattern_key=None, pattern_keys=None, surface=None):
    try:
        _aux_requested(session_key, surface)
        _approval("approval.requested", "requested", session_key, pattern_key, pattern_keys)
    except Exception:
        _count("write_errors")
    return None


def _approval_resolved(session_key=None, pattern_key=None, pattern_keys=None, choice=None, decided_by=None):
    try:
        if decided_by == "aux_llm" and choice in ("smart_approve", "smart_deny"):
            _aux_decided(session_key, choice[len("smart_"):])
        _approval("approval.resolved", "resolved", session_key, pattern_key, pattern_keys)
    except Exception:
        _count("write_errors")
    return None


def _api_error(status_code=None):
    _count("api_request_errors")
    return None


# ---------------------------------------------------------------------------
# BOXP-1459: auxiliary model calls and smart approval verdicts

_AUX_SCHEMA = "ai-aux/v1"
_AUX_PENDING_SECONDS = 300
_AUX_LABEL = re.compile(r"[A-Za-z0-9_.:/@-]{1,64}")
_AUX_TOKENS = (("input_tokens", "prompt_tokens"), ("output_tokens", "output_tokens"),
               ("cache_read_tokens", "cache_read_tokens"), ("reasoning_tokens", "reasoning_tokens"))
_aux_first = OrderedDict()  # request hash -> (provider, model) of the first attempt
_aux_pending = OrderedDict()  # session hash -> smart approval request waiting for its verdict


def _aux_label(value):
    value = str(value or "unknown")
    return value if _AUX_LABEL.fullmatch(value) else "other"


def _aux_record(kind, provider, model, task="approval", **fields):
    _enqueue(dict({"schema": _AUX_SCHEMA, "type": kind, "at": _iso(_now()), "source": "production",
                   "task": task, "provider": provider, "model": model}, **fields))


def _aux_called(aux_task=None, provider=None, model=None, api_duration=None, outcome=None, error_class=None,
                usage=None, api_request_id=None):
    try:
        task, route = _aux_label(aux_task), (_aux_label(provider), _aux_label(model))
        result = {"success": "success", "cancelled": "cancelled"}.get(
            outcome, "timeout" if error_class == "timeout" else "error")
        fallback = False
        with _lock:
            if api_request_id:
                key = _hex("aux", api_request_id, 16)
                fallback = _aux_first.setdefault(key, route) != route
                while len(_aux_first) > _TURNS_MAX:
                    _aux_first.popitem(last=False)
            for pending in _aux_pending.values() if task == "approval" else ():
                if pending["shared"]:
                    pending["ok"] = pending["ok"] or result == "success"
                elif result == "success" or not pending["ok"]:  # the only request waiting: a later failure keeps the answer
                    pending.update(route=route, ok=result == "success")
        usage = usage if isinstance(usage, dict) else {}
        tokens = {name: usage.get(key) for name, key in _AUX_TOKENS}
        _aux_record("call", *route, task=task, outcome=result, fallback=fallback,
                    latency_ms=None if api_duration is None else int(round(api_duration * 1000)), **tokens)
    except Exception:
        _count("write_errors")
    return None


def _aux_finish(pending, verdict=None):
    """No approve/deny hook came: the guardian escalated, or its call failed (spec example 11)."""
    _aux_record("verdict", *pending["route"], verdict=verdict or ("escalate" if pending["ok"] else "failed"))


def _aux_requested(session_key, surface):
    if not session_key:
        return
    key = _hex("session-key", session_key, 16)
    with _lock:
        previous = _aux_pending.pop(key, None)
        if surface == "smart":
            # Two requests waiting at once: neither call can be told apart, so no model is named (example 12).
            for other in _aux_pending.values():
                other.update(shared=True, route=("unknown", "unknown"))
            _aux_pending[key] = {"at": time.monotonic(), "route": ("unknown", "unknown"), "ok": False,
                                 "shared": bool(_aux_pending)}
    if previous:
        _aux_finish(previous)


def _aux_decided(session_key, verdict):
    with _lock:
        pending = _aux_pending.pop(_hex("session-key", session_key, 16), None) if session_key else None
    _aux_finish(pending or {"route": ("unknown", "unknown"), "ok": True}, verdict)


def _aux_expire(now=None):
    now = time.monotonic() if now is None else now
    with _lock:
        old = [k for k, p in _aux_pending.items() if now - p["at"] >= _AUX_PENDING_SECONDS]
        expired = [_aux_pending.pop(k) for k in old]
    for pending in expired:
        _aux_finish(pending)


def _aux_mark_since():
    """Remember when recording started, so a window that began earlier is shown as partial."""
    path = os.path.join(_DIR, "aux-ledger", "recording-since")
    try:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "x") as fh:
            fh.write(_now().strftime("%Y-%m-%dT%H:%M:%SZ"))
    except FileExistsError:
        pass
    except OSError:
        _count("write_errors")


# ---------------------------------------------------------------------------
# bounded delivery

def _count(key, sub=None):
    with _lock:
        if sub is None:
            _stats[key] = _stats.get(key, 0) + 1
        else:
            _stats[key][sub] = _stats[key].get(sub, 0) + 1


def _enqueue(e):
    try:
        _queue.put_nowait(e)
    except queue.Full:
        _count("dropped_queue_full")
        return
    _wake.set()


def _day_file(now):
    return os.path.join(_DIR, "ledger", f"events-{now.strftime('%Y-%m-%d')}.jsonl")


def _write_unlocked(e):
    path = _day_file(_now())
    if e.get("schema") == _AUX_SCHEMA:
        path = os.path.join(_DIR, "aux-ledger", os.path.basename(path))
    os.makedirs(os.path.dirname(path), exist_ok=True)
    try:
        if os.path.getsize(path) >= _MAX_BYTES:
            _count("dropped_file_full")
            return
    except FileNotFoundError:
        pass
    with open(path, "a") as fh:
        fh.write(json.dumps(e, separators=(",", ":")) + "\n")


def _ledger_state_path():
    return os.path.join(_DIR, "ledger-state.json")


def _load_ledger_state():
    """Resume counts and offsets persisted by a previous metrics owner, so an owner change
    (process exit / pod restart) neither re-counts retained lines nor loses pruned counts."""
    global _ledger_state_loaded
    if _ledger_state_loaded:
        return
    try:
        with open(_ledger_state_path()) as fh:
            state = json.load(fh)
        offsets = {str(k): (int(v[0]), int(v[1])) for k, v in state["offsets"].items()}
        counts = state["counts"]
        loaded = {"by_type": {k: int(v) for k, v in counts["by_type"].items() if k in _EVENT_TYPES},
                  "run_finished": {k: int(v) for k, v in counts["run_finished"].items() if k in _STATUSES},
                  "malformed": int(counts["malformed"]), "last_emit": float(counts["last_emit"])}
    except FileNotFoundError:
        offsets, loaded = {}, None
    # Other errors propagate: exporting from zero would look like a counter reset and
    # re-count every retained line, so the owner keeps the previous metrics.prom instead.
    _ledger_offsets.clear()
    _ledger_offsets.update(offsets)
    if loaded:
        _ledger_counts.update(loaded)
    _ledger_state_loaded = True


def _save_ledger_state():
    _atomic_json(_ledger_state_path(), {
        "offsets": {k: list(v) for k, v in _ledger_offsets.items()},
        "counts": _ledger_counts})


def _read_ledger():
    """Count complete appended lines, retaining counts when old files are pruned.
    The state is persisted before metrics.prom is written, so exported counters never go
    backwards across owner changes."""
    _load_ledger_state()
    directory = os.path.join(_DIR, "ledger")
    names = sorted(os.listdir(directory) if os.path.isdir(directory) else [])
    for name in names:
        if not (name.startswith("events-") and name.endswith(".jsonl")
                and len(name) == len("events-YYYY-MM-DD.jsonl")):
            continue
        path = os.path.join(directory, name)
        try:
            with open(path, "rb") as fh:
                stat = os.fstat(fh.fileno())
                # inode only: the device number of the PVC can change between pods.
                previous = _ledger_offsets.get(name)
                offset = previous[1] if previous and previous[0] == stat.st_ino and stat.st_size >= previous[1] else 0
                fh.seek(offset)
                while True:
                    line = fh.readline()
                    if not line or not line.endswith(b"\n"):
                        break
                    offset = fh.tell()
                    try:
                        event = json.loads(line)
                        if not isinstance(event, dict):
                            raise ValueError("ledger entry is not an object")
                    except (ValueError, UnicodeDecodeError):
                        _ledger_counts["malformed"] += 1
                        continue
                    kind = event.get("event_type")
                    if kind in _EVENT_TYPES:
                        counts = _ledger_counts["by_type"]
                        counts[kind] = counts.get(kind, 0) + 1
                        if kind == "run.finished":
                            status = event.get("status")
                            if status not in _STATUSES:
                                status = "unknown"
                            counts = _ledger_counts["run_finished"]
                            counts[status] = counts.get(status, 0) + 1
                _ledger_offsets[name] = (stat.st_ino, offset)
                _ledger_counts["last_emit"] = max(_ledger_counts["last_emit"], stat.st_mtime)
        except FileNotFoundError:
            continue  # retention may remove a file while it is being scanned
    for name in [n for n in _ledger_offsets if n not in names]:
        del _ledger_offsets[name]  # pruned file: its counts stay in _ledger_counts
    _save_ledger_state()


def _atomic_json(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = f"{path}.{os.getpid()}-{threading.get_ident()}.tmp"  # unique per writer thread
    with open(tmp, "w") as fh:
        json.dump(data, fh)
    os.replace(tmp, path)


def _start_ticks(pid):
    """Process start time (clock ticks since boot) from /proc, or 0 if unavailable.
    Combined with the pid it identifies a process: pids are reused after a pod restart
    while proc-stats/ lives on the PVC."""
    try:
        with open(f"/proc/{pid}/stat") as fh:
            return int(fh.read().rsplit(")", 1)[1].split()[19])
    except (OSError, ValueError, IndexError):
        return 0


def _write_proc_stats(final=False, timeout=None):
    """Save this process's loss counters. Saves are serialized and the snapshot is taken under
    the save lock, so a later save never holds smaller counts than an earlier one. Once the
    exit flush has saved (final), worker saves are skipped so the final snapshot stays last."""
    global _exiting
    if not _save_lock.acquire(timeout=-1 if timeout is None else max(0.0, timeout)):
        return False
    try:
        if _exiting and not final:
            return False
        if final:
            _exiting = True
        with _lock:
            data = {key: _stats[key] for key in _LOSS_KEYS}
        pid = os.getpid()
        start = _start_ticks(pid)
        data.update(pid=pid, start=start, queue_depth=_queue.qsize())
        _atomic_json(os.path.join(_DIR, "proc-stats", f"{pid}-{start}.json"), data)
        return True
    finally:
        _save_lock.release()


def _pid_alive(pid, start):
    try:
        os.kill(pid, 0)
    except PermissionError:
        pass
    except ProcessLookupError:
        return False
    return _start_ticks(pid) == start


def _process_totals():
    """Sum loss counters of live processes and of exited ones (retired.json).
    retired.json records which stats files it already absorbed, so a crash or unlink failure
    between updating it and deleting the file does not count that process twice."""
    directory = os.path.join(_DIR, "proc-stats")
    os.makedirs(directory, exist_ok=True)
    retired_path = os.path.join(directory, "retired.json")
    try:
        with open(retired_path) as fh:
            retired = json.load(fh)
    except FileNotFoundError:
        retired = {}
    names = os.listdir(directory)
    # Ids whose file is gone can never be absorbed again; drop them to keep the file small.
    absorbed = {n for n in retired.get("absorbed", []) if n in names}
    if absorbed != set(retired.get("absorbed", [])):
        retired["absorbed"] = sorted(absorbed)
        _atomic_json(retired_path, retired)
    totals = {key: int(retired.get(key, 0)) for key in _LOSS_KEYS}
    depth = processes = 0
    for name in names:
        m = re.fullmatch(r"(\d+)-(\d+)\.json", name)
        if not m:
            continue
        path = os.path.join(directory, name)
        try:
            if name in absorbed:
                os.unlink(path)  # already in retired totals; only the deletion was left
                continue
            pid, start = int(m.group(1)), int(m.group(2))
            # Check liveness before reading: a process that saves its final snapshot and exits
            # after the read would otherwise be retired with its older values.
            alive = _pid_alive(pid, start)
            with open(path) as fh:
                data = json.load(fh)
            if pid <= 0 or data.get("pid") != pid or data.get("start") != start:
                continue
            values = {key: max(0, int(data.get(key, 0))) for key in _LOSS_KEYS}
            if alive:
                processes += 1
                depth += max(0, int(data.get("queue_depth", 0)))
            else:
                for key in _LOSS_KEYS:
                    retired[key] = int(retired.get(key, 0)) + values[key]
                absorbed.add(name)
                retired["absorbed"] = sorted(absorbed)
                _atomic_json(retired_path, retired)
                try:
                    os.unlink(path)
                except OSError:
                    pass  # absorbed: deleted on a later pass; still counted below (no dip)
            for key in _LOSS_KEYS:
                totals[key] += values[key]
        except (OSError, ValueError, TypeError, AttributeError):
            continue
    return totals, depth, processes


def _metrics_text():
    _read_ledger()
    s, depth, processes = _process_totals()
    ledger = _ledger_counts
    lines = [
        "# HELP ai_ops_hermes_info Hermes AI ops observer schema and definition versions.",
        "# TYPE ai_ops_hermes_info gauge",
        f'ai_ops_hermes_info{{schema_version="{SCHEMA}",definition_version="{DEFINITION}"}} 1',
        "# HELP ai_ops_hermes_events_total Ledger events by event type (counted from retained ledger files, all processes).",
        "# TYPE ai_ops_hermes_events_total counter",
    ]
    for t in ("run.started", "run.finished", "approval.requested", "approval.resolved"):
        lines.append(f'ai_ops_hermes_events_total{{event_type="{t}"}} {ledger["by_type"].get(t, 0)}')
    lines += ["# HELP ai_ops_hermes_lost_events_total Events not written by reason (all processes, including exited ones).",
              "# TYPE ai_ops_hermes_lost_events_total counter"]
    for reason, key in (("queue_full", "dropped_queue_full"), ("file_full", "dropped_file_full"),
                        ("write_error", "write_errors")):
        lines.append(f'ai_ops_hermes_lost_events_total{{reason="{reason}"}} {s[key]}')
    lines += ["# HELP ai_ops_hermes_turns_finished_total Finished turns by status (counted from retained ledger files, all processes).",
              "# TYPE ai_ops_hermes_turns_finished_total counter"]
    for st in ("succeeded", "failed", "interrupted", "unknown"):
        lines.append(f'ai_ops_hermes_turns_finished_total{{status="{st}"}} {ledger["run_finished"].get(st, 0)}')
    lines += ["# HELP ai_ops_hermes_api_request_errors_total Provider API request errors (all processes, including exited ones).",
              "# TYPE ai_ops_hermes_api_request_errors_total counter",
              f"ai_ops_hermes_api_request_errors_total {s['api_request_errors']}",
              "# HELP ai_ops_hermes_queue_depth Events waiting in the bounded queue.",
              "# TYPE ai_ops_hermes_queue_depth gauge",
              f"ai_ops_hermes_queue_depth {depth}",
              "# HELP ai_ops_hermes_processes Live processes reporting statistics.",
              "# TYPE ai_ops_hermes_processes gauge",
              f"ai_ops_hermes_processes {processes}",
              "# HELP ai_ops_hermes_ledger_malformed_lines_total Malformed ledger lines.",
              "# TYPE ai_ops_hermes_ledger_malformed_lines_total counter",
              f"ai_ops_hermes_ledger_malformed_lines_total {ledger['malformed']}"]
    if ledger["last_emit"]:
        lines += ["# TYPE ai_ops_hermes_last_emit_timestamp_seconds gauge",
                  f"ai_ops_hermes_last_emit_timestamp_seconds {int(ledger['last_emit'])}"]
    lines += ["# TYPE ai_ops_hermes_metrics_generated_timestamp_seconds gauge",
              f"ai_ops_hermes_metrics_generated_timestamp_seconds {int(time.time())}"]
    text = "\n".join(lines) + "\n"
    # BOXP-853: extra sections never break the existing series (spec O8).
    for section in (_turn_duration_text, _kohako_hikae_text):
        try:
            text += section()
        except Exception:
            _log.debug("ai ops metrics section failed", exc_info=True)
    return text


# ---------------------------------------------------------------------------
# BOXP-853: turn durations and kohako-hikae usage (vault Projects/kohako-hikae/observability-spec.md).
# Everything below exports counts, sums, sizes, times and fixed short labels only (O1).

_HOME = os.environ.get("HERMES_HOME", "/opt/data")
_HIKAE_DB = os.path.join(_HOME, "plugin-data", "kohako-hikae", "hikae.db")
_HIKAE_PLUGIN_DIR = os.path.join(_HOME, "plugins", "kohako-hikae")
_AGENT_LOG = os.path.join(_HOME, "logs", "agent.log")
_HIKAE_TABLES = ("obs", "taint", "seen", "alias", "mark")
_HIKAE_NEEDED = set(_HIKAE_TABLES) | {"todo"}
_HIKAE_BUSY_SECONDS = 0.2
_LOG_LEVELS = ("INFO", "WARNING", "ERROR", "CRITICAL")
# Hermes agent.log format: "%(asctime)s %(levelname)s%(session_tag)s %(name)s: %(message)s"
_HIKAE_LOG_LINE = re.compile(rb"^\S+ \S+ (INFO|WARNING|ERROR|CRITICAL|DEBUG)(?: \[[^\]\n]*\])? kohako_hikae: ")
_HIKAE_READY = re.compile(rb"kohako_hikae: kohako-hikae: ready \(([^)\n]*)\)")
_LOG_READ_MAX = 16 * 1024 * 1024  # per pass; the rest is read on the next pass
_DUR_BUCKETS = (5, 10, 20, 30, 45, 60, 90, 120, 180, 300, 600, 1200)
_DUR_MAX_SECONDS = 86400
_DUR_PENDING_MAX = 2048

_hikae_state = {}
_hikae_state_loaded = False
# O4: per-conversation compactions/injections from the previous pass, in memory only. Keys are
# salted hashes; the salt lives only in this process, and neither is written to the state file (O1).
_hikae_marks = None
_hikae_counted_since = None  # wall time of this process's first per-conversation pass (memory only)
_HIKAE_SALT = os.urandom(16)
_dur_state = {}
_dur_state_loaded = False


def _dur_state_reset():
    global _dur_state_loaded
    _dur_state.clear()
    # pending: in-memory only, key -> (start time, ledger file, byte offset of the start line).
    # The state file keeps byte offsets and numbers only, never task/run IDs (O1).
    _dur_state.update(offsets={}, pending=OrderedDict(),
                      hist={st: {"buckets": [0] * len(_DUR_BUCKETS), "count": 0, "sum": 0.0} for st in _STATUSES})
    _dur_state_loaded = False


_dur_state_reset()


def _load_json_state(name):
    """None when the file does not exist yet. Other errors propagate so nothing restarts from zero."""
    try:
        with open(os.path.join(_DIR, name)) as fh:
            state = json.load(fh)
    except FileNotFoundError:
        return None
    if not isinstance(state, dict):
        raise ValueError(f"{name} is not an object")
    return state


def _parse_ts(value):
    try:
        return datetime.strptime(value, "%Y-%m-%dT%H:%M:%S.%fZ").replace(tzinfo=timezone.utc).timestamp()
    except (TypeError, ValueError):
        return None


def _load_dur_state():
    global _dur_state_loaded
    if _dur_state_loaded:
        return
    state = _load_json_state("turn-duration-state.json")
    _dur_state_reset()
    if state is not None:
        _dur_state["offsets"] = {str(k): (int(v[0]), int(v[1])) for k, v in state["offsets"].items()}
        for st in _STATUSES:
            h = state["hist"][st]
            _dur_state["hist"][st] = {"buckets": [int(x) for x in h["buckets"]][:len(_DUR_BUCKETS)],
                                      "count": int(h["count"]), "sum": float(h["sum"])}
        replay = state.get("replay_from")
        if replay:
            _replay_pending(str(replay[0]), int(replay[1]))
    # No state yet (histogram just started): offsets start at 0, so the retained ledger is backfilled (O6).
    _dur_state_loaded = True


def _ledger_lines(fh, offset, limit=None):
    """(line start, line end, event dict) for complete lines from offset (up to limit)."""
    fh.seek(offset)
    while limit is None or offset < limit:
        line = fh.readline()
        if not line or not line.endswith(b"\n"):
            break
        start, offset = offset, fh.tell()
        try:
            event = json.loads(line)
        except (ValueError, UnicodeDecodeError):
            continue
        if isinstance(event, dict):
            yield start, offset, event


def _replay_pending(first, offset):
    """Rebuild the in-memory pending starts after a restart or owner change by re-reading the
    already counted part of the ledger from the oldest open start; nothing is counted again (O6)."""
    directory = os.path.join(_DIR, "ledger")
    for name in sorted(_dur_state["offsets"]):
        if name < first:
            continue
        done = _dur_state["offsets"][name][1]
        try:
            with open(os.path.join(directory, name), "rb") as fh:
                for start, _, event in _ledger_lines(fh, offset if name == first else 0, done):
                    _observe_duration(event, name, start, count=False)
        except FileNotFoundError:
            continue


def _observe_duration(event, name="", line_offset=0, count=True):
    kind = event.get("event_type")
    run_id = event.get("run_id")
    if kind not in ("run.started", "run.finished") or not run_id:
        return
    key = f"{event.get('task_id')}/{run_id}"
    at = _parse_ts(event.get("occurred_at"))
    pending = _dur_state["pending"]
    if kind == "run.started":
        if at is not None:
            pending[key] = (at, name, line_offset)
            pending.move_to_end(key)
            while len(pending) > _DUR_PENDING_MAX:
                pending.popitem(last=False)
        return
    entry = pending.pop(key, None)
    if entry is None or at is None or not count:
        return
    start = entry[0]
    seconds = at - start
    if seconds < 0 or seconds > _DUR_MAX_SECONDS:
        return
    status = event.get("status")
    h = _dur_state["hist"]["unknown" if status not in _STATUSES else status]
    for i, bound in enumerate(_DUR_BUCKETS):
        if seconds <= bound:
            h["buckets"][i] += 1
    h["count"] += 1
    h["sum"] += seconds


def _replay_from(offsets):
    """Oldest ledger position of a start that can still be paired (over a day old never pairs)."""
    pending = list(_dur_state["pending"].values())
    newest = max((at for at, _, _ in pending), default=0)
    return min(([n, o] for at, n, o in pending if n in offsets and newest - at <= _DUR_MAX_SECONDS), default=None)


def _read_durations():
    _load_dur_state()
    directory = os.path.join(_DIR, "ledger")
    names = sorted(os.listdir(directory) if os.path.isdir(directory) else [])
    offsets = _dur_state["offsets"]
    for name in names:
        if not (name.startswith("events-") and name.endswith(".jsonl")
                and len(name) == len("events-YYYY-MM-DD.jsonl")):
            continue
        try:
            with open(os.path.join(directory, name), "rb") as fh:
                stat = os.fstat(fh.fileno())
                previous = offsets.get(name)
                offset = previous[1] if previous and previous[0] == stat.st_ino and stat.st_size >= previous[1] else 0
                for start, offset, event in _ledger_lines(fh, offset):
                    _observe_duration(event, name, start)
                offsets[name] = (stat.st_ino, offset)
        except FileNotFoundError:
            continue
    for name in [n for n in offsets if n not in names]:
        del offsets[name]
    _atomic_json(os.path.join(_DIR, "turn-duration-state.json"), {
        "offsets": {k: list(v) for k, v in offsets.items()},
        "replay_from": _replay_from(offsets),
        "hist": _dur_state["hist"]})


def _num(value):
    return repr(round(value, 3)) if isinstance(value, float) else str(value)


def _turn_duration_text():
    _read_durations()
    lines = ["# HELP ai_ops_hermes_turn_duration_seconds Turn duration from paired run.started/run.finished ledger events.",
             "# TYPE ai_ops_hermes_turn_duration_seconds histogram"]
    for st in _STATUSES:
        h = _dur_state["hist"][st]
        for bound, n in zip(_DUR_BUCKETS, h["buckets"]):
            lines.append(f'ai_ops_hermes_turn_duration_seconds_bucket{{status="{st}",le="{bound}"}} {n}')
        lines.append(f'ai_ops_hermes_turn_duration_seconds_bucket{{status="{st}",le="+Inf"}} {h["count"]}')
        lines.append(f'ai_ops_hermes_turn_duration_seconds_sum{{status="{st}"}} {_num(h["sum"])}')
        lines.append(f'ai_ops_hermes_turn_duration_seconds_count{{status="{st}"}} {h["count"]}')
    return "\n".join(lines) + "\n"


def _load_hikae_state():
    global _hikae_state_loaded, _hikae_marks, _hikae_counted_since
    if _hikae_state_loaded:
        return
    _hikae_marks = _hikae_counted_since = None  # resuming from the file: no per-conversation memory yet
    state = _load_json_state("kohako-hikae-state.json")
    _hikae_state.clear()
    _hikae_state.update(last_compactions=None, last_injections=None, compactions_total=0, injections_total=0,
                        log_inode=None, log_offset=0, log_behind=False, log_levels={lv: 0 for lv in _LOG_LEVELS},
                        ready={"ok": 0, "degraded": 0})
    if state is not None:
        for key in ("last_compactions", "last_injections", "log_inode"):
            _hikae_state[key] = None if state.get(key) is None else int(state[key])
        for key in ("compactions_total", "injections_total", "log_offset"):
            _hikae_state[key] = int(state[key])
        _hikae_state["log_behind"] = bool(state.get("log_behind", False))
        _hikae_state["log_levels"].update({lv: int(state["log_levels"].get(lv, 0)) for lv in _LOG_LEVELS})
        _hikae_state["ready"].update({k: int(state["ready"].get(k, 0)) for k in ("ok", "degraded")})
    _hikae_state_loaded = True


def _hikae_wal(path):
    """Same decision as the plugin (S6b/F3) before SQLite touches the file: a WAL-mode file or a
    leftover -wal sibling would make even a read-only open create or replay files."""
    if os.path.exists(path + "-wal"):
        return True
    with open(path, "rb") as fh:
        head = fh.read(20)
    return head[:16] == b"SQLite format 3\x00" and len(head) >= 20 and (head[18] == 2 or head[19] == 2)


def _hikae_store(path):
    """(reason, counts or None). Read-only aggregate queries only (O2, O7)."""
    if not os.path.exists(path) or os.path.getsize(path) == 0:
        return "absent", None
    if _hikae_wal(path):
        return "wal", None
    conn = None
    try:
        conn = sqlite3.connect("file:" + quote(os.path.abspath(path)) + "?mode=ro", uri=True,
                               timeout=_HIKAE_BUSY_SECONDS, isolation_level=None)
        conn.execute("BEGIN")  # one snapshot for every count
        names = {n for (n,) in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        if not _HIKAE_NEEDED <= names:
            return "layout", None
        counts = {f"rows_{t}": conn.execute(f"SELECT count(*) FROM {t}").fetchone()[0] for t in _HIKAE_TABLES}
        counts["conversations"] = conn.execute("SELECT count(DISTINCT conversation_id) FROM obs").fetchone()[0]
        marks, p = {}, 0
        for conv, pending, c, i in conn.execute("SELECT conversation_id, pending, compactions, injections FROM mark"):
            key = hashlib.blake2b(str(conv).encode(), key=_HIKAE_SALT, digest_size=16).digest()
            marks[key] = (int(c), int(i))
            p += int(pending != 0)
        counts.update(marks=marks, pending=p, compactions=sum(c for c, _ in marks.values()),
                      injections=sum(i for _, i in marks.values()))
        counts["repack"] = conn.execute("SELECT count(*) FROM todo WHERE n > done").fetchone()[0]
        conn.execute("COMMIT")
        return "ok", counts
    except sqlite3.OperationalError as e:
        msg = str(e).lower()
        return ("busy" if "locked" in msg or "busy" in msg else "error"), None
    except sqlite3.Error:
        return "error", None
    finally:
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass


def _advance(marks):
    """Monotonic totals from per-conversation values (O4): add what each conversation gained since the
    previous pass, all of a new conversation's value, nothing for an evicted one. Without the previous
    pass in memory (first pass of a process) the gap since the saved state cannot be told apart from
    "nothing happened" (an eviction can cancel new work in the sum), so nothing is guessed: the totals
    stay where they were and counting restarts from this pass (kohako_hikae_counted_since).
    The same holds after a pass that could not read the store: the previous pass is forgotten."""
    global _hikae_marks, _hikae_counted_since
    for n, (total_key, last_key) in enumerate((("compactions_total", "last_compactions"),
                                               ("injections_total", "last_injections"))):
        value = sum(v[n] for v in marks.values())
        if _hikae_marks is not None:
            _hikae_state[total_key] += sum(max(0, v[n] - _hikae_marks.get(k, (0, 0))[n]) for k, v in marks.items())
        elif _hikae_state[last_key] is None:  # never counted before: the store's whole history so far
            _hikae_state[total_key] += value
        _hikae_state[last_key] = value
    if _hikae_marks is None:
        _hikae_counted_since = int(time.time())
    _hikae_marks = marks


def _count_log_bytes(data):
    """Count complete kohako_hikae records in data; returns bytes consumed (up to the last newline)."""
    end = data.rfind(b"\n") + 1
    for line in data[:end].split(b"\n"):
        m = _HIKAE_LOG_LINE.match(line)
        if not m or m.group(1) == b"DEBUG":
            continue
        _hikae_state["log_levels"][m.group(1).decode()] += 1
        r = _HIKAE_READY.search(line)
        if r and m.group(1) == b"INFO":
            parts = r.group(1).split()
            ok = bool(parts) and all(p.endswith(b"=ok") for p in parts)
            _hikae_state["ready"]["ok" if ok else "degraded"] += 1
    return end


def _read_from(path, offset):
    """Count up to _LOG_READ_MAX bytes from offset; returns (next offset, whether the end was reached)."""
    with open(path, "rb") as fh:
        fh.seek(offset)
        data = fh.read(_LOG_READ_MAX)
    return offset + _count_log_bytes(data), len(data) < _LOG_READ_MAX


def _rotated_index(inode):
    """Index n of the rotated file agent.log.n that keeps this inode, or None."""
    for n in range(1, 4):
        try:
            if os.stat(f"{_AGENT_LOG}.{n}").st_ino == inode:
                return n
        except OSError:
            continue
    return None


def _read_agent_log():
    """Count kohako_hikae records appended since the last pass; follows rotations (O5).
    Rotated files are read oldest first: the one we were reading, then every newer rotated
    file (from its start), then the current file, so a file rotated twice between passes is
    not skipped. Returns False when records were lost (the file we were reading is gone, or
    the log was truncated below the offset): that pass is a gap, not "read ok" (O3). A rotated
    file whose rest is larger than one pass is finished over the next passes before moving on.
    A pass that leaves records unread (more than _LOG_READ_MAX behind), and the pass that counts
    the last of such a backlog, are gaps too: the records would otherwise read as "none" now and
    be counted at a later time than they were written."""
    st = os.stat(_AGENT_LOG)
    inode, offset = _hikae_state["log_inode"], _hikae_state["log_offset"]
    complete = True
    if inode is not None and inode != st.st_ino:
        n = _rotated_index(inode)
        if n is None:
            complete = False
        while n is not None:
            try:
                offset, done = _read_from(f"{_AGENT_LOG}.{n}", offset)
            except OSError:
                complete = False
                break
            if not done:  # stay on this file; newer ones are read once it is finished
                _hikae_state["log_inode"], _hikae_state["log_offset"] = inode, offset
                _hikae_state["log_behind"] = True
                return False
            if n == 1:
                break
            try:  # the next newer rotated file, read from its start
                inode, offset, n = os.stat(f"{_AGENT_LOG}.{n - 1}").st_ino, 0, n - 1
            except OSError:
                complete = False
                break
            if inode == st.st_ino:  # rotated again meanwhile: the current file is read below
                break
        offset = 0
    elif inode is not None and st.st_size < offset:
        complete = False
        offset = 0
    elif inode is None:
        offset = 0
    _hikae_state["log_offset"], done = _read_from(_AGENT_LOG, offset)
    _hikae_state["log_inode"] = st.st_ino
    behind = bool(_hikae_state.get("log_behind"))
    _hikae_state["log_behind"] = not done
    # ok only when nothing is left unread and nothing counted now was due on an earlier pass
    return complete and done and not behind


def _kohako_hikae_text():
    global _hikae_marks
    _load_hikae_state()
    installed = int(all(os.path.isfile(os.path.join(_HIKAE_PLUGIN_DIR, n))
                        for n in ("plugin.yaml", "__init__.py", "core.py")))
    started = time.monotonic()
    try:
        reason, counts = _hikae_store(_HIKAE_DB)
    except OSError:
        reason, counts = "error", None
    elapsed = time.monotonic() - started
    try:
        stat = os.stat(_HIKAE_DB)
        present = int(stat.st_size > 0)
    except OSError:
        stat, present = None, 0
    if counts is not None:
        _advance(counts.pop("marks"))
    else:  # gains made while unread cannot be recovered per conversation: restart at the next read (O4)
        _hikae_marks = None
    try:
        log_ok = int(_read_agent_log())
    except OSError:
        log_ok = 0
    _atomic_json(os.path.join(_DIR, "kohako-hikae-state.json"), _hikae_state)
    lines = ["# HELP kohako_hikae_installed Whether the three kohako-hikae plugin files are installed.",
             "# TYPE kohako_hikae_installed gauge",
             f"kohako_hikae_installed {installed}",
             "# HELP kohako_hikae_store_present Whether hikae.db exists and is not empty.",
             "# TYPE kohako_hikae_store_present gauge",
             f"kohako_hikae_store_present {present}",
             "# HELP kohako_hikae_store_read_ok Whether this pass could count hikae.db (reason: ok absent busy wal layout error).",
             "# TYPE kohako_hikae_store_read_ok gauge",
             f'kohako_hikae_store_read_ok{{reason="{reason}"}} {int(counts is not None)}',
             "# TYPE kohako_hikae_store_read_seconds gauge",
             f"kohako_hikae_store_read_seconds {elapsed:.4f}"]
    if present:
        lines += ["# TYPE kohako_hikae_store_bytes gauge",
                  f"kohako_hikae_store_bytes {stat.st_size}",
                  "# TYPE kohako_hikae_store_modified_timestamp_seconds gauge",
                  f"kohako_hikae_store_modified_timestamp_seconds {int(stat.st_mtime)}"]
    if counts is not None:  # absent when not counted: missing, not zero (O3)
        lines += ["# HELP kohako_hikae_store_rows Rows per hikae.db table.",
                  "# TYPE kohako_hikae_store_rows gauge"]
        lines += [f'kohako_hikae_store_rows{{table="{t}"}} {counts["rows_" + t]}' for t in _HIKAE_TABLES]
        lines += ["# HELP kohako_hikae_conversations Conversations with kept notes.",
                  "# TYPE kohako_hikae_conversations gauge",
                  f"kohako_hikae_conversations {counts['conversations']}",
                  "# HELP kohako_hikae_injections_pending Conversations compacted but not yet given their notes.",
                  "# TYPE kohako_hikae_injections_pending gauge",
                  f"kohako_hikae_injections_pending {counts['pending']}",
                  "# HELP kohako_hikae_repack_pending Repack records still to be done (todo n > done).",
                  "# TYPE kohako_hikae_repack_pending gauge",
                  f"kohako_hikae_repack_pending {counts['repack']}",
                  "# HELP kohako_hikae_compactions_total Compactions seen by kohako-hikae (monotonic across evictions).",
                  "# TYPE kohako_hikae_compactions_total counter",
                  f"kohako_hikae_compactions_total {_hikae_state['compactions_total']}",
                  "# HELP kohako_hikae_injections_total Notes attached after a compaction (monotonic across evictions).",
                  "# TYPE kohako_hikae_injections_total counter",
                  f"kohako_hikae_injections_total {_hikae_state['injections_total']}",
                  "# HELP kohako_hikae_counted_since_timestamp_seconds Since when the totals count every gain exactly (gaps before it are unknown, not zero).",
                  "# TYPE kohako_hikae_counted_since_timestamp_seconds gauge",
                  f"kohako_hikae_counted_since_timestamp_seconds {_hikae_counted_since}"]
    lines += ["# HELP kohako_hikae_log_read_ok Whether agent.log could be read in this pass.",
              "# TYPE kohako_hikae_log_read_ok gauge",
              f"kohako_hikae_log_read_ok {log_ok}"]
    if log_ok:  # unreadable log: absent (missing), not a 0 that reads as "no anomalies" (O3)
        lines += ["# HELP kohako_hikae_log_lines_total kohako_hikae records in agent.log by level (counts only).",
                  "# TYPE kohako_hikae_log_lines_total counter"]
        lines += [f'kohako_hikae_log_lines_total{{level="{lv}"}} {_hikae_state["log_levels"][lv]}' for lv in _LOG_LEVELS]
        # the start self-check is counted from agent.log as well, so it is missing with the log
        lines += ["# HELP kohako_hikae_ready_total Plugin start self-checks (ok = every check ok).",
                  "# TYPE kohako_hikae_ready_total counter"]
        lines += [f'kohako_hikae_ready_total{{state="{k}"}} {_hikae_state["ready"][k]}' for k in ("ok", "degraded")]
    return "\n".join(lines) + "\n"


def _metrics_owner():
    """Only one process aggregates and exports metrics.prom."""
    global _metrics_lock
    if _metrics_lock is None:
        os.makedirs(_DIR, exist_ok=True)
        fd = os.open(os.path.join(_DIR, "metrics.lock"), os.O_WRONLY | os.O_CREAT, 0o644)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            os.close(fd)
            return False
        _metrics_lock = fd
    return True


def _write_metrics():
    _write_proc_stats()
    if not _metrics_owner():
        return
    path = os.path.join(_DIR, "metrics.prom")
    os.makedirs(_DIR, exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w") as fh:
        fh.write(_metrics_text())
    os.replace(tmp, path)
    _prune()


def _prune():
    """Remove expired day files, only by the metrics owner and only once every complete line
    is counted in the persisted ledger state (same inode, offset at end of file). A file that
    was never counted (owner down, first start) is kept until a later pass has read it."""
    cutoff = (_now() - timedelta(days=_RETENTION_DAYS)).strftime("%Y-%m-%d")
    d = os.path.join(_DIR, "ledger")
    for name in os.listdir(d) if os.path.isdir(d) else []:
        if name.startswith("events-") and name.endswith(".jsonl") and name[7:17] < cutoff:
            path = os.path.join(d, name)
            try:
                stat = os.stat(path)
                counted = _ledger_offsets.get(name)
                if not counted or counted[0] != stat.st_ino or counted[1] != stat.st_size:
                    continue
                os.remove(path)
            except OSError:
                pass
    d = os.path.join(_DIR, "aux-ledger")  # read whole by the exporter: no count to keep
    for name in os.listdir(d) if os.path.isdir(d) else []:
        if name.startswith("events-") and name.endswith(".jsonl") and name[7:17] < cutoff:
            try:
                os.remove(os.path.join(d, name))
            except OSError:
                pass


def _drain(timeout):
    """Write one queued event. The event is taken from the queue only while holding the write
    lock, so the exit flush never sees an empty queue while an event is held outside the lock
    (it would save final stats and exit before that event is written or counted as lost)."""
    end = time.monotonic() + timeout
    while True:
        _wake.clear()  # before checking: an enqueue after the check sets it again
        with _write_lock:
            e = _take()
            if e is not None:
                _write_taken(e)
                return True
        remaining = end - time.monotonic()
        if remaining <= 0:
            return False
        _wake.wait(remaining)


def _take():
    """Take one queued event as in-flight (caller holds the write lock). Once the exit flush has
    abandoned writing, nothing is taken any more: what is left is counted as dropped instead."""
    global _inflight
    with _lock:
        if _abandoned:
            return None
        try:
            e = _queue.get_nowait()
        except queue.Empty:
            return None
        _inflight = 1
        return e


def _write_taken(e):
    failed = False
    try:
        _write_unlocked(e)
    except Exception:
        failed = True
    _finish_inflight(failed)


def _finish_inflight(failed):
    """End the worker's in-flight write. If the exit flush already gave up on it, the event was
    counted as a write error in the final snapshot, so it is not counted again."""
    global _inflight
    with _lock:
        _inflight = 0
        if failed and not _abandoned:
            _stats["write_errors"] = _stats.get("write_errors", 0) + 1


def _abandon_inflight():
    """Called when the exit flush cannot get the write lock: the worker's in-flight event may
    still fail after the final save, which nothing would record. Count it as a write error now
    (conservative: if the late write succeeds, the loss counter over-counts by that event)."""
    global _inflight, _abandoned
    with _lock:
        _abandoned = True
        _stats["write_errors"] = _stats.get("write_errors", 0) + _inflight
        _inflight = 0


def _run():
    last = 0.0
    while True:
        _drain(5.0)
        try:
            _aux_expire()
            _write_proc_stats()
            if time.time() - last >= 60:
                last = time.time()
                _write_metrics()  # the owner prunes after counting
        except Exception:
            _log.debug("ai ops metrics write failed", exc_info=True)


def _flush_at_exit(deadline_seconds=2.0):
    """On interpreter exit, write what is still queued and save this process's loss counters,
    so losses after the last periodic save are retired instead of lost. The whole flush
    (lock waits and storage I/O) runs in a daemon thread bounded by the deadline, so a stuck
    worker or storage never blocks agent exit. Events not written in time count as
    queue_full losses; if even the final save cannot finish, the last periodic save remains."""
    end = time.monotonic() + deadline_seconds
    t = threading.Thread(target=_flush_body, args=(end,), name="boxp-ai-ops-exit", daemon=True)
    t.start()
    t.join(max(0.0, end - time.monotonic()) + 0.5)
    if t.is_alive():
        # The flush itself is stuck (e.g. in its own write): count its in-flight event and the
        # rest of the queue as lost here and save once more, also bounded.
        _abandon_inflight()
        _drop_queued()
        s = threading.Thread(target=_write_proc_stats, kwargs={"final": True, "timeout": 0.5},
                             name="boxp-ai-ops-exit-save", daemon=True)
        s.start()
        s.join(1.0)


def _drop_queued():
    while True:
        try:
            _queue.get_nowait()
        except queue.Empty:
            return
        _count("dropped_queue_full")


def _flush_body(end):
    try:
        while time.monotonic() < end:
            if not _write_lock.acquire(timeout=max(0.0, end - time.monotonic())):
                _abandon_inflight()  # the worker is stuck holding the lock: give up writing
                break
            try:
                e = _take()
                if e is None:
                    break
                _write_taken(e)  # in-flight, so the caller can count it if this write hangs
            finally:
                _write_lock.release()
        _drop_queued()
        _write_proc_stats(final=True, timeout=max(0.0, end - time.monotonic()))
    except Exception:
        _log.debug("ai ops exit flush failed", exc_info=True)


def _start_worker():
    global _worker
    with _lock:
        if _worker is None:
            _worker = threading.Thread(target=_run, name="boxp-ai-ops-observer", daemon=True)
            _worker.start()
            atexit.register(_flush_at_exit_once)
            _install_sigterm()


def _flush_at_exit_once():
    if _exit_once.acquire(blocking=False):
        try:
            _flush_at_exit()
        finally:
            _exit_done.set()
    else:
        _exit_done.wait(4.0)  # the SIGTERM flusher is running it: let it finish before exit


def _install_sigterm():
    """Kubernetes stops the pod with SIGTERM, and with the default disposition Python dies
    without running atexit. The handler itself takes no locks: the main thread may be
    interrupted while holding one, and waiting on it from the handler would never return.
    - default disposition: wake a flusher thread and return; it flushes (bounded) and then
      re-delivers SIGTERM, which the handler turns into the default termination.
    - previous Python handler: call it directly. If it exits, atexit flushes; if it only
      requests a graceful shutdown and returns, events and losses during that shutdown are
      still flushed by atexit instead of being cut off by an early final snapshot.
    Ignored or C-level handlers are left alone; atexit still flushes on normal exit."""
    if threading.current_thread() is not threading.main_thread():
        return
    try:
        prev = signal.getsignal(signal.SIGTERM)
    except (ValueError, OSError):
        return
    if prev is None or prev is signal.SIG_IGN:
        return

    def _on_sigterm(signum, frame):
        if callable(prev):
            prev(signum, frame)
            return
        if _term_kill or _exit_done.is_set():
            signal.signal(signum, signal.SIG_DFL)
            os.kill(os.getpid(), signum)
            return
        _term_requested.set()

    if not callable(prev):
        threading.Thread(target=_sigterm_flusher, name="boxp-ai-ops-sigterm", daemon=True).start()
    try:
        signal.signal(signal.SIGTERM, _on_sigterm)
    except (ValueError, OSError):
        _log.debug("ai ops sigterm handler not installed", exc_info=True)


def _sigterm_flusher():
    global _term_kill
    _term_requested.wait()
    f = threading.Thread(target=_flush_at_exit_once, name="boxp-ai-ops-exit-once", daemon=True)
    f.start()
    f.join(4.0)
    _term_kill = True
    os.kill(os.getpid(), signal.SIGTERM)
    time.sleep(5.0)  # the main thread could not run the handler (stuck in C): end like SIG_DFL
    os._exit(128 + signal.SIGTERM)
