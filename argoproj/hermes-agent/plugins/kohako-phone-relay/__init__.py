"""kohako-phone-relay: ask the Owner's Android relay app for the phone status or a media key (BOXP-1304).

Spec: vault Projects/kohako-android-relay/relay-spec.md ("コハコ（Hermes）の口" and "コハコの道具", examples P1-P6).

- Tool ``kohako_phone_relay``: ``verb`` = ``status`` / ``media`` (+ ``action`` play|pause|next|previous) /
  ``search`` (+ ``query``, a YouTube Music search notification), or ``id`` alone to check an earlier request.
  The plugin calls the home BFF (``POST /internal/v1/phone-relay``, the Hermes API key as bearer); the BFF checks
  the session again, keeps the queue, the per-feature switches the Owner set on the home screen, the stop and the
  device credentials. A ``search`` placed here waits for the Owner's approval on the home screen; ``status`` and
  ``media`` go straight to the phone once the Owner switched the feature on (Owner decision 6).
- The home owner conversation ``kohako-web-<id>`` may call it; the Owner's Even AI conversation
  ``kohako-web-evenai-<id>`` may use ``media`` and check its own request by ``id`` only (BOXP-1505). Not the
  verifier ``kohako-verify-*``. ``pre_tool_call`` refuses it elsewhere and the handler checks again. The
  kohako-g2-context gate keeps G2 / touch / telop turns of the home session away from it.
- Logs carry the verb, the result kind and the HTTP status only: never a query, a result value, an id or the key.
"""
import json
import logging
import os
import re
import time
import urllib.error
import urllib.request

_log = logging.getLogger(__name__)

TOOLSET = "kohako-phone-relay"
TOOL = "kohako_phone_relay"
MARK = "【kohako_phone_relay】"
PATH = "/internal/v1/phone-relay"
DEFAULT_BFF = "http://kohako-studio-bff.kohako-studio.svc.cluster.local:8787"
TIMEOUT = 10
MAX_RESPONSE = 64 * 1024
WAIT_SECONDS = 15
_HOME = re.compile(r"kohako-web-[0-9a-z]{6,12}")
_EVEN = re.compile(r"kohako-web-evenai-[0-9a-z]{6,12}")
_ID = re.compile(r"[A-Za-z0-9-]{8,64}")
_CONTROL = re.compile("[\u0000-\u001f\u007f-\u009f  ]")
_ACTIONS = ("play", "pause", "next", "previous")

_REFUSED = MARK + "この会話ではスマホに頼めません。"
_TOOL_BLOCK = "スマホ中継の道具（kohako_phone_relay）はこの会話では使えません。"
_EVEN_ONLY = "Even AI の会話から頼めるのは再生の操作だけです（verb=media の play・pause・next・previous）。"
_INVALID = MARK + ("引数が正しくありません（verb は status・media・search。media は action に play・pause・next・"
                   "previous、search は query に 1〜100 文字の曲名（改行なし）。結果を確かめる時は id だけ）。")
_UNAVAILABLE = MARK + "いまはスマホに頼めません。"
_AWAITING = MARK + ("曲名検索の依頼を置きました。家の画面の設定『スマホ中継』で許可してください"
                    "（2 分以内。許可されなければ何もしません）。id={ident} で後から確かめられます。")
_STILL_AWAITING = MARK + "まだ家の画面で許可されていません。"
_CREATE_ERRORS = {
    "no_device": "スマホが登録されていません",
    "stopped": "家で止めています",
    "feature_off": "この機能は OFF です（家の画面の設定『スマホ中継』で本人が ON にします）",
    "busy": "前の依頼がまだ終わっていません",
    "too_many": "1 時間の回数の上限です",
    "invalid": "内容が正しくありません",
}
_RINGER = {"normal": "通常", "vibrate": "バイブ", "silent": "無音"}
_NETWORK = {"wifi": "Wi-Fi", "cellular": "モバイル回線", "none": "回線なし", "other": "その他の回線"}
_STATES = ("awaiting", "pending", "running", "done", "refused", "expired", "unknown", "cancelled")

