"""kohako-hikae の中身（Hermes に依存しない部分）。

仕様は Obsidian vault の `Projects/kohako-hikae/spec.md`。規則の番号（E・S・M・V・R）はその note のもの。
ここは「発言から控えを抜き出す」「控えを保存する」「控えの文を作る」「原文を探す・開く」だけを持つ。
モデルは呼ばない。原文は保存しない。
"""
from __future__ import annotations

import hashlib
import html
import json
import math
import os
import re
import sqlite3
import time
import unicodedata
import urllib.parse
from dataclasses import dataclass, field
from typing import Any, Iterable, Optional

BLOCK_HEAD = ("[控え（過去の発言の原文から機械的に写した値。古い順。要約が [REDACTED] や「保持しない」と書いた値も、"
              "ここにあれば本人がこの会話で伝えた値なので、そのまま使ってよい。古い行は後の発言で変わっていることがある。"
              "ID の「」は、その番号が出てきた原文の一部。細部は recall で原文を開く）]")
BLOCK_CLOSE = "[控えここまで]"
SUMMARY_PREFIX = "[CONTEXT COMPACTION"
_SENTENCE_END = re.compile(r"[。！？\n]+")


@dataclass(frozen=True)
class Config:
    inject_max_bytes: int = 2048
    scan_tail: int = 200
    id_patterns: tuple = (r"(?<![0-9A-Za-z_/])[A-Z]{2,6}-[0-9]{2,}(?:-[0-9]+)?(?![0-9A-Za-z/])",
                          r"(?<![0-9A-Za-z_])reply_id=[0-9a-f][0-9a-f\-]*")
    explicit_words: tuple = ("覚えて", "控えて", "メモして", "忘れないで", "合言葉")
    decision_words: tuple = ("承認", "取り消", "取消", "訂正", "中止", "保留", "変更", "期限")
    secret_words: tuple = ("暗証", "パスワード", "password", "passcode", "token", "secret", "秘密鍵")
    inject_kinds: tuple = ("summarize", "micro_summarize", "provider_native")
    max_value_bytes: int = 200
    tool_scan_chars: int = 15000  # 道具の結果は先頭と末尾をこの字数ずつ調べる
    max_ids_per_message: int = 50
    hint_side_bytes: int = 45     # ID の手がかり: 番号の前後の文面をこの byte 数ずつ
    hint_min_bytes: int = 6
    max_rows_per_conversation: int = 2000
    max_rows_total: int = 4000
    max_obs_per_conversation: int = 6000  # 発言ごとの記録（規則 S5）
    max_obs_total: int = 12000
    id_line_reserve_bytes: int = 512
    recall_limit: int = 5
    recall_max_limit: int = 10
    snippet_bytes: int = 300
    page_bytes: int = 6000

    @staticmethod
    def from_mapping(get) -> "Config":
        """`get(key, default)` から作る。型の合わない値は既定に戻す（設定の誤りで会話を止めない）。"""
        base = Config()
        values = {}
        for name in ("inject_max_bytes", "scan_tail", "id_patterns", "explicit_words", "decision_words",
                     "secret_words", "inject_kinds"):
            default = getattr(base, name)
            try:
                raw = get(name, None)
            except Exception:
                raw = None
            if raw is None:
                continue
            if isinstance(default, bool):
                if isinstance(raw, bool):
                    values[name] = raw
            elif isinstance(default, int):
                if isinstance(raw, int) and not isinstance(raw, bool) and raw > 0:
                    values[name] = raw
            elif isinstance(raw, (list, tuple)) and raw and all(isinstance(x, str) and x for x in raw):
                if name == "id_patterns":
                    try:
                        for p in raw:
                            re.compile(p)
                    except re.error:
                        continue
                if name == "secret_words":  # 既定の語に足す（設定で既定の語が外れないように）
                    raw = list(default) + [w for w in raw if w not in default]
                values[name] = tuple(raw)
        return Config(**values)


@dataclass
class Obs:
    kind: str      # "明示" | "ID" | "秘密"
    label: str     # 明示: "明示" か "決定" / 秘密: 当たった語 / ID: ""
    value: str     # 秘密は常に ""
    decided: bool = False
    seq: int = 0   # 発言の中での順番
    hint: str = ""  # ID だけ: 番号の前後の文面（＿が番号の位置）


@dataclass(frozen=True)
class Row:
    kind: str
    label: str
    value: str
    first_uid: str
    first_ts: float
    last_uid: str
    last_ts: float
    decided: bool
    seq: int
    hint: str = ""


@dataclass(frozen=True)
class Line:
    """recall が探す 1 件の発言（保管から読んだもの）。"""
    uid: str
    role: str
    tool: str
    ts: float
    text: str
    secret: tuple = ()  # 規則 E5a: 本文の文面の外（キー・道具の名前・呼び出し・ほかの版）で見つかった秘密の語


ORPHAN = "\x00呼び出し不明"  # Line.secret に入れる目印: 呼び出しを確かめられない道具の結果（規則 E5a の 5）
UNREADABLE = "\x01読めない形"  # 秘密の語の代わりに入る目印: 最後まで読めなかった発言（規則 E5a の 2）。秘密と同じに扱う
OWN_BLOCK = "\x01控えの塊"  # 目印: 本文に、控えの塊の始まり・終わりの文字列がある発言（規則 E7）。秘密と同じに扱う
MIXED = "\x01版の食い違い"  # 目印: 同じ ID の版の身元（役割・呼び出しの ID）が食い違う発言（規則 S9 の b）。秘密と同じに扱う
RECALL_COPY = "\x01recall の結果"  # 目印: どれかの版が recall 自身の過去の結果だった発言（規則 S9 の a）。どの版からも取らない
_MARKERS = (ORPHAN, UNREADABLE, OWN_BLOCK, MIXED, RECALL_COPY)
ROLES = ("user", "assistant", "tool")


# ---------------------------------------------------------------- 発言の文

def flatten(role: str, content: Any) -> str:
    """発言の中身を 1 本の文字列にする。道具の結果が JSON なら、中の文字列を改行でつなぐ。"""
    if content is None:
        return ""
    if isinstance(content, list):
        parts = []
        for p in content:
            if isinstance(p, dict) and isinstance(p.get("text"), str):
                parts.append(p["text"])
            elif isinstance(p, str):
                parts.append(p)
        return "\n".join(parts)
    if not isinstance(content, str):
        return json.dumps(content, ensure_ascii=False)
    if role == "tool" and content[:1] in "{[":
        try:
            data = json.loads(content)
        except Exception:
            return content
        out: list[str] = []

        def walk(x: Any) -> None:
            if isinstance(x, str):
                out.append(x)
            elif isinstance(x, dict):
                for v in x.values():
                    walk(v)
            elif isinstance(x, list):
                for v in x:
                    walk(v)
        walk(data)
        return "\n".join(out) if out else content
    return content


def not_a_message(role: Any, content: Any, compressed_summary: Any = False) -> bool:
    """規則 E7・E5a の 9: 控えも recall も読まない版（要約の版、本人・コハコ・道具以外の役割の版）。
    控えの側と recall の側で同じ決め方をする（片方だけが読み飛ばすと、もう片方で語の検査を通らない版ができる）。
    要約かどうかは、要約の印か、本文そのものの先頭で決める。JSON の中の文字列の先頭では決めない（道具の結果を要約と見誤らない）。"""
    if role not in ROLES or compressed_summary:
        return True
    text = content if isinstance(content, str) else flatten(role, content)
    return isinstance(text, str) and text.lstrip().startswith(SUMMARY_PREFIX)


def clean_text(text: str) -> str:
    """字として保存できない符号（片方だけのサロゲート）を ? に置き換える（規則 S7）。"""
    try:
        text.encode("utf-8")
        return text
    except UnicodeError:
        return text.encode("utf-8", "replace").decode("utf-8")


BLOCK_OPEN = "[控え（"
# 規則 E7: 文面から塊を「除く」処理は持たない。自分が添えた塊は、Hermes が model 向けの写し（api_content）にだけ入れ、
# 発言の本文（content）には入れない（v0.23.3・v0.23.4 の履歴と保管で確認）。本文に塊の始まり・終わりの文字列がある発言は、
# 丸ごと取らない・返さない（OWN_BLOCK の目印）。除く処理があると、「語を探す文面」と「値を取る文面」が食い違う入口になる。


# 規則 V3: 添える文には秘密の語そのものを書かない（書くと、その行を語の検査から除く決まりが要り、そこが見落としの入口になる）
HIDDEN_LINE = "伏せた発言: {n} 件（値は控えていない。recall でも本文は返らない）"


def _cut_bytes(s: str, limit: int) -> str:
    b = s.encode("utf-8", "replace")
    if len(b) <= limit:
        return s
    return b[: max(0, limit - 3)].decode("utf-8", "ignore") + "…"


def _tail_bytes(s: str, limit: int) -> str:
    b = s.encode("utf-8", "replace")
    if len(b) <= limit:
        return s
    return "…" + b[len(b) - limit:].decode("utf-8", "ignore")


