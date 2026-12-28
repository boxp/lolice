"""BOXP-1304: kohako-phone-relay plugin. Expected values come from the spec (vault
Projects/kohako-android-relay/relay-spec.md, "コハコの道具" and examples P1-P6), not from the implementation.
Ids, queries and results are fictional."""
import importlib.util
import json
import logging
import os
import unittest
from pathlib import Path
from unittest import mock

spec = importlib.util.spec_from_file_location("kohako_phone_relay", Path(__file__).with_name("__init__.py"))
plugin = importlib.util.module_from_spec(spec)
spec.loader.exec_module(plugin)

HOME = "kohako-web-mj0abc12"
EVEN = "kohako-web-evenai-mj0abc12"
KEY = "test-api-key-not-real"
RID = "req-0123456789ab"
QUERY = "夜に駆ける"
STATUS_RESULT = {"battery": 80, "charging": True, "powerSave": False, "volume": {"music": 7, "max": 15},
                 "ringer": "normal", "dnd": False, "screenOn": True, "locked": False, "network": "wifi",
                 "freeGb": 12.5}


class Ctx:
    def __init__(self):
        self.hooks, self.tools = {}, {}

    def register_hook(self, name, fn):
        self.hooks[name] = fn

    def register_tool(self, name, toolset, schema, handler, **kw):
        self.tools[name] = (toolset, schema, handler, kw)


class Fake:
    """Stands in for the HTTP call: answers from a list in order (the last one repeats); records the bodies."""

    def __init__(self, *answers):
        self.answers, self.bodies = list(answers), []

    def __call__(self, request):
        self.bodies.append(json.loads(request.data.decode("utf-8")))
        self.headers = dict(request.header_items())
        self.url = request.full_url
        status, body = self.answers.pop(0) if len(self.answers) > 1 else self.answers[0]
        if isinstance(body, Exception):
            raise body
        return status, json.dumps(body, ensure_ascii=False).encode()


def req(state, verb="status", **kw):
    return {"id": RID, "verb": verb, "origin": "kohako", "state": state, "createdAt": "2026-12-18T00:00:00.000Z", **kw}


class Base(unittest.TestCase):
    def setUp(self):
        env = mock.patch.dict(os.environ, {"API_SERVER_KEY": KEY}, clear=False)
        env.start()
        self.addCleanup(env.stop)
        os.environ.pop("KOHAKO_BFF_URL", None)
        sleep = mock.patch.object(plugin, "_sleep", lambda s: None)
        sleep.start()
        self.addCleanup(sleep.stop)
        self.clock = [0.0]
        mono = mock.patch.object(plugin, "_monotonic", lambda: self.clock[0])
        mono.start()
        self.addCleanup(mono.stop)

    def use(self, *answers):
        fake = Fake(*answers)
        p = mock.patch.object(plugin, "_open", fake)
        p.start()
        self.addCleanup(p.stop)
        return fake

    def call(self, args, session=HOME):
        return plugin.relay_tool(args, session_id=session)


class Register(Base):
    def test_registers_tool_and_gate(self):
        ctx = Ctx()
        plugin.register(ctx)
        self.assertIn("kohako_phone_relay", ctx.tools)
        self.assertEqual(ctx.tools["kohako_phone_relay"][0], "kohako-phone-relay")
        self.assertIn("pre_tool_call", ctx.hooks)


class P1Status(Base):
    def test_status_done_line(self):
        fake = self.use((201, {"id": RID, "state": "pending"}), (200, req("running")),
                        (200, req("done", result=STATUS_RESULT)))
        text = self.call({"verb": "status"})
        self.assertIn("電池 80%（充電中）・音量 7/15・通常・Wi-Fi・空き 12.5 GB", text)
        self.assertEqual(fake.bodies[0], {"sessionId": HOME, "op": "create", "verb": "status", "args": {}})
        self.assertEqual(fake.bodies[1], {"sessionId": HOME, "op": "get", "id": RID})
        self.assertEqual(fake.headers.get("Authorization"), f"Bearer {KEY}")
        self.assertTrue(fake.url.endswith("/internal/v1/phone-relay"))

    def test_media_done(self):
        fake = self.use((201, {"id": RID, "state": "pending"}),
                        (200, req("done", verb="media", result={"sent": True, "musicActive": False})))
        self.assertIn("スマホに送りました（音楽は止まっています）", self.call({"verb": "media", "action": "pause"}))
        self.assertEqual(fake.bodies[0]["args"], {"action": "pause"})

    def test_outcomes(self):
        for state, extra, want in (
                ("refused", {"reason": "device_stopped"}, "スマホ側で止まっています"),
                ("refused", {"reason": "unsupported"}, "スマホでは実行できませんでした"),
                ("expired", {}, "スマホに届きませんでした（つながっていないかもしれません）"),
                ("unknown", {}, "スマホから返事がありませんでした（結果不明）"),
                ("cancelled", {}, "取り消しました")):
            with self.subTest(state=state):
                self.use((201, {"id": RID, "state": "pending"}), (200, req(state, **extra)))
                self.assertIn(want, self.call({"verb": "status"}))


