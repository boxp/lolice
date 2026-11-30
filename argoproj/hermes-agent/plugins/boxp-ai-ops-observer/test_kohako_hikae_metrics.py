"""BOXP-853: kohako-hikae usage metrics and turn durations in the observer's metrics.prom.

Expected values come from the vault spec Projects/kohako-hikae/observability-spec.md (O1-O8),
not from the implementation. The hikae.db fixtures are created with the real plugin schema
(plugins/kohako-hikae/core.py _SCHEMA), so a schema change in the copied plugin breaks these tests.
"""
import hashlib
import importlib.util
import json
import os
import re
import sqlite3
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

TMP = tempfile.mkdtemp()
HOME = tempfile.mkdtemp()
os.environ["BOXP_AI_OPS_DIR"] = TMP
os.environ["HERMES_HOME"] = HOME
_spec = importlib.util.spec_from_file_location("ai_ops_observer_hikae", Path(__file__).with_name("__init__.py"))
plugin = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(plugin)

_core_path = Path(__file__).resolve().parent.parent / "kohako-hikae" / "core.py"
_core_spec = importlib.util.spec_from_file_location("kohako_hikae_core_for_test", _core_path)
core = importlib.util.module_from_spec(_core_spec)
sys.modules[_core_spec.name] = core
_core_spec.loader.exec_module(core)

DB = Path(HOME, "plugin-data", "kohako-hikae", "hikae.db")
PLUGIN_DIR = Path(HOME, "plugins", "kohako-hikae")
LOG = Path(HOME, "logs", "agent.log")
SECRET_CONV = "20261130_093000_abcdef12"
SECRET_VALUE = "RX-55731"


def metric(text, name, **labels):
    """Value of one sample, or None when the series is absent (missing, not zero)."""
    want = ",".join(f'{k}="{v}"' for k, v in labels.items())
    pat = re.compile(r"^" + re.escape(name) + (r"\{" + re.escape(want) + r"\}" if want else r"") + r" (\S+)$", re.M)
    m = pat.search(text)
    return None if m is None else float(m.group(1))


def make_db(path=DB):
    path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(path, isolation_level=None)
    for statement in core._SCHEMA.split(";"):
        if statement.strip():
            conn.execute(statement)
    conn.execute(f"PRAGMA user_version={core.SCHEMA_VERSION}")
    return conn


def fill(conn):
    rows = [(SECRET_CONV, "ID", "注文", SECRET_VALUE, "u1"), (SECRET_CONV, "決定", "店", "駅前", "u2"),
            ("conv-b", "ID", "部屋", "301", "u3")]
    for c, k, l, v, u in rows:
        conn.execute("INSERT INTO obs VALUES(?,?,?,?,?,1.0,1,1,1,'')", (c, k, l, v, u))
    conn.execute("INSERT INTO taint VALUES(?,?,?,1.0)", (SECRET_CONV, "u9", "暗証"))
    for uid in ("u1", "u2", "u3", "u9"):
        conn.execute("INSERT INTO seen VALUES(?,?,?)", (uid, "user", ""))
    conn.execute("INSERT INTO alias VALUES(?,?)", ("session-x", SECRET_CONV))
    conn.execute("INSERT INTO mark VALUES(?,1,2,1)", (SECRET_CONV,))
    conn.execute("INSERT INTO mark VALUES(?,0,1,1)", ("conv-b",))
    conn.execute("INSERT INTO todo VALUES('a',3,2)")
    conn.execute("INSERT INTO todo VALUES('b',4,4)")


def reset_state():
    plugin._hikae_state.clear()
    plugin._hikae_state_loaded = False
    plugin._dur_state_reset()
    plugin._ledger_offsets.clear()
    plugin._ledger_counts.update(by_type={}, run_finished={}, malformed=0, last_emit=0)
    plugin._ledger_state_loaded = False