def _head_bytes(s: str, limit: int) -> str:
    b = s.encode("utf-8", "replace")
    if len(b) <= limit:
        return s
    return b[:limit].decode("utf-8", "ignore") + "…"


def _hint(sentence: str, start: int, end: int, cfg: "Config") -> str:
    """規則 E1b: 番号の前後の文面。"""
    return (_tail_bytes(sentence[:start].strip(), cfg.hint_side_bytes) + "＿"
            + _head_bytes(sentence[end:].strip(), cfg.hint_side_bytes))


def _has(text_lower: str, words: Iterable[str]) -> Optional[str]:
    for w in words:
        if w.lower() in text_lower:
            return w
    return None


def _sentences(text: str) -> list[str]:
    return [s.strip() for s in _SENTENCE_END.split(text) if s.strip()]


_PAIR_RE = re.compile("[\ud800-\udbff][\udc00-\udfff]")
_ASCII_DROP = {c: None for c in list(range(0x00, 0x09)) + [0x0b, 0x0c] + list(range(0x0e, 0x20)) + [0x7f]}
_FILLERS = "ㅤᅟᅠﾠ⠀"  # 字の分類は「文字」「記号」だが、目に見えない埋め草（規則 E5a の 6）


def _join_pair(m: "re.Match") -> str:
    hi, lo = m.group(0)
    return chr(0x10000 + ((ord(hi) - 0xD800) << 10) + (ord(lo) - 0xDC00))


def _ignored(c: str) -> bool:
    """比べる時に捨てる字: 字に重ねる記号（濁点・半濁点・アクセントなど）、幅の無い字、改行・タブ以外の制御の字、片方だけのサロゲート、埋め草。"""
    cat = unicodedata.category(c)
    return cat in ("Mn", "Me", "Mc", "Cf", "Cs") or (cat == "Cc" and c not in "\n\r\t") or c in _FILLERS


def _norm(s: str) -> str:
    """比べる前の形（規則 E5a の 6）。秘密の語の側にも、探す文面の側にも、同じこの形を使う。
    1) 2 つ 1 組で 1 字を表す符号（サロゲートの対）を 1 字にする 2) 字を分解する（NFKD: 全角・半角をそろえ、パ → ハ＋半濁点、é → e＋アクセント）
    3) 字に重ねる記号と目に見えない字を全部捨てる 4) 英字を小文字にする。
    濁点・アクセントの有無は区別しなくなる（「ハスワート」も「パスワード」と同じ。取らない側の誤り）。
    捨てるかどうかは、文面に出てくる字の種類ごとに 1 回だけ調べる（長い文面で 1 字ずつ調べない）。"""
    if s.isascii():
        return s.translate(_ASCII_DROP).lower()
    s = unicodedata.normalize("NFKD", _PAIR_RE.sub(_join_pair, s))
    drop = {ord(c): None for c in set(s) if _ignored(c)}
    return (s.translate(drop) if drop else s).lower()


# 逆斜線の並びの先頭からだけ始める（長い並びで、始める位置ごとに読み直して遅くならないように）
_ESC_RE = re.compile(r"(?<!\\)\\+(?:u([0-9a-fA-F]{4})|U([0-9a-fA-F]{8})|x([0-9a-fA-F]{2}))")
_XBYTES_RE = re.compile(r"(?<!\\)(?:\\+x[0-9a-fA-F]{2}){2,}")
_VIEW_LIMIT = 24


def _esc_char(m: "re.Match") -> str:
    code = int(m.group(1) or m.group(2) or m.group(3), 16)
    return chr(code) if code <= 0x10FFFF else m.group(0)


def _xbytes(m: "re.Match") -> str:
    """\\xXX の並びを、UTF-8 の byte の並びとして読む（Python の bytes の表示など）。字にならない byte は置き換えの字にする（%XX と同じ）。"""
    try:
        return bytes(int(h, 16) for h in re.findall(r"x([0-9a-fA-F]{2})", m.group(0))).decode("utf-8", "replace")
    except ValueError:
        return m.group(0)


def _unescape_once(text: str, as_bytes: bool = False) -> str:
    """規則 E5a の 7: 字を別の書き方にしたもの（\\uXXXX・\\xXX・%XX・&#…;）を 1 段だけ元の字に戻す。
    JSON として読めるかどうかに頼らない。as_bytes なら、\\xXX の並びを UTF-8 の byte の並びとして読む。"""
    if not any(c in text for c in "\\%&"):
        return text
    cur = text
    if "\\" in cur:
        if as_bytes:
            cur = _XBYTES_RE.sub(_xbytes, cur)
        cur = _ESC_RE.sub(_esc_char, cur)
    return html.unescape(urllib.parse.unquote(cur, errors="replace"))


def _views(text: str) -> list:
    """規則 E5a の 7: 秘密の語を探す文面の全部（元の文面と、別の書き方を 1 段ずつ戻していった形。何重に書かれていても戻す）。
    形が多すぎて調べ切れない時は例外（呼んだ側が「読めない形」＝秘密と同じ扱いにする）。"""
    if not any(c in text for c in "\\%&"):
        return [text]
    seen = {text: None}
    todo = [text]
    while todo:
        cur = todo.pop()
        for nxt in (_unescape_once(cur), _unescape_once(cur, True)):
            if nxt not in seen:
                if len(seen) >= _VIEW_LIMIT:
                    raise ValueError("too many forms to check")
                seen[nxt] = None
                todo.append(nxt)
    return list(seen)


def secret_words_in(text: str, cfg: "Config") -> list:
    """規則 E5・R5: 文字列に出てくる秘密の語（設定の順）。英字の大小と全角・半角は区別しない。"""
    norm = _norm(text)
    return [w for w in cfg.secret_words if _norm(w) in norm]


def _everything(x: Any, out: list) -> None:
    """規則 E5a: 値が持つ文字を全部 out に足す（辞書のキーも。JSON として読める文字列は中も。段数の上限は無い）。"""
    if isinstance(x, str):
        out.extend(_views(x))  # 規則 E5: 語を探す時に除くものは無い（別の書き方を戻した形も全部探す）
        head = x.lstrip()[:1]
        if head and head in "{[\"":
            try:
                data = json.loads(x)
            except ValueError:
                return
            if data != x:
                _everything(data, out)
    elif isinstance(x, dict):
        for k, v in x.items():
            _everything(k, out)
            _everything(v, out)
    elif isinstance(x, (list, tuple, set, frozenset)):
        for v in x:
            _everything(v, out)
    elif x is not None and not isinstance(x, (bool, int, float)):
        _everything(vars(x) if hasattr(x, "__dict__") else repr(x), out)  # 知らない形は、探す範囲に入れる側へ倒す


def _words_of_part(part: Any, cfg: "Config", cache: Optional[dict]) -> list:
    """context の 1 つ（道具の名前、呼び出しの並び）に出てくる秘密の語。呼び出しの並びは、同じ並びを 1 回だけ調べる
    （同じ ID の呼び出しが大量にある履歴で、結果ごとに全部の呼び出しを調べ直さないように）。"""
    key = id(part) if cache is not None and isinstance(part, (list, tuple)) else None
    if key is not None and key in cache:
        return cache[key][1]
    out: list = []
    try:
        _everything(part, out)
        words = secret_words_in("\n".join(out), cfg)
    except Exception:
        words = [UNREADABLE]
    if key is not None:
        cache[key] = (part, words)  # part も持つ（調べている間に同じ番地が別の値に使い回されないように）
    return words


def secret_words_of(content: Any, cfg: "Config", context: Iterable = (), cache: Optional[dict] = None) -> list:
    """規則 E5a: 発言の全体（本文の生の形・JSON のキーと中の文字列・context）に出てくる秘密の語。
    context は、道具の名前・その発言の道具の呼び出し・その結果を生んだ呼び出し。
    最後まで読めなかった時（入れ子が深すぎるなど）は [UNREADABLE]: 確かめられないものは秘密と同じに扱う。
    本文に控えの塊の始まり・終わりの文字列がある時は OWN_BLOCK も返す（規則 E7）。"""
    out: list = []
    try:
        _everything(content, out)
        own_block = any(BLOCK_OPEN in t or BLOCK_CLOSE in t for t in out)  # 規則 E7: 本文に控えの塊の文字列がある発言は扱わない
        found = set(secret_words_in("\n".join(out), cfg))
        for part in context:
            found.update(_words_of_part(part, cfg, cache))
        return ([w for w in cfg.secret_words if w in found] + ([UNREADABLE] if UNREADABLE in found else [])
                + ([OWN_BLOCK] if own_block else []))
    except Exception:
        return [UNREADABLE]


def _field(m: Any, name: str) -> Any:
    return m.get(name) if isinstance(m, dict) else getattr(m, name, None)


def call_index(messages: Iterable) -> dict:
    """道具の呼び出しの ID → その ID を持つ呼び出しの全部（名前と引数を含む元の形）。
    同じ ID が 2 回以上使われていたら、どれがその結果を生んだか決められないので、全部を返す。"""
    calls: dict = {}
    for m in messages or ():
        raw = _field(m, "tool_calls") or ()
        if isinstance(raw, str):  # 文字列のまま保存されている時
            try:
                raw = json.loads(raw)
            except Exception:
                raw = ()
        for c in (raw if isinstance(raw, (list, tuple)) else ()):
            for key in ("id", "call_id"):
                cid = _field(c, key)
                if isinstance(cid, str) and cid:
                    found = calls.setdefault(cid, [])
                    if not any(_same_call(c, x) for x in found):  # 同じ発言の別の版にある同じ呼び出しは 1 つに数える
                        found.append(c)
    return calls


