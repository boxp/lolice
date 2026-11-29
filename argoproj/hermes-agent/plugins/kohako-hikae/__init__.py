"""kohako-hikae（控えと戻り道）: Hermes の一般 plugin。

Hermes とつなぐ所だけをここに置く。中身は core.py。仕様は vault `Projects/kohako-hikae/spec.md`。
使う口は公開されたものだけ: hook 3 つ（post_llm_call / post_compaction / pre_llm_call）、道具 1 つ（recall）、
plugin の保存場所（plugin_data_dir）、保管の読み取り専用の口（open_persistence_reader）、伏せ処理（ctx.redact_text）。
どの hook も例外を外へ出さない。壊れても、標準の圧縮だけの Hermes と同じ動きに戻る。
控えのファイルの秘密の印を確かめられない時（規則 F3）は、控えを取らず・添えず・recall で何も返さない。
"""
from __future__ import annotations

import json
import logging
from contextlib import contextmanager
from typing import Any, Optional

from . import core

logger = logging.getLogger("kohako_hikae")
PLUGIN = "kohako-hikae"
TOOLSET = "kohako-hikae"

RECALL_SCHEMA = {
    "name": "recall",
    "description": (
        "今の会話の原文を読み返す（要約で畳まれた発言と道具の結果も含む）。番号・合言葉・日時・担当者などの細部が"
        "文脈に見当たらない時に使う。query=探す語（空白区切りはすべて含む発言。日本語・数字は部分一致）で発言を探し、"
        "ref=結果の ref でその発言と前後の原文を開く。ほかの会話は探さない。"
    ),
    "parameters": {
        "type": "object",
        "properties": {
            "query": {"type": "string", "description": "探す語。例: 受付番号 / RX-55731 / 合言葉"},
            "ref": {"type": "string", "description": "開く発言の ref（query の結果か、控えにある値で探した結果）"},
            "roles": {"type": "string", "description": "任意。user,assistant,tool のうち探す役割（カンマ区切り）。既定はすべて"},
            "limit": {"type": "integer", "description": "任意。query の結果の件数（既定 5、最大 10）"},
            "around": {"type": "integer", "description": "任意。ref の前後に付ける発言の数（0〜3）"},
            "page": {"type": "integer", "description": "任意。ref の原文が長い時のページ（1 から）"},
        },
        "required": [],
    },
}


@contextmanager
def _open_store(cfg: core.Config):
    from plugins.plugin_storage import plugin_data_dir
    conn = core.open_db(str(plugin_data_dir(PLUGIN) / "hikae.db"))
    try:
        yield core.Store(conn, cfg)
    finally:
        conn.close()


def _read_rows(session_id: str, *, limit: Optional[int] = None) -> list:
    """標準の保管を読み取り専用で読む（作らない・直さない・書かない）。畳まれた行と古い版の行も含む。"""
    from hermes_constants import get_hermes_home
    from persistence_assembly import open_persistence_reader
    from persistence.conversation.messages import TranscriptRead, TranscriptView
    with open_persistence_reader(get_hermes_home()) as reader:
        if limit is None:
            request = TranscriptRead(view=TranscriptView.ALL, include_lineage=True)
        else:
            # 規則 S4: 末尾も、圧縮で会話の ID が替わる前の分まで続けて読む（recall と同じ読み方）
            request = TranscriptRead(view=TranscriptView.ALL, limit=limit, latest=True, include_lineage=True)
        return list(reader.messages.read_transcript(session_id, request))