class HikaeStoreTests(unittest.TestCase):
    def setUp(self):
        for d in (Path(TMP), Path(HOME)):
            for p in sorted(d.rglob("*"), reverse=True):
                p.rmdir() if p.is_dir() else p.unlink()
        reset_state()

    def text(self):
        return plugin._kohako_hikae_text()

    def test_absent_store_is_missing_not_zero(self):
        t = self.text()
        self.assertEqual(metric(t, "kohako_hikae_installed"), 0)
        self.assertEqual(metric(t, "kohako_hikae_store_present"), 0)
        self.assertEqual(metric(t, "kohako_hikae_store_read_ok", reason="absent"), 0)
        self.assertIsNone(metric(t, "kohako_hikae_store_rows", table="obs"))
        self.assertIsNone(metric(t, "kohako_hikae_injections_pending"))
        self.assertIsNone(metric(t, "kohako_hikae_store_bytes"))
        self.assertFalse(DB.exists())  # O2: never created

    def test_installed_needs_all_three_files(self):
        PLUGIN_DIR.mkdir(parents=True)
        for n in ("plugin.yaml", "__init__.py"):
            (PLUGIN_DIR / n).write_text("x")
        self.assertEqual(metric(self.text(), "kohako_hikae_installed"), 0)
        (PLUGIN_DIR / "core.py").write_text("x")
        self.assertEqual(metric(self.text(), "kohako_hikae_installed"), 1)

    def test_counts_from_real_schema(self):
        conn = make_db()
        fill(conn)
        conn.close()
        t = self.text()
        self.assertEqual(metric(t, "kohako_hikae_store_present"), 1)
        self.assertEqual(metric(t, "kohako_hikae_store_read_ok", reason="ok"), 1)
        for table, n in (("obs", 3), ("taint", 1), ("seen", 4), ("alias", 1), ("mark", 2)):
            self.assertEqual(metric(t, "kohako_hikae_store_rows", table=table), n, table)
        self.assertEqual(metric(t, "kohako_hikae_conversations"), 2)
        self.assertEqual(metric(t, "kohako_hikae_injections_pending"), 1)
        self.assertEqual(metric(t, "kohako_hikae_repack_pending"), 1)
        self.assertEqual(metric(t, "kohako_hikae_compactions_total"), 3)
        self.assertEqual(metric(t, "kohako_hikae_injections_total"), 2)
        self.assertEqual(metric(t, "kohako_hikae_store_bytes"), DB.stat().st_size)
        self.assertEqual(metric(t, "kohako_hikae_store_modified_timestamp_seconds"), int(DB.stat().st_mtime))
        self.assertGreaterEqual(metric(t, "kohako_hikae_store_read_seconds"), 0)

    def test_no_identifiers_or_values(self):  # O1
        conn = make_db()
        fill(conn)
        conn.close()
        t = self.text()
        for word in (SECRET_CONV, SECRET_VALUE, "暗証", "session-x", "駅前", "conv-b", "u1"):
            self.assertNotIn(word, t)
        labels = set(re.findall(r'(\w+)="([^"]*)"', t))
        allowed = {("table", x) for x in ("obs", "taint", "seen", "alias", "mark")} | \
                  {("reason", x) for x in ("ok", "absent", "busy", "wal", "layout", "error")} | \
                  {("level", x) for x in ("INFO", "WARNING", "ERROR", "CRITICAL")} | \
                  {("state", x) for x in ("ok", "degraded")}
        self.assertLessEqual(labels, allowed)

    def test_reading_does_not_change_the_file(self):  # O2
        conn = make_db()
        fill(conn)
        conn.close()
        before = (hashlib.sha256(DB.read_bytes()).hexdigest(), DB.stat().st_mtime_ns)
        self.text()
        self.assertEqual(before, (hashlib.sha256(DB.read_bytes()).hexdigest(), DB.stat().st_mtime_ns))
        self.assertEqual(sorted(p.name for p in DB.parent.iterdir()), ["hikae.db"])

    def test_monotonic_totals_survive_eviction(self):  # O4
        conn = make_db()
        fill(conn)
        self.assertEqual(metric(self.text(), "kohako_hikae_compactions_total"), 3)
        conn.execute("DELETE FROM mark WHERE conversation_id='conv-b'")  # cap evicts a conversation
        t = self.text()
        self.assertEqual(metric(t, "kohako_hikae_compactions_total"), 3)
        self.assertEqual(metric(t, "kohako_hikae_injections_total"), 2)
        conn.execute("UPDATE mark SET compactions=compactions+1, injections=injections+1, pending=0")
        t = self.text()
        self.assertEqual(metric(t, "kohako_hikae_compactions_total"), 4)
        self.assertEqual(metric(t, "kohako_hikae_injections_total"), 3)
        self.assertEqual(metric(t, "kohako_hikae_injections_pending"), 0)
        conn.close()
        # a new metrics owner resumes from the persisted state (no reset, no re-count)
        plugin._hikae_state.clear()
        plugin._hikae_state_loaded = False
        self.assertEqual(metric(self.text(), "kohako_hikae_compactions_total"), 4)

    def test_eviction_and_new_work_in_one_pass_do_not_cancel(self):  # O4 example
        conn = make_db()
        fill(conn)  # SECRET_CONV c=2 i=1, conv-b c=1 i=1 -> 3 / 2
        self.assertEqual(metric(self.text(), "kohako_hikae_compactions_total"), 3)
        # between two passes: conv-b is evicted and the other conversation is compacted and given notes
        conn.execute("DELETE FROM mark WHERE conversation_id='conv-b'")
        conn.execute("UPDATE mark SET compactions=compactions+1, injections=injections+1")
        t = self.text()
        self.assertEqual(metric(t, "kohako_hikae_compactions_total"), 4)
        self.assertEqual(metric(t, "kohako_hikae_injections_total"), 3)
        # a conversation that appears anew counts all of its value; the evicted one subtracts nothing
        conn.execute("INSERT INTO mark VALUES('conv-c',0,2,2)")
        conn.execute("DELETE FROM mark WHERE conversation_id=?", (SECRET_CONV,))
        t = self.text()
        self.assertEqual(metric(t, "kohako_hikae_compactions_total"), 6)
        self.assertEqual(metric(t, "kohako_hikae_injections_total"), 5)
        conn.close()
        # the per-conversation values stay in memory: nothing about a conversation is in the state file
        saved = Path(TMP, "kohako-hikae-state.json").read_text()
        for word in (SECRET_CONV, "conv-b", "conv-c"):
            self.assertNotIn(word, saved)
        self.assertNotIn(hashlib.sha256(SECRET_CONV.encode()).hexdigest()[:12], saved)
        self.assertLess(len(saved), 400)

    def test_restart_does_not_guess_from_the_saved_sum(self):  # O4 restart example
        conn = make_db()
        fill(conn)  # 3 / 2
        before = time.time()
        t = self.text()
        self.assertEqual(metric(t, "kohako_hikae_compactions_total"), 3)
        since = metric(t, "kohako_hikae_counted_since_timestamp_seconds")
        self.assertIsNotNone(since)
        self.assertGreaterEqual(since, int(before))
        self.assertEqual(metric(self.text(), "kohako_hikae_counted_since_timestamp_seconds"), since)
        # while the observer is down: conv-b (c=1 i=1) is evicted and the other gains c+1 i+1.
        # The saved sum does not move (3 -> 3), so the gap cannot be told from "nothing happened".
        conn.execute("DELETE FROM mark WHERE conversation_id='conv-b'")
        conn.execute("UPDATE mark SET compactions=compactions+1, injections=injections+1")
        plugin._hikae_state.clear()
        plugin._hikae_state_loaded = False
        plugin._hikae_marks = None
        time.sleep(1.1)
        t = self.text()
        # the gap is not added as a guess; the counter does not go back either
        self.assertEqual(metric(t, "kohako_hikae_compactions_total"), 3)
        self.assertEqual(metric(t, "kohako_hikae_injections_total"), 2)
        # counting restarts here: windows from before this moment are missing on the dashboard
        restarted = metric(t, "kohako_hikae_counted_since_timestamp_seconds")
        self.assertGreater(restarted, since)
        # from the new baseline on, each conversation's gain is exact again
        conn.execute("INSERT INTO mark VALUES('conv-c',0,2,2)")
        conn.execute("DELETE FROM mark WHERE conversation_id=?", (SECRET_CONV,))
        t = self.text()
        self.assertEqual(metric(t, "kohako_hikae_compactions_total"), 5)
        self.assertEqual(metric(t, "kohako_hikae_injections_total"), 4)
        self.assertEqual(metric(t, "kohako_hikae_counted_since_timestamp_seconds"), restarted)
        conn.close()
        self.assertNotIn("counted_since", Path(TMP, "kohako-hikae-state.json").read_text())

    def test_failed_read_restarts_counting(self):  # O4 read-failure example
        conn = make_db()
        fill(conn)  # 3 / 2
        t = self.text()
        since = metric(t, "kohako_hikae_counted_since_timestamp_seconds")
        # a pass that cannot read the store (here: a leftover -wal sibling)
        wal = Path(str(DB) + "-wal")
        wal.write_bytes(b"")
        t = self.text()
        self.assertEqual(metric(t, "kohako_hikae_store_read_ok", reason="wal"), 0)
        # meanwhile conv-b gains and is evicted, and the other conversation gains: conv-b's gain is lost
        conn.execute("UPDATE mark SET compactions=compactions+1, injections=injections+1")
        conn.execute("DELETE FROM mark WHERE conversation_id='conv-b'")
        conn.close()
        wal.unlink()
        time.sleep(1.1)
        t = self.text()
        # not an under-count presented as exact: nothing is guessed and counting restarts here,
        # so windows reaching back over the failed pass are missing on the dashboard
        self.assertEqual(metric(t, "kohako_hikae_compactions_total"), 3)
        self.assertEqual(metric(t, "kohako_hikae_injections_total"), 2)
        self.assertGreater(metric(t, "kohako_hikae_counted_since_timestamp_seconds"), since)

    def test_unread_store_has_no_counted_since(self):  # O3
        self.assertIsNone(metric(self.text(), "kohako_hikae_counted_since_timestamp_seconds"))

    def test_busy_store_is_missing_and_bounded(self):  # O2, O3
        conn = make_db()
        fill(conn)
        conn.execute("BEGIN EXCLUSIVE")
        start = time.monotonic()
        t = self.text()
        self.assertLess(time.monotonic() - start, 2.0)
        conn.execute("ROLLBACK")
        conn.close()
        self.assertEqual(metric(t, "kohako_hikae_store_read_ok", reason="busy"), 0)
        self.assertIsNone(metric(t, "kohako_hikae_store_rows", table="obs"))
        self.assertIsNone(metric(t, "kohako_hikae_compactions_total"))
        self.assertEqual(metric(t, "kohako_hikae_store_present"), 1)

    def test_wal_store_is_not_opened(self):  # O2
        conn = make_db()
        conn.execute("PRAGMA journal_mode=WAL")
        conn.close()
        names = sorted(p.name for p in DB.parent.iterdir())
        t = self.text()
        self.assertEqual(metric(t, "kohako_hikae_store_read_ok", reason="wal"), 0)
        self.assertEqual(sorted(p.name for p in DB.parent.iterdir()), names)

    def test_wal_sibling_is_not_opened(self):
        conn = make_db()
        conn.close()
        Path(str(DB) + "-wal").write_bytes(b"")
        self.assertEqual(metric(self.text(), "kohako_hikae_store_read_ok", reason="wal"), 0)

    def test_other_layout_is_missing(self):
        DB.parent.mkdir(parents=True)
        conn = sqlite3.connect(DB)
        conn.execute("CREATE TABLE other(x)")
        conn.close()
        t = self.text()
        self.assertEqual(metric(t, "kohako_hikae_store_read_ok", reason="layout"), 0)
        self.assertIsNone(metric(t, "kohako_hikae_store_rows", table="obs"))

    def test_hikae_failure_keeps_existing_metrics(self):  # O8
        with patch.object(plugin, "_kohako_hikae_text", side_effect=RuntimeError("boom")):
            t = plugin._metrics_text()
        self.assertIn("ai_ops_hermes_info{", t)
        self.assertIn("ai_ops_hermes_turns_finished_total{", t)