class P2Search(Base):
    def test_search_waits_for_owner(self):
        fake = self.use((201, {"id": RID, "state": "awaiting"}))
        text = self.call({"verb": "search", "query": f"  {QUERY} "})
        self.assertIn("家の画面の設定『スマホ中継』で許可してください", text)
        self.assertIn(f"id={RID} で後から確かめられます", text)
        self.assertEqual(len(fake.bodies), 1)  # no polling
        self.assertEqual(fake.bodies[0]["args"], {"query": QUERY})

    def test_check_awaiting_by_id(self):
        self.use((200, req("awaiting", verb="search")))
        self.assertIn("まだ家の画面で許可されていません", self.call({"id": RID}))

    def test_search_done(self):
        self.use((200, req("done", verb="search", result={"notified": True})))
        self.assertIn("スマホに YouTube Music の検索を開く通知を出しました", self.call({"id": RID}))


class P3Session(Base):
    def test_other_sessions_refused_without_bff(self):
        fake = self.use((201, {"id": RID, "state": "pending"}))
        for sid in ("kohako-verify-mj0abc12", "kohako-web-evenai-", "kohako-web-evenai-MJ0ABC12", EVEN + "-x",
                    "kohako-verify-evenai-mj0abc12", "kohako-g2-mj0abc12", "", None, 1):
            with self.subTest(sid=sid):
                self.assertIn("この会話ではスマホに頼めません", self.call({"verb": "status"}, session=sid))
        self.assertEqual(fake.bodies, [])

    def test_gate(self):
        gate = plugin._gate
        self.assertIsNone(gate(tool_name="kohako_phone_relay", args={}, session_id=HOME))
        self.assertIsNone(gate(tool_name="other", args={}, session_id="kohako-verify-mj0abc12"))
        self.assertEqual(gate(tool_name="kohako_phone_relay", args={}, session_id="kohako-verify-mj0abc12")["action"],
                         "block")


class P4Args(Base):
    def test_invalid_args_not_sent(self):
        fake = self.use((201, {"id": RID, "state": "pending"}))
        for args in ({"verb": "media"}, {"verb": "media", "action": "stop"}, {"verb": "search", "query": "a\nb"},
                     {"verb": "search", "query": "a\tb"}, {"verb": "search", "query": "x" * 101},
                     {"verb": "search", "query": "  "}, {"verb": "status", "action": "play"},
                     {"verb": "open"}, {}, {"id": RID, "verb": "status"}, {"id": "../x"}, None,
                     {"verb": "status", "url": "https://example.invalid"}):
            with self.subTest(args=args):
                self.assertIn("引数が正しくありません", self.call(args))
        self.assertEqual(fake.bodies, [])

    def test_none_values_are_absent(self):
        fake = self.use((201, {"id": RID, "state": "pending"}), (200, req("done", result=STATUS_RESULT)))
        self.call({"verb": "status", "action": None, "query": None, "id": None})
        self.assertEqual(fake.bodies[0]["args"], {})