def _lines_for_recall(session_id: str, cfg: Optional[core.Config] = None, marks: Optional[dict] = None,
                      seen: Optional[dict] = None, store: Optional[core.Store] = None) -> list:
    """発言ごとに 1 件へまとめる。同じ発言の版が複数ある時は、いちばん長い版（切り詰める前の原文）を使う。
    規則 R10: 版から印を決める処理は、ここには無い。保管の全部の版を、hook と同じ判定（store.judge → core.judge_version）
    に通し、控えのファイルが覚えている身元・印と突き合わせて、新しい身元と印を残してから、発言をまとめる。
    規則 R8: 返す・返さないの材料は、発言ごとに 1 つ（Line.secret = 判定を通した後の控えのファイルの印 ∪ 版ごとのままの
    「呼び出しを確かめられない」）。決めるのは core の探す・開く側（core._verdict）。
    store を渡さない時（テストなど）は、その場かぎりの記録（メモリの上）で同じ判定をする。marks はそれに足す印。
    seen を渡すと、発言ごとの印の全部を入れて返す。"""
    rows = _read_rows(session_id)
    cfg = core.Config() if cfg is None else cfg
    own = None
    if store is None:
        import sqlite3
        own = sqlite3.connect(":memory:")
        store = core.Store(own, cfg)
    try:
        orphans = store.judge(store.conversation_of(session_id), _rows_as_history(rows))
        kept = store.marks()
    finally:
        if own is not None:
            own.close()
    calls = core.call_index(rows)
    best: dict[str, tuple] = {}
    secret: dict[str, list] = {}
    order: list[str] = []
    tool_names: dict = {}
    turn_done_after: dict[str, bool] = {}
    last_user: Optional[str] = None
    for r in rows:
        uid = r.message_uid
        if not uid:
            continue
        uid = core.clean_text(str(uid))  # 控えの側と同じまとめ方（型や字の違う同じ ID を別の発言にしない）
        failed = False
        try:
            # 規則 E7: 「読まない版だ」と判定できた版（要約の版・ほかの役割の版）だけを読み飛ばす（控えの側と同じ関数）
            if core.not_a_message(r.role, r.content, r.compressed_summary):
                continue
            text = core.flatten(r.role, r.content)
            if r.role == "tool":  # 道具の名前の欄（規則 R5b）。印は決めない
                names = [r.tool_name] + core.call_names(calls.get(getattr(r, "tool_call_id", None) or ""))
                tool_names.setdefault(uid, next((n for n in names if isinstance(n, str) and n), ""))
        except Exception:
            # 規則 S8: 読めない版を読み飛ばさない。判定の側（store.judge）が「読めない形」の印を残している。ここでも伏せる側へ
            text, failed = "", True
        if uid not in secret:
            secret[uid] = []
            for w in list((marks or {}).get(uid, ())) + list(kept.get(uid, ())) + ([core.ORPHAN] if uid in orphans else []):
                if w not in secret[uid]:
                    secret[uid].append(w)
        if failed and core.UNREADABLE not in secret[uid]:
            secret[uid].append(core.UNREADABLE)
        if uid not in best:
            order.append(uid)
            best[uid] = (r, text)
        elif len(text) > len(best[uid][1]):
            best[uid] = (best[uid][0], text)
    if seen is not None:
        seen.update(secret)
    order.sort(key=lambda u: (best[u][0].timestamp or 0.0))
    lines = []
    cut = 0
    for uid in order:
        r, text = best[uid]
        if r.role == "user":
            last_user = uid
            cut = len(lines)  # 本文が空で lines に入らない発言でも、ここが今のターンの始まり
        elif r.role == "assistant" and last_user and text.strip() and not r.tool_calls:
            turn_done_after[last_user] = True
        # 規則 R1・R8 の b: recall 自身の過去の結果は、どの版の役割・名前でも対象にしない。
        # 控えのファイルにその印だけが残り、その版が保管から消えていても同じ
        if text.strip() and core.RECALL_COPY not in secret[uid]:
            tool = tool_names.get(uid, "")
            lines.append(core.Line(uid, r.role, tool, float(r.timestamp or 0.0), text, tuple(secret[uid])))
    # 今のターン（最後の本人の発言から後ろ）は探さない。文脈にそのままあるため。
    if last_user and not turn_done_after.get(last_user):
        lines = lines[:cut]
    return lines


def _rows_as_history(rows: list) -> list:
    return [{"message_uid": r.message_uid, "role": r.role, "content": r.content, "timestamp": r.timestamp,
             "_compressed_summary": r.compressed_summary, "tool_name": getattr(r, "tool_name", None),
             "tool_call_id": getattr(r, "tool_call_id", None), "tool_calls": getattr(r, "tool_calls", None)} for r in rows]


