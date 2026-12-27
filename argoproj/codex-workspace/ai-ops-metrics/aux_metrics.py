"""BOXP-1459: auxiliary model usage (ai_aux_*) from the metadata-only JSONL ledger.

Spec: vault Projects/hermes-aux-model-metrics/spec.md. The same file is shipped by hermes-agent and
codex-workspace (tests/workflows/test_aux_metrics.py checks they are identical). Values are exact
counts over fixed windows, not counters: with a few calls a day, rate()/increase() would miss them.
Nothing is estimated silently: missing usage, missing latency and never-called models stay missing.
"""
import json
import math
import os
import re
import time
from datetime import datetime, timezone

SCHEMA = "ai-aux/v1"
WINDOWS = (("24h", 86400), ("7d", 7 * 86400), ("30d", 30 * 86400))
SOURCES = ("production", "shadow", "probe")
OUTCOMES = ("success", "error", "timeout", "cancelled")
VERDICTS = ("approve", "deny", "escalate", "failed")
EXPECTED = ("approve", "deny", "escalate")
TOKENS = ("input_tokens", "output_tokens", "cache_read_tokens", "reasoning_tokens")
# Models compared for the auxiliary judgement; listed even before their first call.
CANDIDATES = (("openai-codex", "gpt-6.3-astra"), ("cloudflare-workers-ai", "clef-2"), ("typesafe", "jev-1.16.0"))
LABEL = re.compile(r"[A-Za-z0-9_.:/@-]{1,64}")
DAY_FILE = re.compile(r"events-(\d{4}-\d{2}-\d{2})\.jsonl")
MAX_SERIES = 40
MAX_FILE_BYTES = 8 * 1024 * 1024
TTL = 60
_cache = {}


def estimated_units(provider, model, at, tokens):
    """(unit, amount) from the published input price, or None when no per-call price exists."""
    if provider == "cloudflare-workers-ai" and model == "clef-2":
        return "neurons", tokens * 21818 / 1e6
    if provider == "typesafe" and model.startswith("jev-"):
        intro = model == "jev-1.16.0" and at < datetime(2027, 1, 1, tzinfo=timezone.utc).timestamp()
        return "usd", tokens * (0.021 if intro else 0.042) / 1e6
    return None


def _time(value):
    if not isinstance(value, str) or not value.endswith("Z"):
        raise ValueError("invalid time")
    return datetime.fromisoformat(value[:-1] + "+00:00").timestamp()


def _name(value):
    if not isinstance(value, str) or not LABEL.fullmatch(value):
        raise ValueError("invalid label")
    return value


def _number(value):
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value < 0:
        raise ValueError("invalid number")
    return value


def parse(line):
    e = json.loads(line)
    if not isinstance(e, dict) or e.get("schema") != SCHEMA or e.get("source") not in SOURCES:
        raise ValueError("invalid record")
    out = {"type": e.get("type"), "at": _time(e.get("at")),
           "key": (e["source"], _name(e.get("task")), _name(e.get("provider")), _name(e.get("model")))}
    if out["type"] == "call":
        if e.get("outcome") not in OUTCOMES:
            raise ValueError("invalid outcome")
        out.update(outcome=e["outcome"], fallback=e.get("fallback") is True,
                   latency=None if e.get("latency_ms") is None else _number(e["latency_ms"]) / 1000,
                   tokens={t: _number(e[t]) for t in TOKENS if e.get(t) is not None})
    elif out["type"] == "verdict":
        if e.get("verdict") not in VERDICTS or e.get("expected") not in (None,) + EXPECTED:
            raise ValueError("invalid verdict")
        out.update(verdict=e["verdict"], expected=e.get("expected"),
                   dataset=_name(e["dataset"]) if e.get("dataset") else "none")
    else:
        raise ValueError("invalid type")
    return out


def read_ledger(directory, now):
    """(records of the longest window, last call per key, invalid lines, readable)."""
    records, last, invalid = [], {}, 0
    try:
        names = sorted(n for n in os.listdir(directory) if DAY_FILE.fullmatch(n))
    except OSError:
        return records, last, invalid, 0
    readable = 1
    for name in names:
        try:
            with open(os.path.join(directory, name), "rb") as fh:
                data = fh.read(MAX_FILE_BYTES + 1)
        except OSError:
            readable = 0
            continue
        if len(data) > MAX_FILE_BYTES:
            readable = 0  # counts would be partial
        for line in data[:MAX_FILE_BYTES].split(b"\n")[:-1]:  # an unfinished last line is still being written
            try:
                r = parse(line)
            except (ValueError, TypeError, KeyError, RecursionError):
                invalid += 1
                continue
            if r["type"] == "call":
                last[r["key"]] = max(last.get(r["key"], 0), r["at"])
            if now - WINDOWS[-1][1] < r["at"] <= now + 60:
                records.append(r)
    return records, last, invalid, readable


def recording_since(directory):
    try:
        with open(os.path.join(directory, "recording-since")) as fh:
            return _time(fh.read(64).strip())
    except (OSError, ValueError):
        return None


def rank(values, q):
    ordered = sorted(values)
    return ordered[max(0, math.ceil(q * len(ordered)) - 1)]


def _labels(**kv):
    return ",".join(f'{k}="{v}"' for k, v in kv.items())