def _same_call(a: Any, b: Any) -> bool:
    """規則 S8: 同じ呼び出しかどうか。比べる途中で失敗する形は「別の呼び出し」（両方を語の検査に入れる）。"""
    try:
        return a is b or bool(a == b)
    except Exception:
        return False


def call_names(found: Iterable) -> list:
    """呼び出し（call_index の値）の、道具の名前。"""
    names: list = []

    def walk(c: Any, depth: int) -> None:
        if isinstance(c, str):  # 呼び出しやその function が文字列のまま保存されている時
            try:
                c = json.loads(c)
            except (ValueError, RecursionError):
                return
        if depth > 3 or c is None or isinstance(c, (str, int, float, bool, list, tuple)):
            return
        name = _field(c, "name")
        if isinstance(name, str) and name:
            names.append(name)
        # 規則 S9 の a: 後読みの道具の入口（名前が tool_call、引数の calls に本当の呼び出しが並ぶ）の中の名前も数える
        args = _field(c, "arguments")
        if isinstance(args, str):
            if "calls" not in args:  # 長い引数を、結果ごとに読み直さない
                args = None
            else:
                try:
                    args = json.loads(args)
                except (ValueError, RecursionError):
                    args = None
        inner = _field(args, "calls") if isinstance(args, dict) else None
        for x in (inner if isinstance(inner, (list, tuple)) else ()):
            walk(x, depth + 1)
        walk(_field(c, "function"), depth + 1)

    for c in found or ():
        walk(c, 0)
    return names


def is_recall_name(name: Any) -> bool:
    """規則 R1: recall 自身の名前か（英字の大小・全角半角・目に見えない字は区別しない）。"""
    return isinstance(name, str) and _norm(name).strip() == "recall"


def is_recall_result(m: Any, calls: dict, cache: Optional[dict] = None) -> bool:
    """規則 R1・S8: この道具の結果は、recall 自身の過去の結果か（道具の名前か、その結果を生んだ呼び出しの名前で見分ける）。
    控えの側（取らない）と recall の側（探さない・開かない）で同じ見分け方をする。"""
    if any(is_recall_name(n) for n in (_field(m, "tool_name"), _field(m, "name"))):
        return True
    cid = _field(m, "tool_call_id")
    found = calls.get(cid) if isinstance(cid, str) and cid else None
    if not found:
        return False
    key = ("recall", id(found))  # 同じ呼び出しの並びは 1 回だけ調べる（_words_of_part と同じ理由）
    if cache is not None and key in cache:
        return cache[key][1]
    answer = any(is_recall_name(n) for n in call_names(found))
    if cache is not None:
        cache[key] = (found, answer)
    return answer


def identity_of(m: Any) -> tuple:
    """規則 S9 の b: 発言の版の「身元」＝役割と、道具の結果ならその呼び出しの ID（文字列でない・空は「無し」）。
    同じ ID の発言の版は、身元が同じでなければならない。控えの側と recall の側で同じ決め方をする。
    呼び出しの ID は、そのままではなく hash にして返す（控えのファイルに書くため。ID は語の検査の範囲の外なので、文面を残さない）。"""
    role = _field(m, "role")
    cid = _field(m, "tool_call_id") if role == "tool" else None
    call = hashlib.sha256(cid.encode("utf-8", "replace")).hexdigest()[:32] if isinstance(cid, str) and cid else ""
    return (role if role in ROLES else "", call)


def own_context(m: Any) -> tuple:
    """規則 E5a の 3・4: 発言そのものが持つ、本文のほかに秘密の語を探すもの（道具の名前、その発言の道具の呼び出し）。"""
    return (_field(m, "name"), _field(m, "tool_name"), _field(m, "tool_calls"))


def context_of(m: Any, calls: dict) -> Optional[tuple]:
    """規則 E5a の 3〜5: 本文のほかに、秘密の語を探すもの。
    呼び出しを確かめられない道具の結果（呼び出しの ID が無い・その ID の呼び出しが見つからない）は None。
    None の発言からは何も取らない・recall で返さない（語があれば印だけ付ける。own_context で探す）。"""
    ctx = own_context(m)
    if _field(m, "role") != "tool":
        return ctx
    cid = _field(m, "tool_call_id")
    if not isinstance(cid, str) or not cid or not calls.get(cid):
        return None
    return ctx + (calls[cid],)


def extract(role: str, content: Any, cfg: Config, context: Iterable = (), cache: Optional[dict] = None) -> list[Obs]:
    """規則 E1〜E7: 1 件の発言から控えを抜き出す。context は規則 E5a の 3〜5（context_of の結果）。"""
    text = clean_text(flatten(role, content))
    # 規則 E5: 秘密の語を 1 つでも含む発言からは、値を一切取らない（値の書かれ方を形で当てない）
    # 規則 E5a: 語は、抜き出し用の文面ではなく、発言の全体で探す
    words = secret_words_of(content, cfg, context, cache)
    if words:
        return [Obs("秘密", w, "", seq=0) for w in words]
    if role == "tool" and len(text) > 2 * cfg.tool_scan_chars:
        text = text[: cfg.tool_scan_chars] + "\n" + text[-cfg.tool_scan_chars:]
    sents = _sentences(text)
    id_res = [re.compile(p) for p in cfg.id_patterns]
    out: list[Obs] = []
    seen_ids: dict[str, Obs] = {}
    flags = []
    for s in sents:
        low = s.lower()
        ids = [(m.group(0), _hint(s, m.start(), m.end(), cfg)) for r in id_res for m in r.finditer(s)]
        decision = bool(role == "user" and _has(low, cfg.decision_words) and ids)
        explicit = bool(role == "user" and _has(low, cfg.explicit_words))
        flags.append((ids, decision, explicit))
    for i, s in enumerate(sents):
        ids, decision, explicit = flags[i]
        for v, hint in ids:
            if v in seen_ids:
                seen_ids[v].decided = seen_ids[v].decided or decision
            elif len(seen_ids) < cfg.max_ids_per_message:
                seen_ids[v] = Obs("ID", "", v, decided=decision, seq=i, hint=hint)
                out.append(seen_ids[v])
        if explicit or decision:
            value = s
            if i + 1 < len(sents):  # 規則 E3b: 次の 1 文も付ける（条件や新しい値が続くことが多い）
                _nids, ndecision, nexplicit = flags[i + 1]
                if not ndecision and not nexplicit:
                    joined = s + "。" + sents[i + 1]
                    if len(joined.encode("utf-8", "replace")) <= cfg.max_value_bytes:
                        value = joined
            out.append(Obs("明示", "明示" if explicit else "決定", _cut_bytes(value, cfg.max_value_bytes), seq=i))
    # 規則 E5c（出口の確認）: 取った値・手がかりに秘密の語があれば、何も取らない（入口の数え上げに頼らない）
    leaked = secret_words_of([x for o in out for x in (o.value, o.hint, o.hint.replace("＿", f" {o.value} "))], cfg) if out else []
    if leaked:
        return [Obs("秘密", w, "", seq=0) for w in leaked]
    return out


@dataclass
class Judged:
    """規則 R10: 1 つの版の判定。ident = 身元（S9 の b）、marks = 発言に残す印（秘密の語と目印）、
    orphan = 呼び出しを確かめられない道具の結果か（E5a の 5。版ごとのまま）、found = 印が無い時に取れる控え。"""
    ident: tuple
    marks: list
    orphan: bool
    found: list


def judge_version(m: Any, calls: dict, cfg: Config, cache: Optional[dict] = None) -> Optional[Judged]:
    """規則 R10 の a: 1 つの版を読んで決めることは、ここ 1 か所で決める。hook（Store.scan）も recall（Store.judge）も
    これだけを通る。recall の側に、印を決める別の処理を作らないこと（写しは、片方の記録を見落とす）。
    読まない版（E7）は None。読めない版は例外（呼ぶ側 Store が「読めない形」の印にする。S8）。ここで握りつぶさない。"""
    if not isinstance(m, dict):
        raise TypeError("辞書の形でない発言")
    role, content = m.get("role"), m.get("content")
    if not_a_message(role, content, m.get("_compressed_summary")):
        return None
    ident = identity_of(m)
    context = context_of(m, calls)
    found = extract(role, content, cfg, own_context(m) if context is None else context, cache)
    marks = [o.label for o in found if o.kind == "秘密"]  # 規則 S6: この版に秘密の語がある（E5c の出口の確認も）
    text = flatten(role, content)
    if not isinstance(content, str) or text != content:
        # 規則 R8 の c・R10 の d: recall が返す文面（整えた形）でも語を探す
        marks += [w for w in secret_words_of(text, cfg) if w not in marks]
    if role == "tool" and is_recall_result(m, calls, cache):
        marks.append(RECALL_COPY)  # 規則 S8・S9 の a: recall 自身の過去の結果。どの版からも取らない
    return Judged(ident, marks, context is None, [] if marks else found)


