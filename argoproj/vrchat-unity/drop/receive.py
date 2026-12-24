#!/usr/bin/env python3
"""公開しない一式を1つだけ受け取り、大きさと sha256 が決めた値と同じ時だけ専用フォルダーに置く（一時 Job kit-drop）。

仕様: Obsidian vault Projects/kohako-vrchat-companion/okaeri-room-upload-spec.md「一式の直接配置」
送り方: curl --noproxy '*' -T <一式> http://<Pod の IP>/
"""
import hashlib
import http.server
import os
import sys
import time

E = os.environ.get
DIR, NAME, BYTES, SHA = E("DROP_DIR", "/drop"), E("DROP_NAME"), int(E("DROP_BYTES")), E("DROP_SHA256")
DEST, PART, MARK = f"{DIR}/{NAME}", f"{DIR}/.{NAME}.part", f"{DIR}/{NAME}.received"
END = time.monotonic() + int(E("DROP_WAIT", "3000"))


def say(text):
    print(f"kit-drop: {text}", flush=True)


def digest(path):
    with open(path, "rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest() if hasattr(hashlib, "file_digest") else hashlib.sha256(f.read()).hexdigest()


def marked():
    try:
        with open(MARK) as f:
            return f.read().strip() == SHA
    except FileNotFoundError:
        return False


class Handler(http.server.BaseHTTPRequestHandler):
    timeout = 60  # 止まった相手を待ち続けない

    def log_message(self, *_):
        pass

    def do_PUT(self):
        why = self.receive()
        say(why or "ok 置きました")
        body = ((why or "ok") + "\n").encode()
        self.close_connection = True
        self.send_response(422 if why else 200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def receive(self):  # 置けたら None、置かない時は理由
        if self.headers.get("Content-Length") != str(BYTES):
            return "大きさが違うので置きません"
        left, h = BYTES, hashlib.sha256()
        try:
            with open(PART, "wb") as f:
                while left:
                    b = self.rfile.read(min(left, 1 << 20))
                    if not b:
                        return "途中で切れたので置きません"
                    h.update(b)
                    f.write(b)
                    left -= len(b)
                f.flush()
                os.fsync(f.fileno())
            if h.hexdigest() != SHA:
                return "中身が違うので置きません"
            os.link(PART, DEST)  # 完成品の名前は1回で付く。同じ名前があれば失敗し、上書きしない
            with open(MARK, "w") as f:
                f.write(SHA + "\n")
            self.server.placed = True
        except OSError as e:
            return f"置けません（{type(e).__name__}）"
        finally:
            if os.path.exists(PART):
                os.unlink(PART)


def main():
    if marked() or (os.path.exists(DEST) and digest(DEST) == SHA):
        say("already 受取済みなので、受けずに終わります")
        return 0
    if os.path.lexists(DEST):
        say("同じ名前の別の物があるので、上書きせずに終わります")
        return 1
    srv = http.server.HTTPServer(("0.0.0.0", int(E("DROP_PORT", "80"))), Handler)
    srv.placed = False
    say("待っています")
    while not srv.placed:
        srv.timeout = END - time.monotonic()
        if srv.timeout <= 0:
            say("期限まで届かなかったので終わります")
            return 1
        srv.handle_request()
    return 0


sys.exit(main())