def metrics(directory, now=None):
    now = time.time() if now is None else now
    records, last, invalid, readable = read_ledger(directory, now)
    lines = []

    def metric(name, help_text, samples):
        lines.extend((f"# HELP {name} {help_text}", f"# TYPE {name} gauge"))
        lines.extend(f"{name}{{{lbl}}} {v}" if lbl else f"{name} {v}" for lbl, v in samples)

    recent = dict(last)
    for r in records:
        recent[r["key"]] = max(recent.get(r["key"], 0), r["at"])
    truncated = int(len(recent) > MAX_SERIES)
    keys = sorted(sorted(recent, key=lambda k: (-recent[k], k))[:MAX_SERIES])  # retired models go first
    base = {k: dict(zip(("source", "task", "provider", "model"), k)) for k in keys}
    calls, falls, lat, nousage, tokens, units, verdicts, evals = [], [], [], [], [], [], [], []
    for window, seconds in WINDOWS:
        inside = [r for r in records if r["at"] > now - seconds]
        for k in keys:
            mine = [r for r in inside if r["key"] == k and r["type"] == "call"]
            b = dict(base[k], window=window)
            if k in last:
                calls += [(_labels(**b, outcome=o), sum(r["outcome"] == o for r in mine)) for o in OUTCOMES]
                falls.append((_labels(**b), sum(r["fallback"] for r in mine)))
            ok = [r for r in mine if r["outcome"] == "success"]
            times = [r["latency"] for r in ok if r["latency"] is not None]
            if times:
                lat += [(_labels(**b, quantile=q), round(rank(times, float(q)), 3)) for q in ("0.5", "0.95")]
            if ok:
                nousage += [(_labels(**b, kind=t), sum(t + "_tokens" not in r["tokens"] for r in ok)) for t in ("input", "output")]
            for t in TOKENS:
                got = [r["tokens"][t] for r in mine if t in r["tokens"]]
                if got:
                    tokens.append((_labels(**b, kind=t[:-7]), sum(got)))
            est = [u for r in mine if "input_tokens" in r["tokens"]
                   for u in [estimated_units(k[2], k[3], r["at"], r["tokens"]["input_tokens"])] if u]
            if est:
                units.append((_labels(**b, unit=est[0][0], basis="estimated"), round(sum(u[1] for u in est), 9)))
            judged = [r for r in inside if r["key"] == k and r["type"] == "verdict"]
            if judged:
                verdicts += [(_labels(**b, verdict=v), sum(r["verdict"] == v for r in judged)) for v in VERDICTS]
            for dataset in sorted({r["dataset"] for r in judged if r["expected"]}):
                rows = [r for r in judged if r["expected"] and r["dataset"] == dataset]
                evals += [(_labels(**b, dataset=dataset, expected=x, verdict=v),
                           sum(r["expected"] == x and r["verdict"] == v for r in rows))
                          for x in EXPECTED for v in VERDICTS]
    metric("ai_aux_calls", "Auxiliary provider attempts in the window by outcome.", calls)
    metric("ai_aux_fallback_calls", "Attempts sent to another model or provider than the first attempt of the same call.", falls)
    metric("ai_aux_latency_seconds", "Nearest-rank latency of successful attempts (absent without samples).", lat)
    metric("ai_aux_calls_without_usage", "Successful attempts that reported no input or no output tokens.", nousage)
    metric("ai_aux_tokens", "Reported tokens (input includes cache_read). Absent when never reported.", tokens)
    metric("ai_aux_estimated_units", "Usage computed from reported input tokens and the published price; not a bill.", units)
    metric("ai_aux_verdicts", "Judgements in the window.", verdicts)
    metric("ai_aux_labelled_verdicts", "Judgements on labelled synthetic cases, expected against returned.", evals)
    metric("ai_aux_last_call_timestamp_seconds", "Last attempt in the retained ledger.",
           [(_labels(**base[k]), int(last[k])) for k in keys if k in last])
    # A path check or another use (e.g. ci_decision) is not a trial of the command approval.
    called = {(k[2], k[3]) for k in last if k[0] != "probe" and k[1] == "approval"}
    # An unread file or line may hold the call, so it does not show that nothing was recorded.
    absent = "no_calls" if readable and not invalid else "unknown"
    metric("ai_aux_candidate_state", "Whether a compared model has any approval call in the retained ledger (path checks excluded).",
           [(_labels(provider=p, model=m, state="recorded" if (p, m) in called else absent), 1) for p, m in CANDIDATES])
    since = recording_since(directory)
    metric("ai_aux_recording_since_timestamp_seconds", "When this ledger started recording.",
           [("", int(since))] if since is not None else [])
    metric("ai_aux_ledger_readable", "Whether every ledger file could be read in full (0 = counts are unknown).", [("", readable)])
    metric("ai_aux_ledger_invalid_lines", "Ledger lines that could not be counted.", [("", invalid)])
    metric("ai_aux_series_truncated", "Whether models beyond the series limit were left out.", [("", truncated)])
    metric("ai_aux_generated_timestamp_seconds", "When the ledger was read.", [("", int(now))])
    return ("\n".join(lines) + "\n").encode()


def cached(directory):
    if not directory:
        return b""
    now = time.time()
    at, body = _cache.get(directory, (0, b""))
    if now - at > TTL:
        body = metrics(directory, now)
        _cache[directory] = (now, body)
    return body