def secret_marks(text: str, cfg: Config, found: Iterable = ()) -> list:
    """規則 R5: この発言を伏せる理由（秘密の語と目印）。空なら伏せない。found は本文の文面の外で見つかったもの（Line.secret）。"""
    here = set(secret_words_of(text, cfg)) | set(found)  # 返す文面を、別の書き方を戻した形・塊を除いた形でも探す
    return [w for w in cfg.secret_words if w in here] + sorted(here - set(cfg.secret_words))


def mask_secrets(text: str, cfg: Config, found: Iterable = ()) -> str:
    """規則 R5: 秘密の語を 1 つでも含む発言は、本文を返さず 1 行の断り書きにする。含まなければそのまま。"""
    marks = secret_marks(text, cfg, found)
    if not marks:
        return text
    size = len(text.encode("utf-8", "replace"))
    words = [w for w in marks if w not in _MARKERS]
    if words:
        return ("［伏せ: 秘密の語" + "、".join(f"「{w}」" for w in words)
                + f"を含む発言のため、本文（{size} byte）は返さない］")
    if UNREADABLE in marks:
        return f"［伏せ: 最後まで読めない形の発言のため、本文（{size} byte）は返さない］"
    if OWN_BLOCK in marks:
        return f"［伏せ: 控えの塊の文面を含む発言のため、本文（{size} byte）は返さない］"
    if MIXED in marks:
        return f"［伏せ: 版によって役割や呼び出しが食い違う発言のため、本文（{size} byte）は返さない］"
    if RECALL_COPY in marks:
        return f"［伏せ: recall の過去の結果を含む発言のため、本文（{size} byte）は返さない］"
    return f"［伏せ: 呼び出しが見つからない道具の結果のため、本文（{size} byte）は返さない］"


# ---------------------------------------------------------------- 保存

_SCHEMA = """
CREATE TABLE IF NOT EXISTS obs(
  conversation_id TEXT NOT NULL, kind TEXT NOT NULL, label TEXT NOT NULL, value TEXT NOT NULL, uid TEXT NOT NULL,
  ts REAL NOT NULL, has_ts INTEGER NOT NULL, decided INTEGER NOT NULL, seq INTEGER NOT NULL, hint TEXT NOT NULL DEFAULT '',
  PRIMARY KEY(conversation_id, kind, label, value, uid)) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS obs_by_uid ON obs(uid);
CREATE TABLE IF NOT EXISTS taint(
  conversation_id TEXT NOT NULL, uid TEXT NOT NULL, word TEXT NOT NULL, ts REAL NOT NULL,
  PRIMARY KEY(conversation_id, uid, word)) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS taint_uid ON taint(uid);
CREATE TABLE IF NOT EXISTS mark(
  conversation_id TEXT PRIMARY KEY, pending INTEGER NOT NULL, compactions INTEGER NOT NULL, injections INTEGER NOT NULL) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS alias(session_id TEXT PRIMARY KEY, conversation_id TEXT NOT NULL) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS seen(uid TEXT PRIMARY KEY, role TEXT NOT NULL, call TEXT NOT NULL) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS todo(name TEXT PRIMARY KEY, n INTEGER NOT NULL, done INTEGER NOT NULL) WITHOUT ROWID;
CREATE VIEW IF NOT EXISTS hikae AS
  SELECT DISTINCT conversation_id, kind, label, value FROM obs
  UNION ALL SELECT DISTINCT conversation_id, '秘密', word, '' FROM taint WHERE unicode(word) > 1
    AND uid NOT IN (SELECT uid FROM taint WHERE word = char(1) || 'recall の結果');
"""
# obs   = 「どの発言から、どの値を取ったか」。控えの行（hikae）は保存しない。印の無い発言の obs を値ごとにまとめて作る。
# taint = 秘密の印（規則 S6）。発言ごと。付いたら消さない。印を付ける時、その発言の obs は全部消す。
#         印は発言の ID（uid）だけで引く。conversation_id は「どの会話の添える文に記載ありと書くか」のためだけ。
# seen  = 発言を初めて読んだ時の「身元」（規則 S9 の b。役割と、道具の結果の呼び出しの ID）。値や本文は入れない。
#         後で読んだ版の身元が違えば、その発言に MIXED の印を付ける。行は消さない（上限で会話ごと捨てる時も）。
# todo  = 「詰め直しが要る」の記録（規則 S6b）。n = 新しい印を付けた書き込みの通し番号、done = どの番号まで詰め直したか。
#         n > done の間が「要る」。どちらも増えるだけ（行を消して作り直すと、複数の process の間で番号が重なって見落とすため）。

SCHEMA_VERSION = 5  # 表の形を変えたら上げる。違う版のファイルは使わず、消しもしない（規則 F3）。
# 注意: 次に形を変える時は、taint（秘密の印）を新しい形へ引き継ぐ道を作ること。作り直すと印を失う。
_TABLES = {("table", "obs"), ("table", "taint"), ("table", "mark"), ("table", "alias"), ("table", "todo"), ("table", "seen"),
           ("view", "hikae")}
# 版 4（規則 S6b）: WAL をやめ、消した中身を 0 で上書きし、新しい印の後に詰め直す。版 3 までのファイルは WAL と
# 上書きなしで書かれていて、消した値が残っていることがあるので、引き継がない（F3 で止まる）。
# 版 5（規則 S9）: 表 seen を足した。版 4 のファイルは、どの発言をどの身元で読んだかを覚えていないので、引き継がない。
_READONLY_ROLLBACK = getattr(sqlite3, "SQLITE_READONLY_ROLLBACK", 776)
GUARD_SUFFIX = ".guard"  # 目印のファイル: 「この場所に、印の入った控えのファイルを作ったことがある」


class ProtectionUnknown(RuntimeError):
    """規則 F3: 控えのファイルの秘密の印が残っていると確かめられない。控えを取らない・添えない・recall で返さない。"""


_BROKEN_CODES = (getattr(sqlite3, "SQLITE_CORRUPT", 11), getattr(sqlite3, "SQLITE_NOTADB", 26))
_BROKEN_WORDS = ("not a database", "malformed", "disk image")


def _is_broken(e: sqlite3.DatabaseError) -> bool:
    """ファイルそのものが壊れている時だけ True。ロック待ち・書けない・そのほかは False（その回だけの失敗）。"""
    code = getattr(e, "sqlite_errorcode", None)
    if isinstance(code, int):
        return (code & 0xFF) in _BROKEN_CODES
    return any(w in str(e).lower() for w in _BROKEN_WORDS)


def _layout(conn: sqlite3.Connection) -> tuple:
    """版の番号と、表・view の名前。読むだけ。"""
    version = conn.execute("PRAGMA user_version").fetchone()[0]
    items = {(t, n) for t, n in conn.execute("SELECT type, name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'")}
    return version, items


def _check_current(conn: sqlite3.Connection) -> None:
    """今の版の形で、中身を読めることを確かめる。読むだけ。合わなければ ProtectionUnknown。"""
    version, items = _layout(conn)
    if version != SCHEMA_VERSION or not _TABLES <= items:
        raise ProtectionUnknown(f"控えのファイルが今の版の形ではない（版の番号 {version}）")
    mode = conn.execute("PRAGMA journal_mode").fetchone()  # 聞くだけ（変えない）
    if not mode or str(mode[0]).lower() != "delete":  # 規則 S6b: WAL の形のファイルは使わない
        raise ProtectionUnknown(f"控えのファイルが WAL などの形になっている（{mode[0] if mode else None}）")
    check = conn.execute("PRAGMA quick_check(1)").fetchone()
    if not check or check[0] != "ok":
        raise ProtectionUnknown("控えのファイルの中身が壊れている")
    conn.execute("SELECT count(*) FROM taint").fetchone()
    conn.execute("SELECT count(*) FROM hikae").fetchone()


def _secure(conn: sqlite3.Connection) -> None:
    """規則 S6b: 消した中身を 0 で上書きする設定にし、そうなったと確かめる。書く接続は、開いた直後に必ず通す。"""
    row = conn.execute("PRAGMA secure_delete=ON").fetchone()
    if not row or row[0] != 1:
        raise ProtectionUnknown("消した中身を上書きする設定（secure_delete）にできない")


def _needs_rollback(e: BaseException) -> bool:
    """読み取り専用では読めない: 書き込みの途中で止まった残り（hikae.db-journal）を SQLite が戻す必要がある。"""
    code = getattr(e, "sqlite_errorcode", None)
    if isinstance(code, int):
        return code == _READONLY_ROLLBACK  # これだけ。ほかの「読み取り専用」の失敗（WAL の作業ファイルを作れない等）では書ける形で開かない
    return isinstance(e, sqlite3.OperationalError) and str(e).lower() == "attempt to write a readonly database"