def log_line(level, name, msg, tag=""):
    return f"2026-11-30 01:00:00,123 {level}{tag} {name}: {msg}\n"


class HikaeLogTests(unittest.TestCase):
    def setUp(self):
        for d in (Path(TMP), Path(HOME)):
            for p in sorted(d.rglob("*"), reverse=True):
                p.rmdir() if p.is_dir() else p.unlink()
        reset_state()
        LOG.parent.mkdir(parents=True)

    def test_levels_ready_and_other_loggers(self):  # O5
        LOG.write_text(
            log_line("INFO", "kohako_hikae", "kohako-hikae: ready (reader=ok transcript=ok storage=ok)")
            + log_line("INFO", "kohako_hikae", "kohako-hikae: ready (reader=ok transcript=ng storage=ok)")
            + log_line("WARNING", "kohako_hikae", "kohako-hikae: post_llm_call skipped", " [20261130_1]")
            + log_line("ERROR", "kohako_hikae", "kohako-hikae: recall failed")
            + log_line("INFO", "gateway.run", "said kohako_hikae: something")
            + "Traceback line kohako_hikae: not a record\n"
            + "2026-11-30 01:00:00,123 WARNING kohako_hikae: partial")
        t = plugin._kohako_hikae_text()
        self.assertEqual(metric(t, "kohako_hikae_log_read_ok"), 1)
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="INFO"), 2)
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="WARNING"), 1)
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="ERROR"), 1)
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="CRITICAL"), 0)
        self.assertEqual(metric(t, "kohako_hikae_ready_total", state="ok"), 1)
        self.assertEqual(metric(t, "kohako_hikae_ready_total", state="degraded"), 1)
        self.assertNotIn("recall failed", t)
        self.assertNotIn("20261130_1", t)
        with open(LOG, "a") as fh:  # the partial line completes
            fh.write(" now\n")
        t = plugin._kohako_hikae_text()
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="WARNING"), 2)
        t = plugin._kohako_hikae_text()  # nothing new: not counted again
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="WARNING"), 2)

    def test_rotation_reads_rest_of_old_file(self):  # O5
        LOG.write_text(log_line("WARNING", "kohako_hikae", "a"))
        plugin._kohako_hikae_text()
        with open(LOG, "a") as fh:
            fh.write(log_line("WARNING", "kohako_hikae", "b"))
        os.replace(LOG, str(LOG) + ".1")
        LOG.write_text(log_line("ERROR", "kohako_hikae", "c"))
        t = plugin._kohako_hikae_text()
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="WARNING"), 2)
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="ERROR"), 1)
        # a new owner resumes the offsets: nothing counted twice
        plugin._hikae_state.clear()
        plugin._hikae_state_loaded = False
        t = plugin._kohako_hikae_text()
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="WARNING"), 2)

    def test_rotation_with_large_unread_rest_finishes_old_file_first(self):  # O5
        LOG.write_text(log_line("WARNING", "kohako_hikae", "a"))
        plugin._kohako_hikae_text()
        with open(LOG, "a") as fh:
            for _ in range(5):
                fh.write(log_line("WARNING", "kohako_hikae", "b"))
        os.replace(LOG, str(LOG) + ".1")
        LOG.write_text(log_line("ERROR", "kohako_hikae", "c"))
        one = len(log_line("WARNING", "kohako_hikae", "b").encode())
        saved = plugin._LOG_READ_MAX
        plugin._LOG_READ_MAX = 2 * one  # the old file's rest is larger than one pass may read
        try:
            oks = []
            for _ in range(5):
                t = plugin._kohako_hikae_text()
                oks.append(metric(t, "kohako_hikae_log_read_ok"))
        finally:
            plugin._LOG_READ_MAX = saved
        # O5: while behind (and on the pass that counts the late rest) the pass is a gap, not "ok"
        self.assertEqual(oks, [0, 0, 0, 1, 1])
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="WARNING"), 6)
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="ERROR"), 1)

    def test_two_rotations_read_the_middle_file_too(self):  # O5: no rotated file is skipped
        LOG.write_text(log_line("WARNING", "kohako_hikae", "a"))
        plugin._kohako_hikae_text()
        with open(LOG, "a") as fh:
            fh.write(log_line("WARNING", "kohako_hikae", "b"))
        os.replace(LOG, str(LOG) + ".1")
        LOG.write_text(log_line("ERROR", "kohako_hikae", "c"))  # never seen before the next rotation
        os.replace(str(LOG) + ".1", str(LOG) + ".2")
        os.replace(LOG, str(LOG) + ".1")
        LOG.write_text(log_line("CRITICAL", "kohako_hikae", "d"))
        t = plugin._kohako_hikae_text()
        self.assertEqual(metric(t, "kohako_hikae_log_read_ok"), 1)
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="WARNING"), 2)
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="ERROR"), 1)
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="CRITICAL"), 1)

    def test_two_rotations_with_large_rest_keep_order(self):  # O5: chunked, still nothing skipped
        LOG.write_text(log_line("WARNING", "kohako_hikae", "a"))
        plugin._kohako_hikae_text()
        one = len(log_line("WARNING", "kohako_hikae", "b").encode())
        with open(LOG, "a") as fh:
            for _ in range(3):
                fh.write(log_line("WARNING", "kohako_hikae", "b"))
        os.replace(LOG, str(LOG) + ".1")
        LOG.write_text(log_line("ERROR", "kohako_hikae", "c") * 3)
        os.replace(str(LOG) + ".1", str(LOG) + ".2")
        os.replace(LOG, str(LOG) + ".1")
        LOG.write_text(log_line("CRITICAL", "kohako_hikae", "d"))
        saved = plugin._LOG_READ_MAX
        plugin._LOG_READ_MAX = 2 * one
        try:
            oks = []
            for _ in range(8):
                t = plugin._kohako_hikae_text()
                oks.append(metric(t, "kohako_hikae_log_read_ok"))
        finally:
            plugin._LOG_READ_MAX = saved
        self.assertEqual(oks[-1], 1)
        self.assertIn(0, oks[:-1])  # behind passes are gaps
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="WARNING"), 4)
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="ERROR"), 3)
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="CRITICAL"), 1)

    def test_current_log_larger_than_one_pass_is_a_gap_until_caught_up(self):  # O3, O5
        LOG.write_text(log_line("WARNING", "kohako_hikae", "a"))
        plugin._kohako_hikae_text()
        one = len(log_line("ERROR", "kohako_hikae", "b").encode())
        with open(LOG, "a") as fh:
            fh.write(log_line("ERROR", "kohako_hikae", "b") * 5)
        saved = plugin._LOG_READ_MAX
        plugin._LOG_READ_MAX = 2 * one
        try:
            oks = []
            for _ in range(5):
                t = plugin._kohako_hikae_text()
                oks.append(metric(t, "kohako_hikae_log_read_ok"))
                if oks[-1] == 0:  # unread errors remain: absent, never a 0 that reads as "none"
                    self.assertIsNone(metric(t, "kohako_hikae_log_lines_total", level="ERROR"))
                plugin._hikae_state.clear()  # a new owner resumes "behind" from the state file
                plugin._hikae_state_loaded = False
        finally:
            plugin._LOG_READ_MAX = saved
        self.assertEqual(oks, [0, 0, 0, 1, 1])
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="ERROR"), 5)

    def test_rotated_file_gone_is_a_gap(self):  # O3, O5: lost lines are not "read ok"
        LOG.write_text(log_line("WARNING", "kohako_hikae", "a"))
        plugin._kohako_hikae_text()
        with open(LOG, "a") as fh:
            fh.write(log_line("WARNING", "kohako_hikae", "b"))
        os.replace(LOG, str(LOG) + ".9")  # beyond the rotations we follow
        LOG.write_text(log_line("ERROR", "kohako_hikae", "c"))
        t = plugin._kohako_hikae_text()
        self.assertEqual(metric(t, "kohako_hikae_log_read_ok"), 0)
        self.assertIsNone(metric(t, "kohako_hikae_log_lines_total", level="ERROR"))
        t = plugin._kohako_hikae_text()  # the new file was still counted; the next pass is ok again
        self.assertEqual(metric(t, "kohako_hikae_log_read_ok"), 1)
        self.assertEqual(metric(t, "kohako_hikae_log_lines_total", level="ERROR"), 1)

    def test_truncated_log_is_a_gap(self):  # O3: lines between the offset and the truncation are lost
        LOG.write_text(log_line("WARNING", "kohako_hikae", "a") * 3)
        plugin._kohako_hikae_text()
        LOG.write_text(log_line("ERROR", "kohako_hikae", "c"))  # same inode, shorter
        t = plugin._kohako_hikae_text()
        self.assertEqual(metric(t, "kohako_hikae_log_read_ok"), 0)

    def test_missing_log_is_missing(self):
        LOG.parent.rmdir()
        t = plugin._kohako_hikae_text()
        self.assertEqual(metric(t, "kohako_hikae_log_read_ok"), 0)
        # unreadable log: the counter is absent (missing), never a 0 that reads as "no anomalies"
        for lv in ("INFO", "WARNING", "ERROR", "CRITICAL"):
            self.assertIsNone(metric(t, "kohako_hikae_log_lines_total", level=lv))
        # the start self-check is counted from agent.log too: absent as well, not "0 degraded"
        for st in ("ok", "degraded"):
            self.assertIsNone(metric(t, "kohako_hikae_ready_total", state=st))


