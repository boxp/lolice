"""BOXP-1198: kohako-location plugin. Expected values come from the spec (vault
Projects/kohako-home/location-spec.md, rules D/E/F and examples 1-23), not from the implementation.
All positions are fictional."""
import asyncio
import importlib.util
import json
import logging
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("kohako_location", Path(__file__).with_name("__init__.py"))
plugin = importlib.util.module_from_spec(spec)
spec.loader.exec_module(plugin)

# now = 2026-12-12 13:06 JST = 04:06 UTC (spec examples)
NOW = 1797048360.0
CAPTURED = int((NOW - 3 * 60 - 50) * 1000)  # 13:02:10 JST
FIX = {"lat": 35.681236, "lon": 139.767125, "accuracy": 25, "capturedAt": CAPTURED}
HOME = "kohako-web-mj0abc12"
EVEN = "kohako-web-evenai-mj0abc12"
VERIFY = "kohako-verify-mj0abc12"


def push(slot="owner", rev=1, state="on", fix=None, failure=None):
    return {"slot": slot, "rev": rev, "state": state, "fix": fix, "failure": failure}


class Request:
    def __init__(self, body, token="good"):
        self._body, self.headers = body, {"Authorization": f"Bearer {token}"}

    async def json(self):
        if isinstance(self._body, Exception):
            raise self._body
        return self._body


class Adapter:
    def _check_auth(self, request):
        return None if request.headers.get("Authorization") == "Bearer good" else "401"


class Ctx:
    def __init__(self):
        self.handlers, self.hooks, self.tools = {}, {}, {}

    def register_platform_handler(self, platform, factory):
        self.handlers[platform] = factory

    def register_hook(self, name, fn):
        self.hooks[name] = fn

    def register_tool(self, name, toolset, schema, handler, **kw):
        self.tools[name] = (toolset, schema, handler, kw)


def post(body, token="good", now=NOW):
    return asyncio.run(plugin._handle(Request(body, token), Adapter(), now=lambda: now))


class Base(unittest.TestCase):
    def setUp(self):
        plugin._slots.clear()
        plugin._time = lambda: NOW

    def read(self, sid, now=NOW):
        return plugin.read_tool({}, session_id=sid, now=lambda: now)


class RegisterTest(Base):
    def test_registers_route_tool_and_gate(self):
        ctx = Ctx()
        plugin.register(ctx)
        self.assertIn("api_server", ctx.handlers)
        self.assertIn("pre_tool_call", ctx.hooks)
        toolset, schema, handler, _ = ctx.tools["kohako_location"]
        self.assertEqual(toolset, "kohako-location")
        self.assertEqual(schema["name"], "kohako_location")
        self.assertEqual(schema["parameters"]["properties"], {})