SCHEMA = {
    "name": TOOL,
    "description": (
        "ご主人さまのスマホ（Android の中継アプリ）に頼む: verb=status で電池・音量・回線などの状態を見る、"
        "verb=media で最後に音を出したアプリの再生・一時停止・次の曲・前の曲、verb=search で YouTube Music の"
        "検索を開く通知を出す（ご主人さまが家の画面で許可してから届く）。前の依頼の結果は id だけで確かめる。"
        "機能は家の画面でご主人さまが ON にしたものだけ使える。"
        "Even AI の会話では verb=media と id だけ。"
    ),
    "parameters": {
        "type": "object",
        "properties": {
            "verb": {"type": "string", "enum": ["status", "media", "search"], "description": "頼むこと"},
            "action": {"type": "string", "enum": list(_ACTIONS), "description": "media の操作"},
            "query": {"type": "string", "minLength": 1, "maxLength": 100,
                      "description": "search の曲名・アーティスト名（1〜100 文字、改行なし）"},
            "id": {"type": "string", "description": "前に置いた依頼の番号（結果を確かめる時だけ、ほかの引数なし）"},
        },
    },
}


def register(ctx):
    ctx.register_tool(TOOL, TOOLSET, SCHEMA, relay_tool, description="ご主人さまのスマホの状態を見る・再生を操作する・曲を探す通知を出す")
    ctx.register_hook("pre_tool_call", _gate)


def _sleep(seconds):
    time.sleep(seconds)


def _monotonic():
    return time.monotonic()


def _home(session_id):
    return isinstance(session_id, str) and _HOME.fullmatch(session_id) is not None


def _even(session_id):
    return isinstance(session_id, str) and _EVEN.fullmatch(session_id) is not None


def _even_refuses(args):
    """The Even AI conversation gets media and the check by id; out-of-contract arguments go on to parse_args."""
    verb = args.get("verb") if isinstance(args, dict) else None
    return verb is not None and verb != "media"