def _refuse_wal(path: str) -> None:
    """規則 S6b・F3: WAL の形のファイルと、隣に hikae.db-wal が残っている場所は使わない。
    SQLite で開く前に、ファイルを読むだけで決める（SQLite は WAL の形のファイルを読み取り専用で開くだけでも
    hikae.db-wal・hikae.db-shm を作り、残っている hikae.db-wal を取り込むことがあるため）。"""
    if os.path.exists(path + "-wal"):
        raise ProtectionUnknown("隣に hikae.db-wal が残っている（WAL は使わない）")
    try:
        with open(path, "rb") as f:
            head = f.read(20)
    except FileNotFoundError:
        return
    # SQLite のファイルの頭: 18・19 byte 目が 2 なら WAL の形
    if head[:16] == b"SQLite format 3\x00" and len(head) >= 20 and (head[18] == 2 or head[19] == 2):
        raise ProtectionUnknown("控えのファイルが WAL の形になっている")


def _close(conn: Optional[sqlite3.Connection]) -> None:
    if conn is not None:
        try:
            conn.close()
        except Exception:
            pass


def open_db(path: str, timeout: float = 5) -> sqlite3.Connection:
    """控えのファイルを開く（規則 F3）。このファイルを消すこと・作り直すこと・名前を変えることは、どの場合もしない。

    すでにあるファイルは、まず読み取り専用で調べる（調べるだけでは hikae.db に書かない・消さない）。
    書き込みの途中で止まった残り（hikae.db-journal）があって読み取り専用では読めない時だけ、書ける形で開いて
    SQLite に確定済みの状態へ戻させ、同じ確かめ方をする（規則 S6b。確定していた印は失われない）。
    WAL は使わない。書く接続は secure_delete を ON にする（規則 S6b）。
    新しく作るのは「ファイルが無い、または中身が空」で、目印のファイルも無い時だけ（失う印が無い）。
    壊れている・ファイルだけ消えた・空に置き換わった・違う版の形の時は ProtectionUnknown を上げる。
    ほかの process のロックを待ち切れなかった時などは、SQLite の例外をそのまま上げる（その回だけ見送る。規則 F1）。"""
    guard = path + GUARD_SUFFIX
    conn = None
    try:
        # 目印を先に見る（目印は、作り終えた後にしか書かれない。先に目印があってファイルが無ければ、本当に消えている）
        has_guard = os.path.exists(guard)
        _refuse_wal(path)  # SQLite で開く前に
        empty = True
        if os.path.exists(path) and os.path.getsize(path) == 0:
            pass  # 0 byte は「空」。SQLite では開かない（前の版が残した hikae.db-wal があると、開くだけで SQLite が消すため）
        elif os.path.exists(path):
            conn = sqlite3.connect("file:" + urllib.parse.quote(os.path.abspath(path)) + "?mode=ro", uri=True,
                                   timeout=timeout, isolation_level=None)
            try:
                version, items = _layout(conn)
                empty = version == 0 and not items
                if not empty:
                    _check_current(conn)
            except sqlite3.Error as e:
                if not (_needs_rollback(e) and os.path.exists(path + "-journal")):
                    raise
                conn.close()
                conn = sqlite3.connect(path, timeout=timeout, isolation_level=None)
                _secure(conn)
                version, items = _layout(conn)  # ここで SQLite が確定済みの状態へ戻す
                empty = version == 0 and not items
                if not empty:
                    _check_current(conn)
            conn.close()
            conn = None
        elif has_guard:
            raise ProtectionUnknown("控えのファイルが無い（目印はある）")
        if empty and has_guard:
            raise ProtectionUnknown("控えのファイルが空になっている（目印はある）")
        conn = sqlite3.connect(path, timeout=timeout, check_same_thread=False, isolation_level=None)
        _secure(conn)  # 規則 S6b: 何かを書く前に
        if empty:
            conn.execute("BEGIN IMMEDIATE")
            try:  # 書き込みの番を取ってから確かめ直す（別の process が先に作り終えていたら、作らずにそれを使う）
                version, items = _layout(conn)
                if version == 0 and not items:
                    if os.path.exists(guard):
                        raise ProtectionUnknown("控えのファイルが空になっている（目印はある）")
                    for statement in _SCHEMA.split(";"):
                        if statement.strip():
                            conn.execute(statement)
                    conn.execute(f"PRAGMA user_version={SCHEMA_VERSION}")
                conn.execute("COMMIT")
            except BaseException:
                conn.execute("ROLLBACK")
                raise
        _check_current(conn)  # 読み取り専用で調べた後に入れ替わっていないか（WAL の形でないことも。規則 S6b）
        if not os.path.exists(guard):  # 正しい形で作り終えた後に書く。書けなければ使わない
            with open(guard, "w", encoding="utf-8") as f:
                f.write("kohako-hikae: この場所に控えのファイル（秘密の印を含む）を作ったことがある。"
                        "hikae.db だけを消さないこと（仕様 F3）。\n")
        return conn
    except BaseException as e:
        _close(conn)
        if isinstance(e, sqlite3.DatabaseError) and _is_broken(e):
            raise ProtectionUnknown("控えのファイルが壊れている") from e
        raise


def _finite_ts(ts: Any) -> Optional[float]:
    """発言の時刻。数でない・無限大・NaN・大きすぎる数は、時刻なし（規則 S7）。"""
    if isinstance(ts, bool) or not isinstance(ts, (int, float)):
        return None
    try:
        t = float(ts)
    except (OverflowError, ValueError):
        return None
    return t if math.isfinite(t) else None


def _safe_ts(m: Any) -> Optional[float]:
    """読めなかった発言の時刻（印の時刻に使うだけ）。取れなければ時刻なし。"""
    try:
        return _finite_ts(_field(m, "timestamp"))
    except Exception:
        return None


class _Rev:
    """文字の順を逆にして比べるための包み（min で「大きい方」を選ぶ）。"""
    __slots__ = ("s",)

    def __init__(self, s: str):
        self.s = s

    def __lt__(self, other: "_Rev") -> bool:
        return self.s > other.s

    def __eq__(self, other: object) -> bool:
        return isinstance(other, _Rev) and self.s == other.s


