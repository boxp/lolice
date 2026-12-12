"""kohako-location: the Owner's last known position for the home and Even AI conversations (BOXP-1198).

Spec: vault Projects/kohako-home/location-spec.md (rules D, E, F). Positions in tests are fictional.

- ``POST /v1/kohako/location`` (Hermes API server, the server's own bearer check): the home BFF sends the
  whole state of one slot (``owner`` or ``verifier``): ``rev``, ``state`` (unset/on/off), ``fix`` (the latest
  position, unrounded) and ``failure`` (the latest failed attempt). A push whose ``rev`` is lower than the one
  held is dropped. The state is kept in memory only and forgotten 5 minutes after the last push (the BFF sends
  it again right before every home / Even / verifier turn, so a restart is healed on the first turn).
- Tool ``kohako_location`` (no arguments, read only): the home conversation ``kohako-web-<id>`` and the Even AI
  conversation ``kohako-web-evenai-<id>`` read the owner slot, the verifier conversation ``kohako-verify-<id>``
  the verifier slot. Any other session reads nothing. The kohako-g2-context gate keeps G2 / touch / telop turns
  of the home session away from every tool as before.
- ``pre_tool_call``: refuses ``kohako_location`` outside those sessions, and in an Even AI conversation refuses
  any other tool whose arguments carry a number of 3 or more decimals within 0.001 of the stored latitude or
  longitude (the Owner approved replies based on the position on the Even path, not the coordinates).
Logs carry the slot, the state and the result kind only: never a coordinate, an accuracy or a time.
"""
import json
import logging
import math
import re
import threading
import time
from datetime import datetime, timedelta, timezone

_log = logging.getLogger(__name__)
_lock = threading.Lock()
_slots = {}

ROUTE = "/v1/kohako/location"
TOOLSET = "kohako-location"
TOOL = "kohako_location"
MARK = "【kohako_location】"
KEEP_SECONDS = 300
_time = time.time  # the gate's clock (tests replace it)
FRESH_MS = 10 * 60_000
COARSE_M = 1000
REASONS = {"denied": "ブラウザの許可なし", "unavailable": "取得できず", "timeout": "時間切れ", "unsupported": "端末が非対応"}
_SESSIONS = (
    (re.compile(r"kohako-web-evenai-[0-9a-z]{6,12}"), "owner", True),
    (re.compile(r"kohako-web-[0-9a-z]{6,12}"), "owner", False),
    (re.compile(r"kohako-verify-[0-9a-z]{6,12}"), "verifier", False),
)
_NUMBER = re.compile(r"(?<![\d.])-?\d{1,3}\.\d{3,}")
_JST = timezone(timedelta(hours=9))
_REFUSED = MARK + "この会話では位置を読めません"
_TOOL_BLOCK = "位置の道具（kohako_location）はこの会話では使えません。"
_EVEN_BLOCK = ("Even AI の会話では、座標を道具へ渡せません。地名・駅名・施設名に言い換えて調べてください。"
               "返答にも座標の数値は書かないでください。")

SCHEMA = {
    "name": TOOL,
    "description": (
        "ご主人さまが家の画面（kohako-home）を開いていた時に測った、最後に分かっている位置を読む（読むだけ）。"
        "場所が要る話題で最初に呼ぶ。10 分以内なら現在地、それより古ければ『最後に分かっている位置』として返る。"
        "座標は返答に書かず、記憶・vault・票・通知・外部の投稿へ書かない。"
    ),
    "parameters": {"type": "object", "properties": {}, "required": []},
}


def register(ctx):
    ctx.register_platform_handler("api_server", _wire)
    ctx.register_tool(TOOL, TOOLSET, SCHEMA, read_tool, description="家の画面で最後に測った位置を読む")
    ctx.register_hook("pre_tool_call", _gate)


def _wire(native, adapter):
    from aiohttp import web

    async def handler(request):
        status, body = await _handle(request, adapter)
        return web.json_response(body, status=status)

    native.router.add_post(ROUTE, handler)
    _log.info("kohako-location: route registered")


def _session(session_id):
    if not isinstance(session_id, str):
        return None
    for pattern, slot, even in _SESSIONS:
        if pattern.fullmatch(session_id):
            return slot, even
    return None


def _number(v, low, high):
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v) and low <= v <= high


def _ms(v):
    return isinstance(v, int) and not isinstance(v, bool) and 0 < v < 2 ** 53


def validate(body):
    """The slot's state, or None when the BFF request is out of contract."""
    if not isinstance(body, dict) or set(body) != {"slot", "rev", "state", "fix", "failure"}:
        return None
    slot, rev, state, fix, failure = (body[k] for k in ("slot", "rev", "state", "fix", "failure"))
    if slot not in ("owner", "verifier") or not (isinstance(rev, int) and not isinstance(rev, bool) and 0 <= rev < 2 ** 53):
        return None
    if state not in ("unset", "on", "off"):
        return None
    if fix is not None:
        if state != "on" or not isinstance(fix, dict) or set(fix) != {"lat", "lon", "accuracy", "capturedAt"}:
            return None
        if not (_number(fix["lat"], -90, 90) and _number(fix["lon"], -180, 180)
                and _number(fix["accuracy"], 0, 1_000_000) and _ms(fix["capturedAt"])):
            return None
    if failure is not None:
        if state != "on" or not isinstance(failure, dict) or set(failure) != {"reason", "at"}:
            return None
        if failure["reason"] not in REASONS or not _ms(failure["at"]):
            return None
    return {"slot": slot, "rev": rev, "state": state, "fix": fix, "failure": failure}