class P5Refusals(Base):
    def test_create_errors(self):
        for status, error, want in (
                (409, "feature_off", "この機能は OFF です（家の画面の設定『スマホ中継』で本人が ON にします）"),
                (409, "no_device", "スマホが登録されていません"),
                (409, "stopped", "家で止めています"),
                (409, "busy", "前の依頼がまだ終わっていません"),
                (429, "too_many", "1 時間の回数の上限です"),
                (400, "invalid", "内容が正しくありません")):
            with self.subTest(error=error):
                self.use((status, {"error": error}))
                self.assertIn(want, self.call({"verb": "status"}))

    def test_unavailable(self):
        for answer in ((404, {"error": "not_found"}), (401, {"error": "unauthenticated"}), (200, {"x": 1}),
                       (201, {"id": RID}), (500, {}), (0, OSError("down"))):
            with self.subTest(answer=answer):
                self.use(answer)
                self.assertIn("いまはスマホに頼めません", self.call({"verb": "status"}))

    def test_unconfigured(self):
        os.environ.pop("API_SERVER_KEY")
        self.assertIn("いまはスマホに頼めません", self.call({"verb": "status"}))


class P6Slow(Base):
    def test_gives_up_after_15_seconds(self):
        fake = self.use((201, {"id": RID, "state": "pending"}), (200, req("pending")))

        def tick(_s):
            self.clock[0] += 1.0
        with mock.patch.object(plugin, "_sleep", tick):
            text = self.call({"verb": "status"})
        self.assertIn("スマホに送りました。まだ結果が来ていません。", text)
        self.assertIn(f"id={RID}", text)
        self.assertLessEqual(len(fake.bodies), 17)


class EvenAi(Base):
    """BOXP-1505 (P7-P9): the Owner's Even AI conversation may use media and check its result, nothing else."""
    ONLY = "Even AI の会話から頼めるのは再生の操作だけです"

    def test_p7_play(self):
        fake = self.use((201, {"id": RID, "state": "pending"}),
                        (200, req("done", verb="media", origin="evenai", result={"sent": True, "musicActive": True})))
        self.assertIn("スマホに送りました（音楽は再生中）", self.call({"verb": "media", "action": "play"}, session=EVEN))
        self.assertEqual(fake.bodies, [
            {"sessionId": EVEN, "op": "create", "verb": "media", "args": {"action": "play"}},
            {"sessionId": EVEN, "op": "get", "id": RID}])

    def test_p7_check_by_id(self):
        self.use((200, req("expired", verb="media", origin="evenai")))
        self.assertIn("スマホに届きませんでした", self.call({"id": RID}, session=EVEN))

    def test_p8_other_verbs_not_sent(self):
        fake = self.use((201, {"id": RID, "state": "pending"}))
        for args in ({"verb": "status"}, {"verb": "search", "query": QUERY}):
            with self.subTest(args=args):
                self.assertIn(self.ONLY, self.call(args, session=EVEN))
                blocked = plugin._gate(tool_name="kohako_phone_relay", args=args, session_id=EVEN)
                self.assertEqual(blocked["action"], "block")
                self.assertIn(self.ONLY, blocked["message"])
        self.assertEqual(fake.bodies, [])

    def test_p8_gate_lets_media_and_id_through(self):
        for args in ({"verb": "media", "action": "play"}, {"id": RID}):
            self.assertIsNone(plugin._gate(tool_name="kohako_phone_relay", args=args, session_id=EVEN))

    def test_p9_unknown_is_not_retried(self):
        fake = self.use((201, {"id": RID, "state": "pending"}), (200, req("unknown", verb="media", origin="evenai")))
        self.assertIn("結果不明", self.call({"verb": "media", "action": "play"}, session=EVEN))
        self.assertEqual([b["op"] for b in fake.bodies], ["create", "get"])

    def test_refusals_reach_even(self):
        self.use((409, {"error": "feature_off"}))
        self.assertIn("この機能は OFF です", self.call({"verb": "media", "action": "play"}, session=EVEN))


class Logs(Base):
    def test_no_query_result_or_id_in_logs(self):
        self.use((201, {"id": RID, "state": "awaiting"}))
        with self.assertLogs(plugin._log, level=logging.INFO) as cm:
            self.call({"verb": "search", "query": QUERY})
        self.use((201, {"id": RID, "state": "pending"}), (200, req("done", result=STATUS_RESULT)))
        with self.assertLogs(plugin._log, level=logging.INFO) as cm2:
            self.call({"verb": "status"})
        out = "\n".join(cm.output + cm2.output)
        for secret in (QUERY, RID, KEY, "80", "12.5"):
            self.assertNotIn(secret, out)


if __name__ == "__main__":
    unittest.main()