def ev(kind, at, task="conv-1", run=None, status=None):
    e = {"event_type": kind, "occurred_at": at, "task_id": task}
    if run:
        e["run_id"] = run
    if status:
        e["status"] = status
    return json.dumps(e) + "\n"


class TurnDurationTests(unittest.TestCase):
    def setUp(self):
        for p in sorted(Path(TMP).rglob("*"), reverse=True):
            p.rmdir() if p.is_dir() else p.unlink()
        reset_state()
        Path(TMP, "ledger").mkdir()

    def bucket(self, t, status, le):
        return metric(t, "ai_ops_hermes_turn_duration_seconds_bucket", status=status, le=le)

    def test_pairs_by_run_id(self):  # O6
        Path(TMP, "ledger", "events-2026-11-30.jsonl").write_text(
            ev("run.started", "2026-11-30T10:00:00.000000Z", run="r1")
            + ev("run.finished", "2026-11-30T10:00:33.000000Z", run="r1", status="succeeded")
            + ev("run.started", "2026-11-30T11:00:00.000000Z", run="r2")
            + ev("run.finished", "2026-11-30T11:02:00.000000Z", run="r2", status="interrupted")
            + ev("run.finished", "2026-11-30T11:03:00.000000Z", status="failed")  # start not seen
            + ev("run.started", "2026-11-30T12:00:00.000000Z", task="conv-2", run="r1")  # same run id, other task
            + ev("run.finished", "2026-11-30T11:59:00.000000Z", task="conv-2", run="r1", status="failed"))  # negative
        t = plugin._metrics_text()
        self.assertEqual(self.bucket(t, "succeeded", "30"), 0)
        self.assertEqual(self.bucket(t, "succeeded", "45"), 1)
        self.assertEqual(self.bucket(t, "succeeded", "+Inf"), 1)
        self.assertEqual(metric(t, "ai_ops_hermes_turn_duration_seconds_sum", status="succeeded"), 33)
        self.assertEqual(metric(t, "ai_ops_hermes_turn_duration_seconds_count", status="succeeded"), 1)
        self.assertEqual(self.bucket(t, "interrupted", "90"), 0)
        self.assertEqual(self.bucket(t, "interrupted", "120"), 1)
        self.assertEqual(metric(t, "ai_ops_hermes_turn_duration_seconds_count", status="failed"), 0)
        self.assertEqual(metric(t, "ai_ops_hermes_turn_duration_seconds_count", status="unknown"), 0)
        labels = {k for l in t.splitlines() if l.startswith("ai_ops_hermes_turn_duration")
                  for k, _ in re.findall(r'(\w+)="([^"]*)"', l)}
        self.assertEqual(labels, {"status", "le"})

    def test_start_and_finish_in_different_passes_and_owners(self):  # O6
        f = Path(TMP, "ledger", "events-2026-11-30.jsonl")
        f.write_text(ev("run.started", "2026-11-30T23:59:50.000000Z", run="r9"))
        plugin._metrics_text()
        reset_state()  # owner change
        Path(TMP, "ledger", "events-2026-12-01.jsonl").write_text(
            ev("run.finished", "2026-12-01T00:00:05.000000Z", run="r9", status="succeeded"))
        t = plugin._metrics_text()
        self.assertEqual(metric(t, "ai_ops_hermes_turn_duration_seconds_sum", status="succeeded"), 15)
        t = plugin._metrics_text()  # not counted twice
        self.assertEqual(metric(t, "ai_ops_hermes_turn_duration_seconds_count", status="succeeded"), 1)

    def test_state_file_keeps_no_identifiers(self):  # O1: offsets and numbers only, no task/run IDs
        Path(TMP, "ledger", "events-2026-11-30.jsonl").write_text(
            ev("run.started", "2026-11-30T10:00:00.000000Z", task="conv-secret-77", run="run-secret-88")
            + ev("run.started", "2026-11-30T10:00:01.000000Z", task="conv-secret-78", run="run-secret-89")
            + ev("run.finished", "2026-11-30T10:00:09.000000Z", task="conv-secret-78", run="run-secret-89",
                 status="succeeded"))
        plugin._metrics_text()
        raw = Path(TMP, "turn-duration-state.json").read_text()
        for word in ("conv-secret", "run-secret", "secret-77", "secret-88"):
            self.assertNotIn(word, raw)
        reset_state()  # owner change: the still-open turn is found again from the ledger
        with Path(TMP, "ledger", "events-2026-11-30.jsonl").open("a") as fh:
            fh.write(ev("run.finished", "2026-11-30T10:00:20.000000Z", task="conv-secret-77", run="run-secret-88",
                        status="succeeded"))
        t = plugin._metrics_text()
        self.assertEqual(metric(t, "ai_ops_hermes_turn_duration_seconds_count", status="succeeded"), 2)
        self.assertEqual(metric(t, "ai_ops_hermes_turn_duration_seconds_sum", status="succeeded"), 28)

    def test_backfill_when_histogram_starts(self):  # O6
        f = Path(TMP, "ledger", "events-2026-11-30.jsonl")
        f.write_text(ev("run.started", "2026-11-30T10:00:00.000000Z", run="r1")
                     + ev("run.finished", "2026-11-30T10:00:10.000000Z", run="r1", status="succeeded"))
        plugin._metrics_text()
        Path(TMP, "turn-duration-state.json").unlink()  # state written before the histogram existed
        reset_state()
        t = plugin._metrics_text()
        self.assertEqual(metric(t, "ai_ops_hermes_turn_duration_seconds_count", status="succeeded"), 1)
        self.assertEqual(metric(t, "ai_ops_hermes_events_total", event_type="run.started"), 1)  # not re-counted

    def test_over_one_day_is_ignored_and_pending_bounded(self):
        lines = ev("run.started", "2026-11-28T10:00:00.000000Z", run="old") + \
            ev("run.finished", "2026-11-30T10:00:00.000000Z", run="old", status="succeeded")
        lines += "".join(ev("run.started", "2026-11-30T10:00:00.000000Z", run=f"p{i}") for i in range(2100))
        Path(TMP, "ledger", "events-2026-11-30.jsonl").write_text(lines)
        t = plugin._metrics_text()
        self.assertEqual(metric(t, "ai_ops_hermes_turn_duration_seconds_count", status="succeeded"), 0)
        self.assertLessEqual(len(plugin._dur_state["pending"]), 2048)


if __name__ == "__main__":
    unittest.main()