class RouteTest(Base):
    def test_auth_required(self):
        self.assertEqual(post(push(fix=FIX), token="bad")[0], 401)
        self.assertEqual(plugin._slots, {})

    def test_example_1_stores_unrounded(self):
        self.assertEqual(post(push(fix=FIX)), (200, {"applied": True}))
        self.assertEqual(plugin._slots["owner"]["fix"], FIX)

    def test_invalid_shapes(self):
        bad = [
            "x", {}, {**push(), "extra": 1}, push(slot="evenai"), push(rev=-1), push(rev=True), push(rev=1.5),
            push(state="maybe"), push(state="off", fix=FIX), push(state="unset", fix=FIX),
            push(fix={**FIX, "lat": 91}), push(fix={**FIX, "lon": -181}), push(fix={**FIX, "accuracy": -1}),
            push(fix={**FIX, "lat": float("nan")}), push(fix={**FIX, "extra": 1}), push(fix={**FIX, "capturedAt": "x"}),
            push(failure={"reason": "nope", "at": CAPTURED}), push(state="off", failure={"reason": "denied", "at": CAPTURED}),
            push(failure={"reason": "denied"}),
        ]
        for body in bad:
            with self.subTest(body=body):
                self.assertEqual(post(body)[0], 400)
        self.assertEqual(plugin._slots, {})
        self.assertEqual(post(Exception("bad json"))[0], 400)

    def test_example_23_older_rev_dropped(self):
        post(push(rev=5, fix=FIX))
        self.assertEqual(post(push(rev=4, state="off")), (200, {"applied": False}))
        self.assertEqual(plugin._slots["owner"]["state"], "on")
        # the same rev again is a re-send (accepted, refreshes the 5-minute window)
        self.assertEqual(post(push(rev=5, fix=FIX), now=NOW + 200), (200, {"applied": True}))
        self.assertIn("現在地", self.read(HOME, now=NOW + 400))

    def test_slots_are_separate(self):
        post(push(slot="verifier", fix={**FIX, "lat": 10.123456}))
        self.assertIn("位置なし（今は家から届いていない）", self.read(HOME))
        self.assertIn("緯度10.123456", self.read(VERIFY))

    def test_logs_carry_no_coordinates(self):
        with self.assertLogs(plugin._log, logging.INFO) as logs:
            post(push(fix=FIX))
            self.read(HOME)
        text = "\n".join(logs.output)
        for needle in ("35.68", "139.76", "25", str(CAPTURED)):
            self.assertNotIn(needle, text)


class ToolTest(Base):
    def test_example_2_fresh(self):
        post(push(fix=FIX))
        self.assertEqual(self.read(HOME), "【kohako_location】現在地: 緯度35.681236 経度139.767125（精度 約25m、12/12 13:02 取得・3分前）")

    def test_example_3_even_reads_owner_slot(self):
        post(push(fix=FIX))
        self.assertEqual(self.read(EVEN), self.read(HOME))

    def test_example_4_stale(self):
        later = NOW + 3 * 3600
        post(push(fix=FIX), now=later - 10)
        self.assertEqual(
            self.read(EVEN, now=later),
            "【kohako_location】最後に分かっている位置（現在地とは限らない）: 緯度35.681236 経度139.767125"
            "（精度 約25m、12/12 13:02 取得・3時間3分前。家の画面を開いていた時の位置で、その後の移動は入っていない）")

    def test_fresh_boundary_is_ten_minutes(self):
        post(push(fix=FIX), now=CAPTURED / 1000 + 600)
        self.assertTrue(self.read(HOME, now=CAPTURED / 1000 + 600).startswith("【kohako_location】現在地"))
        post(push(fix=FIX), now=CAPTURED / 1000 + 601)
        self.assertIn("最後に分かっている位置", self.read(HOME, now=CAPTURED / 1000 + 601))

    def test_days_ago(self):
        later = CAPTURED / 1000 + 2 * 86400 + 5
        post(push(fix=FIX), now=later)
        self.assertIn("取得・2日前。", self.read(HOME, now=later))

    def test_example_8_failure_suffix(self):
        post(push(fix=FIX, failure={"reason": "denied", "at": CAPTURED + 60_000}))
        self.assertTrue(self.read(HOME).endswith("。直近の取得は失敗（ブラウザの許可なし）"))
        # a failure older than the fix is not shown
        post(push(rev=2, fix=FIX, failure={"reason": "timeout", "at": CAPTURED - 1}))
        self.assertNotIn("直近の取得は失敗", self.read(HOME))

    def test_no_fix_yet_with_failure(self):
        post(push(failure={"reason": "unsupported", "at": CAPTURED}))
        self.assertEqual(self.read(HOME), "【kohako_location】位置なし（まだ取得なし）。直近の取得は失敗（端末が非対応）")

    def test_example_9_off(self):
        post(push(fix=FIX))
        post(push(rev=2, state="off"))
        self.assertEqual(self.read(HOME), "【kohako_location】位置なし（共有OFF）")
        self.assertIsNone(plugin._slots["owner"]["fix"])

    def test_unset_is_off(self):
        post(push(state="unset"))
        self.assertEqual(self.read(HOME), "【kohako_location】位置なし（共有OFF）")

    def test_example_21_five_minutes_without_push(self):
        post(push(fix=FIX))
        self.assertIn("現在地", self.read(HOME, now=NOW + 300))
        self.assertEqual(self.read(HOME, now=NOW + 301), "【kohako_location】位置なし（今は家から届いていない）")

    def test_example_22_coarse(self):
        post(push(fix={**FIX, "accuracy": 3000}))
        self.assertIn("（精度 約3000m・おおまか、", self.read(HOME))
        post(push(rev=2, fix={**FIX, "accuracy": 1000}))
        self.assertIn("（精度 約1000m、", self.read(HOME))

    def test_example_12_other_sessions_refused(self):
        post(push(fix=FIX))
        post(push(slot="verifier", fix=FIX))
        for sid in ("", None, "kohako-g2-abc12345", "kohako-visit-abc123", "kohako-note-abc123", "kohako-verify-note-abc123",
                    "20261212_010203_abcdef", "cron_abc", "kohako-web-evenai-", "kohako-web-ABC12345", "kohako-web-abc12345-x"):
            with self.subTest(sid=sid):
                out = self.read(sid)
                self.assertEqual(out, "【kohako_location】この会話では位置を読めません")
                self.assertNotIn("35.68", out)