def register(ctx: Any) -> None:
    cfg = core.Config.from_mapping(ctx.get_config)
    try:  # 規則 R8 の a: 伏せを外す設定は廃止した。書かれていても無視し、記録に 1 行残す
        if ctx.get_config("recall_redact", None) not in (None, True):
            logger.warning("kohako-hikae: 設定 recall_redact は廃止した（無視する。recall は常に伏せる）")
    except Exception:
        pass

    def post_llm_call(session_id: str = "", conversation_history: Optional[list] = None, **_kw: Any) -> None:
        try:
            if not session_id:
                return
            # 規則 S4・S8: 先に保管の末尾を読む（ターンの途中の圧縮で履歴から外れた発言も拾うため）。
            # 読めなかった回は、履歴からも取らない（例外で下の except へ。その回を丸ごと見送る）
            tail = _rows_as_history(_read_rows(session_id, limit=cfg.scan_tail))
            with _open_store(cfg) as store:
                conv = store.conversation_of(session_id)
                store.scan(conv, conversation_history or [])
                store.scan(conv, tail)
        except core.ProtectionUnknown as e:  # 規則 F3: 取らない・添えない
            logger.warning("kohako-hikae: post_llm_call skipped (秘密の印を確かめられない: %s)", e)
        except Exception:
            logger.warning("kohako-hikae: post_llm_call skipped", exc_info=True)

    def post_compaction(session_id: str = "", old_session_id: str = "", kind: str = "", **_kw: Any) -> None:
        try:
            if not session_id or kind not in cfg.inject_kinds:
                return
            with _open_store(cfg) as store:
                if old_session_id:
                    store.alias(session_id, old_session_id)
                store.mark(store.conversation_of(session_id))
        except core.ProtectionUnknown as e:  # 規則 F3: 取らない・添えない
            logger.warning("kohako-hikae: post_compaction skipped (秘密の印を確かめられない: %s)", e)
        except Exception:
            logger.warning("kohako-hikae: post_compaction skipped", exc_info=True)

    def pre_llm_call(session_id: str = "", conversation_history: Optional[list] = None, **_kw: Any):
        try:
            if not session_id:
                return None
            with _open_store(cfg) as store:
                conv = store.conversation_of(session_id)
                store.scan(conv, conversation_history or [])
                if not store.counters(conv)[2]:
                    return None  # 規則 M3。この後に別の process が印を付けても、この回は添えない（確かめずに添える道を作らない）
                # 規則 S8（添える前の確かめ）: 圧縮の印がある時は、保管の末尾も調べてから添える。
                # 読めない・0 行なら添えず、印は残す（次のターンの開始でもう一度）
                try:
                    tail = _rows_as_history(_read_rows(session_id, limit=cfg.scan_tail))
                    if not tail:
                        raise LookupError("保管の末尾が 0 行")
                    store.scan(conv, tail)
                except core.ProtectionUnknown:
                    raise
                except Exception:
                    logger.warning("kohako-hikae: pre_llm_call attaches nothing (保管の末尾を確かめられない)", exc_info=True)
                    return None
                text = store.take_injection(conv)
            return {"context": text} if text else None
        except core.ProtectionUnknown as e:  # 規則 F3: 取らない・添えない
            logger.warning("kohako-hikae: pre_llm_call skipped (秘密の印を確かめられない: %s)", e)
            return None
        except Exception:
            logger.warning("kohako-hikae: pre_llm_call skipped", exc_info=True)
            return None

    def recall(args: dict, session_id: str = "", **_kw: Any) -> str:
        try:
            args = args or {}
            if not session_id:
                return json.dumps({"error": "会話が特定できない"}, ensure_ascii=False)
            # 規則 R5・R8 の a: 控えのファイルの印は、設定によらず毎回見る。確かめられない時は、何も返さない
            # 規則 R9・R10: 保管の全部の版を hook と同じ判定に通し、新しい身元と印を控えのファイルへ残してから返す
            # （その版が後で保管から消えても伏せ続けるため）。残せなかった回は、何も返さない。
            # ここから下で lines を使う前に return・例外で抜けること
            lines = None
            try:
                import sqlite3
                with _open_store(cfg) as store:
                    try:
                        lines = _lines_for_recall(session_id, cfg, store=store)
                    except (sqlite3.Error, core.ProtectionUnknown):
                        raise  # 控えのファイルの側の失敗（下の except へ）
                    except Exception:
                        logger.warning("kohako-hikae: store not readable", exc_info=True)
                        return json.dumps({"error": "今は保管を開けない。あとでもう一度試す"}, ensure_ascii=False)
            except core.ProtectionUnknown as e:  # 規則 F3・R6
                logger.warning("kohako-hikae: recall refused (秘密の印を確かめられない: %s)", e)
                return json.dumps({"error": "秘密の印を確かめられないので返さない。控えのファイルの確認が要る"}, ensure_ascii=False)
            except Exception:
                logger.warning("kohako-hikae: marks not readable or not kept", exc_info=True)
                return json.dumps({"error": "今は控えを開けない。あとでもう一度試す"}, ensure_ascii=False)
            if lines is None:
                return json.dumps({"error": "今は控えを開けない。あとでもう一度試す"}, ensure_ascii=False)
            if args.get("ref"):
                out = core.open_ref(lines, str(args["ref"]), cfg, around=_int(args.get("around"), 0), page=_int(args.get("page"), 1))
            else:
                roles = [r.strip() for r in str(args.get("roles") or "").split(",") if r.strip()] or None
                out = core.search(lines, str(args.get("query") or ""), cfg, roles=roles, limit=_int(args.get("limit"), 0) or None)
            text = json.dumps(out, ensure_ascii=False)
            try:
                text = ctx.redact_text(text)
            except Exception:
                logger.debug("kohako-hikae: redact_text unavailable", exc_info=True)
            return text
        except Exception:
            logger.warning("kohako-hikae: recall failed", exc_info=True)
            return json.dumps({"error": "recall が失敗した。会話は続けられる"}, ensure_ascii=False)

    ctx.register_hook("post_llm_call", post_llm_call)
    ctx.register_hook("post_compaction", post_compaction)
    ctx.register_hook("pre_llm_call", pre_llm_call)
    ctx.register_tool("recall", TOOLSET, RECALL_SCHEMA, recall,
                      description="今の会話の原文（畳まれた発言と道具の結果を含む）を探して開く")
    logger.info("kohako-hikae: ready (%s)", _self_check())


def _int(value: Any, default: int) -> int:
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def _self_check() -> str:
    """頼っている口があるかを起動時に 1 行で記録する（Hermes の版上げで口が変わった時に気付くため）。"""
    found = []
    for label, probe in (("reader", "persistence_assembly:open_persistence_reader"),
                         ("transcript", "persistence.conversation.messages:TranscriptRead"),
                         ("storage", "plugins.plugin_storage:plugin_data_dir")):
        module, name = probe.split(":")
        try:
            ok = hasattr(__import__(module, fromlist=[name]), name)
        except Exception:
            ok = False
        found.append(f"{label}={'ok' if ok else 'MISSING'}")
    return " ".join(found)
