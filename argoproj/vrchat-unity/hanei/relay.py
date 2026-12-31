#!/usr/bin/env python3
"""常設の反映（BOXP-1548）の受け口。許可が git にある間だけ置かれる一時 Job hanei-uke で動く。一式・計画・依頼を受け取り、様子と結果を渡す。見えるのは、その回の in と out だけ。

仕様: Obsidian vault Projects/hitohako-3d/vrchat-standing-reflection-spec.md 2節「受け口」
  PUT /kit    一式。大きさと sha256 が許可と同じ時だけ置く      GET /state       様子（JSON）
  PUT /plans  更新の計画。同じ                                  GET /out/<名前>  結果のファイル
  PUT /plan   次に流す依頼。決めた言葉だけ（kai.sh の good_plan と同じ）
送り方: scripts/vrchat-unity/hanei/hanei.sh
"""
import calendar
import hashlib
import http.server
import json
import os
import re
import shutil
import stat
import tempfile
import threading
import time

E = os.environ.get
IN, OUT, APP, PERMIT = E("UKE_IN", "/in"), E("UKE_OUT", "/out"), E("UKE_APP", "/app"), os.environ["UKE_PERMIT"]
TICK, AFTER, LATE, LOST = float(E("UKE_TICK", "5")), int(E("UKE_AFTER", "600")), int(E("UKE_LATE", "86400")), int(E("UKE_LOST", "600"))
FIXED = {"/kit": ("kit", "kit.tgz"), "/plans": ("plans", "plans.json")}  # 送り先 → 許可の項目・置く名前
PLAN = re.compile(rb"[0-9]{1,3}( (update|owari|build( [a-z][a-z0-9]{0,15}){0,12}))?")
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,80}")
last = b""  # 最後に受け取った依頼


def permit():  # いまの許可。番号がこの口と違う（入れ替わりの途中）か、読めなければ None
    try:
        with open(f"{APP}/kyoka.json") as f:
            k = json.load(f)
        return {**k, "limit": calendar.timegm(time.strptime(k["until"], "%Y-%m-%dT%H:%M:%SZ"))} if k["permit"] == PERMIT else None
    except (OSError, ValueError, KeyError, TypeError):
        return None


def ended():  # 回が終わると、run.sh が in を外す。ここからは、つながりの切れたフォルダーに見える
    try:
        return os.stat(IN).st_nlink == 0
    except OSError:
        return True


def closed(k):  # 受け取らない訳。受け取ってよければ None
    if k is None:
        return "許可の番号がこの口と違うか、読めないので受け取りません"
    if time.time() >= k["limit"]:
        return "許可の期限が過ぎているので受け取りません"
    return "この回は終わっているので受け取りません" if ended() else None


def files(place):
    try:
        return [{"name": e.name, "bytes": e.stat().st_size} for e in sorted(os.scandir(place), key=lambda e: e.name)
                if NAME.fullmatch(e.name) and e.is_file(follow_symlinks=False)]
    except OSError:
        return []


class Handler(http.server.BaseHTTPRequestHandler):
    timeout = 60  # 止まった相手を待ち続けない

    def log_message(self, *_):
        pass

    def reply(self, code, text, kind="text/plain; charset=utf-8"):
        body = (text + "\n").encode()
        self.close_connection = True
        self.send_response(code)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_PUT(self):
        if self.path not in FIXED and self.path != "/plan":
            return self.reply(404, "無い操作")
        size = self.headers.get("Content-Length", "")
        size = int(size) if re.fullmatch(r"[0-9]{1,12}", size) else -1
        k = permit()
        why, code = closed(k), 409
        if not why:
            why, code = (self.take_plan(size), 400) if self.path == "/plan" else (self.take_fixed(size, k, *FIXED[self.path]), 422)
        print(f"hanei-uke: {self.path} {why or '置きました'}", flush=True)
        self.reply(code if why else 200, why or "ok")

    def take_fixed(self, size, k, item, name):  # 置けたら None、置かない時は理由
        if size != k[item]["bytes"]:
            return "大きさが違うので置きません"
        part = None
        try:
            fd, part = tempfile.mkstemp(prefix=".fixed-", dir=IN)
            h = hashlib.sha256()
            with os.fdopen(fd, "wb") as f:
                while size:
                    b = self.rfile.read(min(size, 1 << 20))
                    if not b:
                        return "途中で切れたので置きません"
                    h.update(b)
                    f.write(b)
                    size -= len(b)
                f.flush()
                os.fsync(f.fileno())
            if h.hexdigest() != k[item]["sha256"]:
                return "中身が違うので置きません"
            os.replace(part, f"{IN}/{name}")  # 完成品の名前は1回で付く
        except OSError as e:
            return f"置けません（{type(e).__name__}）"
        finally:
            if part and os.path.exists(part):
                os.unlink(part)

    def take_plan(self, size):
        global last
        words = self.rfile.read(size) if 0 < size <= 300 else b""  # いちばん長い依頼（12着）で213
        if len(words) != size or not PLAN.fullmatch(words):
            return "決めた言葉ではないので置きません"
        try:
            fd, part = tempfile.mkstemp(prefix=".plan-", dir=IN)
            with os.fdopen(fd, "wb") as f:
                f.write(words)
            os.replace(part, f"{IN}/plan")
        except OSError as e:
            return f"置けません（{type(e).__name__}）"
        last = words

    def do_GET(self):
        if self.path == "/state":
            k = permit()
            try:
                with open(f"{OUT}/status.json") as f:
                    status = json.load(f)
            except (OSError, ValueError):
                status = None
            seen = {"permit": PERMIT, "until": k and k["until"], "open": closed(k) is None, "in": files(IN), "out": files(OUT), "status": status}
            return self.reply(200, json.dumps(seen, ensure_ascii=False), "application/json")
        name = self.path.removeprefix("/out/")
        if name == self.path or not NAME.fullmatch(name):
            return self.reply(404, "無い操作")
        try:
            src = os.fdopen(os.open(f"{OUT}/{name}", os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb")
        except OSError:
            return self.reply(404, "無い")
        with src:
            info = os.fstat(src.fileno())
            if not stat.S_ISREG(info.st_mode):
                return self.reply(404, "無い")
            self.close_connection = True
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(info.st_size))
            self.end_headers()
            shutil.copyfileobj(src, self.wfile, 1 << 20)


def watch():  # 自分で終わる時を待つ
    seen, over = time.monotonic(), None
    while True:
        k, now = permit(), time.monotonic()
        seen = now if k else seen
        over = now if over is None and ended() else over
        if now - seen >= LOST:
            return "番号の違う許可が続いたので"
        if over is not None and last.endswith(b" owari") and now - over >= AFTER:
            return "頼まれた owari で回が終わったので"
        if k and time.time() >= k["limit"] + LATE:
            return "許可の期限から決めた時間がたったので"
        time.sleep(TICK)


try:
    for old in os.listdir(IN):  # 前の受け口が途中で止まった時の残り
        if old.startswith((".fixed-", ".plan-")):
            os.unlink(f"{IN}/{old}")
    with open(f"{IN}/plan", "rb") as f:
        last = f.read(300)
except OSError:
    pass
server = http.server.ThreadingHTTPServer(("0.0.0.0", int(E("UKE_PORT", "80"))), Handler)
server.daemon_threads = True
threading.Thread(target=server.serve_forever, daemon=True).start()
print(f"hanei-uke: 待っています（許可 {PERMIT}）", flush=True)
print(f"hanei-uke: {watch()}、終わります", flush=True)
server.shutdown()