async def _handle(request, adapter, now=None):
    now = now or time.time
    check = getattr(adapter, "_check_auth", None)
    if check is None:
        return 503, {"error": "auth_unavailable"}
    if check(request) is not None:
        return 401, {"error": "unauthorized"}
    try:
        body = await request.json()
    except Exception:
        return 400, {"error": "invalid"}
    pushed = validate(body)
    if pushed is None:
        return 400, {"error": "invalid"}
    applied = put(pushed, now())
    _log.info("kohako-location: update slot=%s state=%s applied=%s", pushed["slot"], pushed["state"], applied)
    return 200, {"applied": applied}


def put(pushed, at):
    with _lock:
        held = _slots.get(pushed["slot"])
        if held is not None and pushed["rev"] < held["rev"]:
            return False
        _slots[pushed["slot"]] = {**pushed, "received": at}
        return True


def _held(slot, at):
    with _lock:
        for name in [k for k, v in _slots.items() if at - v["received"] > KEEP_SECONDS]:
            del _slots[name]
        held = _slots.get(slot)
        return None if held is None else dict(held)


def _clock(ms):
    t = datetime.fromtimestamp(ms / 1000, _JST)
    return f"{t.month}/{t.day} {t.hour:02d}:{t.minute:02d}"


def _ago(ms):
    minutes = max(0, int(ms // 60_000))
    if minutes < 60:
        return f"{minutes}分前"
    if minutes < 24 * 60:
        return f"{minutes // 60}時間{minutes % 60}分前"
    return f"{minutes // (24 * 60)}日前"


def describe(held, at):
    """The tool's text for a slot state at `at` (seconds). Spec rule 17."""
    if held is None:
        return MARK + "位置なし（今は家から届いていない）"
    if held["state"] != "on":
        return MARK + "位置なし（共有OFF）"
    fix, failure = held["fix"], held["failure"]
    suffix = ""
    if failure is not None and (fix is None or failure["at"] > fix["capturedAt"]):
        suffix = f"。直近の取得は失敗（{REASONS[failure['reason']]}）"
    if fix is None:
        return MARK + "位置なし（まだ取得なし）" + suffix
    age = at * 1000 - fix["capturedAt"]
    accuracy = round(fix["accuracy"])
    where = f"緯度{fix['lat']:.6f} 経度{fix['lon']:.6f}"
    detail = f"精度 約{accuracy}m{'・おおまか' if accuracy > COARSE_M else ''}、{_clock(fix['capturedAt'])} 取得・{_ago(age)}"
    if age <= FRESH_MS:
        return f"{MARK}現在地: {where}（{detail}）{suffix}"
    return (f"{MARK}最後に分かっている位置（現在地とは限らない）: {where}（{detail}。"
            f"家の画面を開いていた時の位置で、その後の移動は入っていない）{suffix}")


def _kind(text):
    return "fresh" if "】現在地" in text else "stale" if "最後に分かっている位置" in text else "none"


def read_tool(args, session_id="", now=None, **_kw):
    try:
        found = _session(session_id)
        if found is None:
            _log.info("kohako-location: tool refused")
            return _REFUSED
        slot = found[0]
        at = (now or time.time)()
        text = describe(_held(slot, at), at)
        _log.info("kohako-location: tool slot=%s result=%s", slot, _kind(text))
        return text
    except Exception as exc:
        _log.warning("kohako-location: tool failed (%s)", type(exc).__name__)
        return MARK + "位置なし（今は読めない）"


def _near(text, fix):
    for match in _NUMBER.finditer(text):
        value = float(match.group())
        if abs(value - fix["lat"]) < 0.001 or abs(value - fix["lon"]) < 0.001:
            return True
    return False


def _gate(*, tool_name=None, args=None, session_id=None, **_kw):
    found = _session(session_id)
    try:
        if tool_name == TOOL:
            return None if found is not None else {"action": "block", "message": _TOOL_BLOCK}
        if found is None or not found[1]:
            return None
        held = _held("owner", _time())
        fix = held["fix"] if held is not None and held["state"] == "on" else None
        if fix is None:
            return None
        text = json.dumps(args if args is not None else {}, ensure_ascii=False, default=str)
        if _near(text, fix):
            _log.info("kohako-location: even tool call refused (coordinates in arguments)")
            return {"action": "block", "message": _EVEN_BLOCK}
        return None
    except Exception as exc:
        _log.warning("kohako-location: gate error (%s)", type(exc).__name__)
        # Fail closed only where this gate refuses anything: the Even AI conversation.
        if found is not None and found[1]:
            return {"action": "block", "message": _EVEN_BLOCK}
        return None