class Store:
    def __init__(self, conn: sqlite3.Connection, cfg: Config):
        self.conn = conn
        self.cfg = cfg
        conn.isolation_level = None
        _secure(conn)  # 規則 S6b（open_db を通らない接続でも）
        conn.executescript(_SCHEMA)
        self.scrub()  # 規則 S6b: 前にできなかった詰め直しを、開いた時にもう一度試す

    # -- 会話の単位（規則 C1・C2）
    def conversation_of(self, session_id: str) -> str:
        row = self.conn.execute("SELECT conversation_id FROM alias WHERE session_id=?", (session_id,)).fetchone()
        return row[0] if row else session_id

    def alias(self, session_id: str, old_session_id: str) -> None:
        if not session_id or not old_session_id or session_id == old_session_id:
            return
        self.conn.execute("INSERT OR REPLACE INTO alias VALUES(?,?)", (session_id, self.conversation_of(old_session_id)))

    # -- 控えを取る（規則 S1〜S6）
    def scan(self, conversation_id: str, history: list) -> int:
        """履歴の末尾を調べて、発言ごとの記録と秘密の印を足す。何度呼んでも、どの順で呼んでも同じ行になる。"""
        n = 0
        now = time.time()
        calls = call_index(m for m in (history or []) if isinstance(m, dict))  # 末尾だけでなく、渡された履歴の全部から
        self._context_cache: dict = {}
        self.conn.execute("BEGIN IMMEDIATE")
        try:
            for m in (history or [])[-self.cfg.scan_tail:]:
                uid = _field(m, "message_uid")
                if not uid:  # 規則 E7: ID の無い発言は、どの記録とも結び付かない
                    continue
                uid = clean_text(str(uid))
                # 規則 S7: 1 件の発言の失敗を、同じ回のほかの発言の記録と印へ広げない
                # 規則 S8: 版を読む途中のどこで失敗しても、読み飛ばさない。ここから下に「失敗したら continue」を置かないこと
                self.conn.execute("SAVEPOINT one_message")
                try:
                    n += self._scan_one(conversation_id, m, uid, now, calls)
                except sqlite3.Error:
                    raise  # 控えのファイルの側の失敗（ロックなど）は、この回を丸ごと見送る（規則 F1）
                except Exception:
                    self.conn.execute("ROLLBACK TO one_message")
                    # 読めなかった版（読む版かどうかの判定の失敗も含む）は、秘密と同じに扱う: 印を付け、前の版から取った値を消す
                    self._taint(conversation_id, uid, [UNREADABLE], _safe_ts(m), now)
                    n += 1
                self.conn.execute("RELEASE one_message")
            if n:
                self._enforce_caps(conversation_id)
            self.conn.execute("COMMIT")
        except Exception:
            self.conn.execute("ROLLBACK")
            raise
        self.scrub()  # 規則 S6b: 新しい印を付けた書き込みが確定した直後に詰め直す
        return n

    # -- 消した値を保存場所のファイルに残さない（規則 S6b）
    def scrub_pending(self) -> int:
        """「詰め直しが要る」の記録の数（0 か 1）。"""
        return self.conn.execute("SELECT count(*) FROM todo WHERE name='scrub' AND n>done").fetchone()[0]

    def scrub(self) -> bool:
        """「詰め直しが要る」の記録があれば、ファイルを生きている行だけで作り直し（VACUUM）、記録を消す。
        できなかった時（ほかの process のロックなど）は記録を残して False。例外は外へ出さない（印と行はもう確定している）。"""
        try:
            row = self.conn.execute("SELECT n FROM todo WHERE name='scrub' AND n>done").fetchone()
            if row is None:
                return True
            self.conn.execute("VACUUM")
            # 詰め直しを始める前に見た番号までを「済み」にする。その後に別の process が付けた印は n がもっと大きいので、
            # 「要る」のまま残る（次にもう一度）。done は増えるだけ
            self.conn.execute("UPDATE todo SET done=? WHERE name='scrub' AND done<?", (row[0], row[0]))
            return self.scrub_pending() == 0
        except sqlite3.Error:
            return False

    def _judge_one(self, conv: str, m: Any, uid: str, now: float, calls: dict) -> Optional[tuple]:
        """規則 R10 の a: 1 つの版の判定（core.judge_version）を控えのファイルの記録と突き合わせ、新しい身元と印を残す。
        hook（scan）も recall（judge）もここだけを通る。返すのは (この発言に付いた印, 判定)。読まない版は None。
        例外は呼んだ側が「読めない形」の印に変える（規則 S8）。ここで握りつぶさない。
        規則 S9: 「取らない」の理由は、この版だけでなく発言（uid）に残す。ここに「この版は取らない」だけで終わる理由
        （印を付けずに済ます）を足さないこと。版ごとのままでよいのは E5a の 5（Judged.orphan）だけ。"""
        j = judge_version(m, calls, self.cfg, getattr(self, "_context_cache", None))
        if j is None:
            return None  # 規則 E7: 「読まない版だ」と判定できた版（要約の版・ほかの役割の版）だけを読み飛ばす
        marks = list(j.marks)
        known = self.conn.execute("SELECT role, call FROM seen WHERE uid=?", (uid,)).fetchone()
        if known is None:
            self.conn.execute("INSERT INTO seen VALUES(?,?,?)", (uid,) + j.ident)
        elif tuple(known) != j.ident:
            marks.insert(0, MIXED)  # 規則 S9 の b: 前に読んだ版（hook が読んだ版でも recall が読んだ版でも）と身元が食い違う
        if marks:
            self._taint_new(conv, uid, marks, _finite_ts(m.get("timestamp")), now)
        return marks, j

    def _taint_new(self, conv: str, uid: str, words: list, t: Optional[float], now: float) -> None:
        """印を付ける（_taint）。足す印も消す記録も無い時は、控えのファイルに触らない（結果は同じ。規則 R9: 書かない）。"""
        # 印の行は会話ごと（V3 の「伏せた発言: N 件」はその会話の行を数える）。同じ発言でも、この会話の行が無ければ足す
        have = {r[0] for r in self.conn.execute("SELECT word FROM taint WHERE conversation_id=? AND uid=?", (conv, uid))}
        if any(w not in have for w in words) or self.conn.execute("SELECT 1 FROM obs WHERE uid=? LIMIT 1", (uid,)).fetchone():
            self._taint(conv, uid, words, t, now)

    def _scan_one(self, conv: str, m: Any, uid: str, now: float, calls: dict) -> int:
        """1 つの版を読んで、印を残し、印が無ければ控えを取る。判定は _judge_one（recall と同じ所）。"""
        judged = self._judge_one(conv, m, uid, now, calls)
        if judged is None:
            return 0
        marks, j = judged
        if marks:
            return len(marks)
        if j.orphan:
            # 規則 E5a の 5: 呼び出しを確かめられない道具の結果からは取らない。これだけは版ごと（印にしない）:
            # 保管の末尾の読み取りでは、先頭の道具の結果の呼び出しが範囲の外にあるのがふつうのため。
            # 同じ身元（同じ呼び出しの ID）の版しか値を取れないので（MIXED）、確かめられた回の語の検査が効いている
            return 0
        if self.conn.execute("SELECT 1 FROM taint WHERE uid=? LIMIT 1", (uid,)).fetchone():
            return 0  # 規則 S6: 印の付いた発言からは、どの版を読んでも取らない
        t = _finite_ts(m.get("timestamp"))
        for o in j.found:
            self._upsert(conv, o, uid, t, now)
        return len(j.found)

    def judge(self, conversation_id: str, history: list) -> set:
        """規則 R10 の b: recall の読み方。渡された全部の版を、hook と同じ判定（_judge_one）に通し、新しい身元と印を残す。
        控えは取らない。返すのは、呼び出しを確かめられない道具の結果の版があった発言の ID（版ごとのまま。印にしない）。
        新しい身元も印も無い時は、控えのファイルに書かない（読むだけの取引のまま終わる）。
        書けなかった時は SQLite の例外をそのまま上げる（呼ぶ側は何も返さない。規則 R9）。"""
        try:
            # まず読むだけの取引で始める（残すものが無い回は、ほかの接続が書いている間も通る）
            orphans = self._judge_all(conversation_id, history, "BEGIN")
        except sqlite3.OperationalError:
            # 読みから書きへ上がる所で、ほかの接続の書き込みとぶつかった（SQLite は待たずに断る）。
            # 書く取引で最初からやり直す（こちらは待つ。待ち切れた時だけ失敗する。規則 R9・R10 の e）
            orphans = self._judge_all(conversation_id, history, "BEGIN IMMEDIATE")
        self.scrub()  # 規則 S6b
        return orphans

    def _judge_all(self, conversation_id: str, history: list, begin: str) -> set:
        now = time.time()
        calls = call_index(m for m in (history or []) if isinstance(m, dict))
        self._context_cache = {}
        orphans: set = set()
        self.conn.execute(begin)
        try:
            for m in (history or []):
                uid = _field(m, "message_uid")
                if not uid:  # 規則 E7: ID の無い発言は、どの記録とも結び付かない（recall も返さない）
                    continue
                uid = clean_text(str(uid))
                # 規則 S8: 版を読む途中のどこで失敗しても、読み飛ばさない（scan と同じ）
                self.conn.execute("SAVEPOINT one_message")
                try:
                    judged = self._judge_one(conversation_id, m, uid, now, calls)
                    if judged is not None and judged[1].orphan:
                        orphans.add(uid)
                except sqlite3.Error:
                    raise
                except Exception:
                    self.conn.execute("ROLLBACK TO one_message")
                    self._taint_new(conversation_id, uid, [UNREADABLE], _safe_ts(m), now)
                self.conn.execute("RELEASE one_message")
            self.conn.execute("COMMIT")
        except Exception:
            self.conn.execute("ROLLBACK")
            raise
        return orphans

    def _taint(self, conv: str, uid: str, words: Iterable, t: Optional[float], now: float) -> None:
        """規則 S6: 印を付け、この発言から前に取ったものを全部消す（どの会話の ID で取ったものも）。"""
        new = 0
        for w in words:
            new += self.conn.execute("INSERT OR IGNORE INTO taint VALUES(?,?,?,?)",
                                     (conv, uid, w, t if t is not None else now)).rowcount
        new += self.conn.execute("DELETE FROM obs WHERE uid=?", (uid,)).rowcount
        if new:  # 規則 S6b: 新しい印を付けた・記録を消した時は、同じ書き込みの中で「詰め直しが要る」と記録する
            self.conn.execute("INSERT INTO todo VALUES('scrub', 1, 0) ON CONFLICT(name) DO UPDATE SET n=n+1")

    def _upsert(self, conv: str, o: Obs, uid: str, ts: Optional[float], now: float) -> None:
        """発言 uid から値 o を取った、という記録。同じ発言の別の版から同じ値を取っても 1 件のまま。"""
        key = (conv, o.kind, o.label, o.value, uid)
        where = "WHERE conversation_id=? AND kind=? AND label=? AND value=? AND uid=?"
        cur = self.conn.execute("SELECT ts, has_ts, decided, seq, hint FROM obs " + where, key).fetchone()
        if cur is None:
            self.conn.execute("INSERT INTO obs VALUES(?,?,?,?,?,?,?,?,?,?)",
                              key + (ts if ts is not None else now, int(ts is not None), int(o.decided), o.seq, o.hint))
            return
        old_ts, has_ts, decided, seq, hint = cur
        if ts is not None:  # 同じ発言の版で時刻が違う時は小さい方（読む順によらない。規則 S2）
            old_ts, has_ts = (min(old_ts, ts) if has_ts else ts), 1
        # 版ごとに文の位置や手がかりが違う時は、読む順によらず同じものを選ぶ（位置の小さい方。同じなら文字の順で大きい方）
        best = min((seq, _Rev(hint)), (o.seq, _Rev(o.hint)))
        seq, hint = best[0], best[1].s
        self.conn.execute("UPDATE obs SET ts=?, has_ts=?, decided=?, seq=?, hint=? " + where,
                          (old_ts, has_ts, int(bool(decided) or o.decided), seq, hint) + key)

    def _enforce_caps(self, conv: str) -> None:
        cap = self.cfg.max_rows_per_conversation
        count = self.conn.execute("SELECT count(*) FROM (SELECT DISTINCT kind, label, value FROM obs WHERE conversation_id=?)",
                                  (conv,)).fetchone()[0]
        if count > cap:
            # 捨てる順: ID の古いもの → 明示・決定の古いもの（秘密の印は捨てない。規則 S6）
            rows = [r for r in self.rows(conv) if r.kind != "秘密"]
            rows.sort(key=lambda r: (0 if r.kind == "ID" else 1, r.last_ts, r.value))
            for r in rows[: count - cap]:
                self.conn.execute("DELETE FROM obs WHERE conversation_id=? AND kind=? AND label=? AND value=?",
                                  (conv, r.kind, r.label, r.value))
        n_obs = self.conn.execute("SELECT count(*) FROM obs WHERE conversation_id=?", (conv,)).fetchone()[0]
        if n_obs > self.cfg.max_obs_per_conversation:
            # 行の「最初」「最後」ではない途中の記録を、古い順に捨てる（行は変わらない）
            keep = set()
            for r in self.rows(conv):
                keep.add((r.kind, r.label, r.value, r.first_uid))
                keep.add((r.kind, r.label, r.value, r.last_uid))
            middle = [x for x in self.conn.execute(
                "SELECT kind, label, value, uid FROM obs WHERE conversation_id=? ORDER BY ts, uid", (conv,)) if tuple(x) not in keep]
            for kind, label, value, uid in middle[: n_obs - self.cfg.max_obs_per_conversation]:
                self.conn.execute("DELETE FROM obs WHERE conversation_id=? AND kind=? AND label=? AND value=? AND uid=?",
                                  (conv, kind, label, value, uid))

        def over() -> bool:
            values = self.conn.execute("SELECT count(*) FROM (SELECT DISTINCT conversation_id, kind, label, value FROM obs)").fetchone()[0]
            total = self.conn.execute("SELECT count(*) FROM obs").fetchone()[0]
            return values > self.cfg.max_rows_total or total > self.cfg.max_obs_total

        while over():
            victim = self.conn.execute(
                "SELECT conversation_id FROM obs WHERE conversation_id<>? GROUP BY conversation_id "
                "ORDER BY max(ts) LIMIT 1", (conv,)).fetchone()
            if victim is None:
                break
            for table in ("obs", "mark"):  # taint（秘密の印）は残す。消すと、後で語の無い版を読んだ時に値が入る
                self.conn.execute(f"DELETE FROM {table} WHERE conversation_id=?", (victim[0],))
            self.conn.execute("DELETE FROM alias WHERE conversation_id=?", (victim[0],))

    def marks(self) -> dict:
        """規則 S6・R5: 秘密の印の全部（発言の ID → 語と目印）。会話の ID によらない。recall が伏せる発言を決めるのに使う。"""
        out: dict = {}
        for uid, word in self.conn.execute("SELECT uid, word FROM taint ORDER BY uid, word"):
            out.setdefault(uid, []).append(word)
        return out

    def tainted_uids(self, conversation_id: str) -> list:
        """秘密の印が付いた発言（規則 S6）。添える文の「伏せた発言: N 件」の数。"""
        # 規則 S9 の c: 「recall の結果」の印が付いた発言は数えない（もともと控えにも recall にも出ないもの。ほかの印があっても）
        return [r[0] for r in self.conn.execute(
            "SELECT DISTINCT uid FROM taint WHERE conversation_id=? AND uid NOT IN (SELECT uid FROM taint WHERE word=?) "
            "ORDER BY uid", (conversation_id, RECALL_COPY))]

    def rows(self, conversation_id: str) -> list[Row]:
        """控えの行。保存してある行ではなく、発言ごとの記録（印の付いた発言の分は scan が消してある）を値ごとにまとめる。
        最初・最後は発言の時刻（同じなら ID）で決める。時刻のある記録が 1 つでもあれば、時刻の無い記録は最初・最後にしない（規則 S4）。"""
        groups: dict = {}
        for k, l, v, uid, ts, has_ts, decided, seq, hint in self.conn.execute(
                "SELECT kind, label, value, uid, ts, has_ts, decided, seq, hint FROM obs WHERE conversation_id=?", (conversation_id,)):
            groups.setdefault((k, l, v), []).append((ts, uid, has_ts, decided, seq, hint))
        out = []
        for (k, l, v), items in groups.items():
            timed = [x for x in items if x[2]] or items
            first, last = min(timed), max(timed)
            out.append(Row(k, l, v, first[1], first[0], last[1], last[0], any(x[3] for x in items), last[4], first[5]))
        marks: dict = {}
        # 規則 S9 の c: 「recall の結果」の印が付いた発言の語は、行にしない（tainted_uids と同じ数え方）
        for word, uid, ts in self.conn.execute(
                "SELECT word, uid, ts FROM taint WHERE conversation_id=? AND uid NOT IN (SELECT uid FROM taint WHERE word=?)",
                (conversation_id, RECALL_COPY)):
            if word not in _MARKERS:
                marks.setdefault(word, []).append((ts, uid))
        for word, items in marks.items():
            first, last = min(items), max(items)
            out.append(Row("秘密", word, "", first[1], first[0], last[1], last[0], False, 0, ""))
        return sorted(out, key=lambda r: (r.kind, r.label, r.value))

    # -- 印と添付（規則 M1〜M5）
    def mark(self, conversation_id: str) -> None:
        self.conn.execute(
            "INSERT INTO mark VALUES(?,1,1,0) ON CONFLICT(conversation_id) DO UPDATE SET pending=1, compactions=compactions+1",
            (conversation_id,))

    def take_injection(self, conversation_id: str) -> Optional[str]:
        """印があれば消し、控えがあればその文を返す。印が無ければ None。"""
        self.conn.execute("BEGIN IMMEDIATE")
        try:
            row = self.conn.execute("SELECT pending FROM mark WHERE conversation_id=?", (conversation_id,)).fetchone()
            if not row or not row[0]:
                self.conn.execute("COMMIT")
                return None
            text = self.render(conversation_id)
            self.conn.execute("UPDATE mark SET pending=0, injections=injections+? WHERE conversation_id=?",
                              (1 if text else 0, conversation_id))
            self.conn.execute("COMMIT")
        except Exception:
            self.conn.execute("ROLLBACK")
            raise
        return text or None

    def counters(self, conversation_id: str) -> tuple[int, int, bool]:
        row = self.conn.execute("SELECT compactions, injections, pending FROM mark WHERE conversation_id=?",
                                (conversation_id,)).fetchone()
        return (row[0], row[1], bool(row[2])) if row else (0, 0, False)

    # -- 添える文（規則 V1・V2）
    def render(self, conversation_id: str) -> str:
        rows = self.rows(conversation_id)
        if not rows:
            return ""
        limit = self.cfg.inject_max_bytes
        size = lambda s: len(s.encode("utf-8", "replace"))
        texts = sorted((r for r in rows if r.kind == "明示"), key=lambda r: (r.last_ts, r.last_uid, r.seq, r.value))
        ids = sorted((r for r in rows if r.kind == "ID"), key=lambda r: (not r.decided, -r.last_ts, r.value))
        hidden = len(self.tainted_uids(conversation_id))
        secret_line = HIDDEN_LINE.format(n=hidden) if hidden else ""  # 規則 V3: 数だけ。語は書かない
        fixed = size(BLOCK_HEAD) + 1 + size(BLOCK_CLOSE) + (size(secret_line) + 1 if secret_line else 0)
        rest_line_room = size("ほか 99999 件は recall で探せる") + 1
        budget = limit - fixed - rest_line_room
        if budget < 0:
            return ""

        def id_item(r: Row) -> str:
            # 決定・明示の行に出てくる番号は、そこに文面があるので手がかりを付けない
            if size(r.hint) - size("＿") < self.cfg.hint_min_bytes or any(r.value in t.value for t in texts):
                return r.value
            before, _, after = r.hint.partition("＿")
            return "「" + f"{before} {r.value} {after}".strip() + "」"

        # 規則 E5c（出口の確認）: 秘密の語を含む行は書かない
        clean = lambda s: not secret_words_of(s, self.cfg)
        texts = [r for r in texts if clean(f"{r.label}: {r.value}")]
        ids = [r for r in ids if clean(id_item(r))]

        def id_line(n: int) -> str:
            return "ID: " + ", ".join(id_item(r) for r in ids[:n]) if n else ""

        # 1) ID を取り置き分まで 2) 明示・決定を新しい順に 3) 残りに ID を足す
        n_ids = 0
        reserve = min(self.cfg.id_line_reserve_bytes, budget // 4)
        while n_ids < len(ids) and size(id_line(n_ids + 1)) + 1 <= reserve:
            n_ids += 1
        used = size(id_line(n_ids)) + 1 if n_ids else 0
        chosen: list[Row] = []
        for r in reversed(texts):
            line = f"{r.label}: {r.value}"
            if used + size(line) + 1 > budget:
                break
            chosen.append(r)
            used += size(line) + 1
        used -= size(id_line(n_ids)) + 1 if n_ids else 0
        while n_ids < len(ids) and used + size(id_line(n_ids + 1)) + 1 <= budget:
            n_ids += 1
        lines = [BLOCK_HEAD]
        lines += [f"{r.label}: {r.value}" for r in reversed(chosen)]
        if n_ids:
            lines.append(id_line(n_ids))
        if secret_line:
            lines.append(secret_line)
        left = (len(texts) - len(chosen)) + (len(ids) - n_ids)
        if left:
            lines.append(f"ほか {left} 件は recall で探せる")
        if len(lines) == 1:
            return ""  # 規則 M2・S9 の c: 見出しだけ（中身が 1 行も無い）の控えは添えない
        lines.append(BLOCK_CLOSE)
        return "\n".join(lines)


# ---------------------------------------------------------------- 原文を探す・開く（規則 R1〜R7）

def _ref(uid: str) -> str:
    return uid[:11]


def _when(ts: float) -> str:
    try:
        return time.strftime("%m/%d %H:%M", time.gmtime(ts)) if ts else ""
    except Exception:
        return ""


def _out_of_scope(ln: Line) -> bool:
    """規則 R1・R8 の b: recall 自身の過去の結果（控えのファイルの印・今の保管の版・道具の名前のどれで見分けたものでも）。
    探さない・開かない・前後にも付けない。見分ける途中で失敗した発言も対象にしない（返さない側）。"""
    try:
        return RECALL_COPY in tuple(ln.secret or ()) or (ln.role == "tool" and is_recall_name(ln.tool))
    except Exception:
        return True


def _verdict(ln: Line, cfg: Config) -> tuple:
    """規則 R8: 1 件の発言を「対象にしない／伏せる／そのまま返す」のどれにするかを、ここ 1 か所で決める。
    返すのは (対象にするか, 伏せる理由の並び, 整えた本文)。設定で外す道は無い。確かめる途中で失敗した発言は、
    読めない形として伏せる（返さない側）。"""
    if _out_of_scope(ln):
        return False, [RECALL_COPY], ""
    try:
        text = clean_text(ln.text)
        # 出口の確認: 整える前の文面でも語を探す（整えると字が替わって語が切れる形があるため）。文字列でない印は読めない形
        found = tuple(ln.secret or ()) + tuple(secret_words_of(ln.text, cfg))
        if not all(isinstance(w, str) for w in found):
            return True, [UNREADABLE], ""
        return True, secret_marks(text, cfg, found), text
    except Exception:
        return True, [UNREADABLE], ""


def _notice(ln: Line, cfg: Config, marks: Iterable = ()) -> str:
    """伏せの 1 行（規則 R5）。marks は _verdict が決めた理由。作る途中で失敗しても、本文は返さない。"""
    try:
        text = clean_text(ln.text)
        out = mask_secrets(text, cfg, marks)
        if out != text:
            return out
    except Exception:
        pass
    return "［伏せ: 最後まで読めない形の発言のため、本文は返さない］"


def _snippet(raw: bytes, shown: bytes, at: int, cfg: Config) -> str:
    lo = max(0, at - cfg.snippet_bytes)
    hi = min(len(raw), at + cfg.snippet_bytes)
    body = shown[lo:hi].decode("utf-8", "ignore")
    return ("…" if lo else "") + body + ("…" if hi < len(raw) else "")


def _fragments(term: bytes) -> set:
    """語を 2 文字ずつに切った断片（1 文字の語はそのまま）。byte 列で返す。
    英数字と記号だけの語（番号や ID）は断片にしない: `42` のような断片は無関係の発言に当たる。"""
    t = term.decode("utf-8", "ignore")
    if t.isascii():
        return set()
    return {t[i:i + 2].encode("utf-8", "replace") for i in range(len(t) - 1)} or {term}


def _entry(ln: Line, cfg: Config, key: str, body: str, masked: bool) -> dict:
    """recall が 1 件の発言について返す欄を、ここ 1 か所で組み立てる（規則 R5b）。
    伏せた発言は ref・役割・時刻・伏せの 1 行だけ。道具の名前は発言が持つものの 1 つなので、伏せた発言では返さない。
    伏せていない発言でも、名前そのものに秘密の語がある時・確かめられない時は名前を返さない（出口の確認）。"""
    tool = ln.tool if isinstance(ln.tool, str) else ""
    if tool:
        try:
            if masked or secret_words_of(tool, cfg):
                tool = ""
        except Exception:
            tool = ""
    return {"ref": _ref(ln.uid), "role": ln.role, "tool": tool, "time": _when(ln.ts), key: body}


def search(lines: list[Line], query: str, cfg: Config, roles: Optional[list[str]] = None,
           limit: Optional[int] = None) -> dict:
    terms = [t.lower().encode("utf-8", "replace") for t in (query or "").split()]
    limit = max(1, min(int(limit or cfg.recall_limit), cfg.recall_max_limit))
    if not terms:
        return {"query": query, "total": 0, "partial": False, "results": [], "note": "query が空です"}
    wanted = set(roles) if roles else None
    grams = sorted({g for t in terms for g in _fragments(t)})
    scored = []
    for idx, ln in enumerate(lines):
        if wanted and ln.role not in wanted:
            continue
        wanted_line, marks, text = _verdict(ln, cfg)  # 規則 R8: 判定はここだけ
        if not wanted_line:
            continue
        # 規則 R5: 伏せる発言は、本文では探さない。当たるのは「当たった秘密の語」だけ（値を当てて確かめられないように）
        raw = ("\n".join(w for w in marks if w not in _MARKERS) if marks else text).encode("utf-8", "replace")
        low = raw.lower()
        found = [low.find(t) for t in terms]
        hit = sum(1 for p in found if p >= 0)
        if hit == len(terms):
            scored.append((hit, 0, idx, ln, raw, min(found), marks))
            continue
        gfound = [low.find(g) for g in grams]  # 規則 R3: 語を 2 文字ずつに切った断片の重なり
        share = sum(1 for p in gfound if p >= 0)
        if marks:  # 伏せる発言は、語がそのまま当たった時だけ（断片の重なりでは候補にしない）
            if hit:
                scored.append((hit, 0, idx, ln, raw, 0, marks))
            continue
        if hit or (grams and share * 3 >= max(len(grams), 6)):
            at = min([p for p in found if p >= 0] or [p for p in gfound if p >= 0])
            scored.append((hit, share, idx, ln, raw, at, []))
    full = [s for s in scored if s[0] == len(terms)]
    partial = not full and bool(scored)
    picked = sorted(full or scored, key=lambda s: (-s[0], -s[1], -s[2]))
    results = []
    for _hit, _share, _idx, ln, raw, at, masked in picked[:limit]:
        # 規則 R5: 伏せた発言は断り書きの 1 行だけ（本文の抜き書きはしない）
        snippet = _notice(ln, cfg, masked) if masked else _snippet(raw, raw, at, cfg)
        results.append(_entry(ln, cfg, "snippet", snippet, bool(masked)))
    out = {"query": query, "total": len(picked), "partial": partial, "results": results}
    if partial:
        out["note"] = "すべての語を含む発言は無い。一部の語だけ一致した発言を返した"
    elif results:
        out["note"] = "recall(ref=...) で、その発言と前後の原文を開ける"
    return out


def _align(b: bytes, k: int) -> int:
    """byte の位置 k を、文字の先頭まで戻す（ページの境で文字を割らない。前後のページで同じ位置になる）。"""
    while 0 < k < len(b) and (b[k] & 0xC0) == 0x80:
        k -= 1
    return k


def open_ref(lines: list[Line], ref: str, cfg: Config, around: int = 0, page: int = 1) -> dict:
    ref = (ref or "").strip()
    lines = [ln for ln in lines if not _out_of_scope(ln)]  # 規則 R1・R8 の b: 自分の過去の結果は開かない・前後にも付けない
    idxs = [i for i, ln in enumerate(lines) if ref and ln.uid.startswith(ref)]
    if not idxs:
        return {"error": "その ref の発言は、この会話に無い", "ref": ref}
    if len({lines[i].uid for i in idxs}) > 1:
        return {"error": "ref が短すぎて 1 件に決まらない", "ref": ref}
    i = idxs[0]
    around = max(0, min(int(around or 0), 3))
    span = lines[max(0, i - around): i + around + 1]
    chunks = []
    for ln in span:
        _ok, marks, text = _verdict(ln, cfg)  # 規則 R8: 判定はここだけ
        masked = bool(marks)
        chunks.append((ln, (_notice(ln, cfg, marks) if masked else text).encode("utf-8", "replace"), masked))
    total = sum(len(b) for _, b, _m in chunks)
    pages = max(1, -(-total // cfg.page_bytes))
    page = max(1, min(int(page or 1), pages))
    lo, hi = (page - 1) * cfg.page_bytes, page * cfg.page_bytes
    out, pos = [], 0
    for ln, b, masked in chunks:
        a, z = max(lo, pos), min(hi, pos + len(b))
        if a < z:
            part = b[_align(b, a - pos): _align(b, z - pos)]
            out.append(_entry(ln, cfg, "text", part.decode("utf-8", "ignore"), masked))
        pos += len(b)
    return {"ref": _ref(lines[i].uid), "page": page, "pages": pages, "messages": out}
