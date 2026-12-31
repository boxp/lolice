#!/usr/bin/env python3
"""ひとはこ6着の検査と更新（BOXP-1529）の一式・計画・依頼を受け取り、結果を返す一時 Job hitohako-relay。見えるのは in と out の2つのフォルダーだけ。

仕様: Obsidian vault Projects/hitohako-3d/vrchat-upload-spec.md 6節と、vrchat-update-spec.md 8節
  PUT /kit    一式。大きさと sha256 が kit.txt と同じ時だけ置く      GET /state       様子（JSON）
  PUT /plans  更新の計画。同じく plans.txt と同じ時だけ置く        GET /out/<名前>  結果のファイル
  PUT /plan   次に流す依頼。決めた言葉だけ（run.sh と同じ）
送り方: curl --noproxy '*' -T <ファイル> http://<Pod の IP>/kit
"""
import hashlib
import http.server
import json
import os
import re
import shutil
import stat
import tempfile
import threading

E = os.environ.get
IN, OUT, APP = E("RELAY_IN", "/in"), E("RELAY_OUT", "/out"), E("RELAY_APP", "/app")
FIXED = {"/kit": ("kit.txt", "kit.tgz"), "/plans": ("plans.txt", "plans.json")}  # 送り先 → 決めた値・置く名前
PLAN = re.compile(rb"[0-9]{1,3}( (update|build( (henshin|seifuku|shifuku|kani|taiso|mizugi)){0,6}))?")
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,80}")


def files(place):
    return [{"name": e.name, "bytes": e.stat().st_size} for e in sorted(os.scandir(place), key=lambda e: e.name)
            if NAME.fullmatch(e.name) and e.is_file(follow_symlinks=False)]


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
        size = self.headers.get("Content-Length", "")
        size = int(size) if re.fullmatch(r"[0-9]{1,12}", size) else -1
        if self.path in FIXED:
            why, code = self.take_fixed(size, *FIXED[self.path]), 422
        elif self.path == "/plan":
            why, code = self.take_plan(size), 400
        else:
            return self.reply(404, "無い操作")
        print(f"hitohako-relay: {self.path} {why or '置きました'}", flush=True)
        self.reply(code if why else 200, why or "ok")

    def take_fixed(self, size, fixed, name):  # 置けたら None、置かない時は理由
        with open(f"{APP}/{fixed}") as f:  # 決めた値は、git で変わると読み直される
            want, length = f.read().split()
        if size != int(length):
            return "大きさが違うので置きません"
        fd, part = tempfile.mkstemp(prefix=".fixed-", dir=IN)
        try:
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
            if h.hexdigest() != want:
                return "中身が違うので置きません"
            os.replace(part, f"{IN}/{name}")  # 完成品の名前は1回で付く
        except OSError as e:
            return f"置けません（{type(e).__name__}）"
        finally:
            if os.path.exists(part):
                os.unlink(part)

    def take_plan(self, size):
        words = self.rfile.read(size) if 0 < size <= 200 else b""
        if len(words) != size or not PLAN.fullmatch(words):
            return "決めた言葉ではないので置きません"
        fd, part = tempfile.mkstemp(prefix=".plan-", dir=IN)
        with os.fdopen(fd, "wb") as f:
            f.write(words)
        os.replace(part, f"{IN}/plan")

    def do_GET(self):
        if self.path == "/state":
            try:
                with open(f"{OUT}/status.json") as f:
                    status = json.load(f)
            except (OSError, ValueError):
                status = None
            return self.reply(200, json.dumps({"in": files(IN), "out": files(OUT), "status": status}, ensure_ascii=False), "application/json")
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


for old in os.listdir(IN):  # 前の受け口が途中で止まった時の残り
    if old.startswith((".fixed-", ".plan-")):
        os.unlink(f"{IN}/{old}")
server = http.server.ThreadingHTTPServer(("0.0.0.0", int(E("RELAY_PORT", "80"))), Handler)
server.daemon_threads = True
end = threading.Timer(int(E("RELAY_SECONDS", "259200")), server.shutdown)
end.daemon = True
end.start()
print("hitohako-relay: 待っています", flush=True)
server.serve_forever()
print("hitohako-relay: 決めた時間になったので終わります", flush=True)