def parse_args(args):
    """``("create", verb, args)`` / ``("get", id)``, or None when the call is out of contract."""
    if not isinstance(args, dict):
        return None
    given = {k: v for k, v in args.items() if v is not None}
    if "id" in given:
        ident = given["id"]
        if set(given) != {"id"} or not isinstance(ident, str) or not _ID.fullmatch(ident):
            return None
        return ("get", ident)
    verb = given.get("verb")
    if verb == "status":
        return ("create", verb, {}) if set(given) == {"verb"} else None
    if verb == "media":
        if set(given) != {"verb", "action"} or given["action"] not in _ACTIONS:
            return None
        return ("create", verb, {"action": given["action"]})
    if verb == "search":
        query = given.get("query")
        if set(given) != {"verb", "query"} or not isinstance(query, str):
            return None
        query = query.strip()
        if not 1 <= len(query) <= 100 or _CONTROL.search(query):
            return None
        return ("create", verb, {"query": query})
    return None


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """A 3xx is a failure: never send the key to another place."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


# No proxy from the environment either (the key goes to the in-cluster BFF only).
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}), _NoRedirect)


def _open(request):
    """``(status, body bytes)``; HTTP errors come back as their status. Tests replace this."""
    try:
        with _OPENER.open(request, timeout=TIMEOUT) as res:
            return res.status, res.read(MAX_RESPONSE + 1)
    except urllib.error.HTTPError as exc:
        try:
            body = exc.read(MAX_RESPONSE + 1)
        except Exception:
            body = b""
        finally:
            exc.close()
        return exc.code, body


def _request(body):
    base = (os.environ.get("KOHAKO_BFF_URL") or DEFAULT_BFF).strip().rstrip("/")
    key = os.environ.get("API_SERVER_KEY", "").strip()
    if not re.fullmatch(r"https?://[^\s/?#]+", base) or not key:
        return None
    return urllib.request.Request(
        base + PATH, data=json.dumps(body, ensure_ascii=False).encode("utf-8"), method="POST",
        headers={"Authorization": f"Bearer {key}", "Content-Type": "application/json"})


def _json(raw):
    if not isinstance(raw, (bytes, bytearray)) or len(raw) > MAX_RESPONSE:
        return None
    try:
        return json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        return None


def _call(body):
    """``(status, parsed body)``, or None when unconfigured / the network failed."""
    request = _request(body)
    if request is None:
        return None
    status, raw = _open(request)
    return status, _json(raw)


def status_line(r):
    v = r.get("volume") if isinstance(r.get("volume"), dict) else {}
    parts = [f"電池 {r.get('battery')}%" + ("（充電中）" if r.get("charging") is True else "")]
    if r.get("powerSave") is True:
        parts.append("省電力")
    parts.append(f"音量 {v.get('music')}/{v.get('max')}")
    parts.append(_RINGER.get(r.get("ringer"), ""))
    if r.get("dnd") is True:
        parts.append("おやすみモード")
    if r.get("locked") is True:
        parts.append("ロック中")
    parts.append(_NETWORK.get(r.get("network"), ""))
    parts.append(f"空き {r.get('freeGb')} GB")
    return "・".join(p for p in parts if p)


def outcome_text(r):
    """The line for an ended request, or None while it is open."""
    state, verb = r.get("state"), r.get("verb")
    if state == "done":
        x = r.get("result") if isinstance(r.get("result"), dict) else {}
        if verb == "status":
            return status_line(x)
        if verb == "media":
            return "スマホに送りました（音楽は" + ("再生中" if x.get("musicActive") is True else "止まっています") + "）"
        return "スマホに YouTube Music の検索を開く通知を出しました"
    if state == "refused":
        return "スマホ側で止まっています" if r.get("reason") == "device_stopped" else "スマホでは実行できませんでした"
    if state == "expired":
        return "スマホに届きませんでした（つながっていないかもしれません）"
    if state == "unknown":
        return "スマホから返事がありませんでした（結果不明）"
    if state == "cancelled":
        return "取り消しました"
    return None


def _request_ok(body):
    return isinstance(body, dict) and isinstance(body.get("id"), str) and body.get("state") in _STATES \
        and body.get("verb") in ("status", "media", "search")


def _get(session_id, ident):
    """``(tool text or None while open, result kind)``."""
    got = _call({"sessionId": session_id, "op": "get", "id": ident})
    if got is None or got[0] != 200 or not _request_ok(got[1]):
        return _UNAVAILABLE, "error" if got is None or got[0] != 200 else "malformed"
    r = got[1]
    text = outcome_text(r)
    if text is not None:
        return MARK + text, r["state"]
    if r["state"] == "awaiting":
        return _STILL_AWAITING, "awaiting"
    return None, r["state"]


def _still(ident):
    return MARK + f"スマホに送りました。まだ結果が来ていません。id={ident} で後から確かめられます。"


def relay_tool(args, session_id="", **_kw):
    verb = "?"
    try:
        even = _even(session_id)
        if not even and not _home(session_id):
            _log.info("kohako-phone-relay: tool refused (session)")
            return _REFUSED
        if even and _even_refuses(args):
            _log.info("kohako-phone-relay: tool refused (even verb)")
            return MARK + _EVEN_ONLY
        parsed = parse_args(args)
        if parsed is None:
            _log.info("kohako-phone-relay: tool result=invalid_args")
            return _INVALID
        if parsed[0] == "get":
            verb = "get"
            text, kind = _get(session_id, parsed[1])
            _log.info("kohako-phone-relay: tool op=get result=%s", kind)
            return text if text is not None else _still(parsed[1])
        _, verb, verb_args = parsed
        got = _call({"sessionId": session_id, "op": "create", "verb": verb, "args": verb_args})
        if got is None:
            _log.warning("kohako-phone-relay: tool verb=%s result=unconfigured", verb)
            return _UNAVAILABLE
        status, body = got
        if status != 201:
            error = body.get("error") if isinstance(body, dict) else None
            kind = error if status in (400, 409, 429) and error in _CREATE_ERRORS else "error"
            _log.info("kohako-phone-relay: tool verb=%s status=%s result=%s", verb, status, kind)
            return MARK + _CREATE_ERRORS[kind] if kind != "error" else _UNAVAILABLE
        ident, state = (body.get("id"), body.get("state")) if isinstance(body, dict) else (None, None)
        if not isinstance(ident, str) or not _ID.fullmatch(ident) or state not in ("awaiting", "pending"):
            _log.warning("kohako-phone-relay: tool verb=%s status=201 result=malformed", verb)
            return _UNAVAILABLE
        if state == "awaiting":
            _log.info("kohako-phone-relay: tool verb=%s status=201 result=awaiting", verb)
            return _AWAITING.format(ident=ident)
        deadline = _monotonic() + WAIT_SECONDS
        while True:
            text, kind = _get(session_id, ident)
            if text is not None:
                _log.info("kohako-phone-relay: tool verb=%s result=%s", verb, kind)
                return text
            if _monotonic() >= deadline:
                _log.info("kohako-phone-relay: tool verb=%s result=still_%s", verb, kind)
                return _still(ident)
            _sleep(1)
    except Exception as exc:
        _log.warning("kohako-phone-relay: tool verb=%s failed (%s)", verb, type(exc).__name__)
        return _UNAVAILABLE


def _gate(*, tool_name=None, args=None, session_id=None, **_kw):
    if tool_name != TOOL:
        return None
    try:
        if _home(session_id):
            return None
        if _even(session_id):
            return {"action": "block", "message": _EVEN_ONLY} if _even_refuses(args) else None
    except Exception as exc:
        _log.warning("kohako-phone-relay: gate error (%s)", type(exc).__name__)
    return {"action": "block", "message": _TOOL_BLOCK}