class GateTest(Base):
    def gate(self, sid, tool, args):
        return plugin._gate(tool_name=tool, args=args, session_id=sid, tool_call_id="call_1", turn_id="t")

    def test_tool_refused_outside_its_sessions(self):
        self.assertIsNone(self.gate(HOME, "kohako_location", {}))
        self.assertIsNone(self.gate(EVEN, "kohako_location", {}))
        self.assertIsNone(self.gate(VERIFY, "kohako_location", {}))
        out = self.gate("kohako-g2-abc12345", "kohako_location", {})
        self.assertEqual(out["action"], "block")
        self.assertEqual(self.gate("20261212_010203_abcdef", "kohako_location", {})["action"], "block")

    def test_example_15_even_coordinate_arguments_refused(self):
        post(push(fix=FIX))
        blocked = [{"query": "cafe near 35.6812,139.7671"}, {"url": "https://maps.example/?q=35.681236%2C139.767125"},
                   {"lat": "35.6815"}, {"query": "139.7679 付近"}]
        for args in blocked:
            with self.subTest(args=args):
                out = self.gate(EVEN, "web_search", args)
                self.assertEqual(out["action"], "block")
                self.assertNotIn("35.68", out["message"])
        allowed = [{"query": "東京駅 カフェ"}, {"query": "35.69 地震"}, {"query": "35.6830"}, {"n": 35.6801}, {"query": "139.77"}]
        for args in allowed:
            with self.subTest(args=args):
                self.assertIsNone(self.gate(EVEN, "web_search", args))
        # the home conversation keeps the existing rule (no refusal by this plugin)
        self.assertIsNone(self.gate(HOME, "web_search", blocked[0]))

    def test_expired_slot_is_forgotten_and_not_used_by_the_gate(self):
        post(push(fix=FIX))
        plugin._time = lambda: NOW + 301
        self.assertIsNone(self.gate(EVEN, "web_search", {"query": "35.6812,139.7671"}))
        self.assertNotIn("owner", plugin._slots)

    def test_even_without_stored_fix_passes(self):
        self.assertIsNone(self.gate(EVEN, "web_search", {"query": "35.6812,139.7671"}))
        post(push(fix=FIX))
        post(push(rev=2, state="off"))
        self.assertIsNone(self.gate(EVEN, "web_search", {"query": "35.6812,139.7671"}))

    def test_gate_error_fails_closed_for_even(self):
        post(push(fix=FIX))
        out = plugin._gate(tool_name="web_search", args={"x": Unserializable()}, session_id=EVEN)
        self.assertEqual(out["action"], "block")


class Unserializable:
    def __repr__(self):
        raise RuntimeError("boom")

    __str__ = __repr__


if __name__ == "__main__":
    unittest.main()
