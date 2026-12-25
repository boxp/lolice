#!/usr/bin/env python3
"""BOXP-1397: ひとはこの Unity・SDK 検証だけをする一時 Job の受け口（BOXP-1363 の物と同じ中身）。同時に動かすのは 1 つだけ。

仕様と例: Obsidian vault Projects/vrchat-avatar-on-lolice/kohako-check-spec.md
Unity は公式 CLI（unity run / unity open）だけで動かす。ログイン・アップロード・同意の操作は持たない。
"""
import ctypes
import hashlib
import hmac
import http.server
import json
import os
import re
import shlex
import shutil
import signal
import socket
import subprocess
import sys
import tarfile
import threading
import time
from pathlib import Path, PurePosixPath

E = os.environ.get
WORK = Path(E("CHECK_WORK", "/work"))
HOME = Path(E("CHECK_HOME", "/var/tmp/hitohako-check/home"))
PROJECTS, OUT, RAW, SCREEN = WORK / "projects", WORK / "out", WORK / "raw", WORK / "screen"
EDITOR = HOME / ".vrchat-unity/editors/2022.3.22f1/Editor/Unity"  # 公式 CLI は <版>/Editor/Unity の形を求める
TARGETS = E("CHECK_TARGETS", "1.1.1.1:443 8.8.8.8:53 10.96.0.1:443 10.96.0.10:53").split()
MAX_SECONDS, IDLE_SECONDS = int(E("CHECK_MAX_SECONDS", "20400")), int(E("CHECK_IDLE_SECONDS", "7200"))
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
PLACE = re.compile(r"(Assets|Files)(/[^/]+)+|Packages|ProjectSettings")
# ログの写しから除く行（ライセンス・メール）と、そのうち値を伏せて残す行（失敗の理由）
PRIVATE = re.compile(r"licens|entitlement|serial number|machine ?(id|binding)|access token|session ?id|[\w.+-]+@[\w-]+\.[a-z]{2,}", re.I)
TROUBLE = re.compile(r"error|fail|invalid|expired|mismatch|unable|no valid|not (found|active|valid)|successfully resolved|pro license", re.I)
VALUE = re.compile(r"[\w.+-]+@[\w.-]+|(?=[\w+/=-]*\d)[\w+/=-]{6,}")


class Refuse(Exception):
    def __init__(self, code, why):
        super().__init__(why)
        self.code = code


lock = threading.Lock()
state = "starting"
run = None  # 今（または最後）の実行 {"id", "result", "steps": [...]}
done = []  # termination message に残す 1 行ずつ
cancel = threading.Event()
stop = threading.Event()
stop_reason = "stop"
started = last_used = time.monotonic()
keep = set()  # 片付けから外すプロセス（仮想画面と窓の管理）


def outbound():
    """つながってしまう宛先。空なら外へも、クラスタの中へも出られない。"""
    hit = []

    def probe(target):
        host, port = target.rsplit(":", 1)
        try:
            socket.create_connection((host, int(port)), 3).close()
            hit.append(target)
        except OSError:
            pass

    probes = [threading.Thread(target=probe, args=(t,)) for t in TARGETS]
    for p in probes:
        p.start()
    for p in probes:
        p.join()
    return sorted(hit)


def descendants():
    """この受け口から生まれたプロセス（切り離された物も、subreaper なのでここへ戻る）。"""
    children = {}
    for stat in Path("/proc").glob("[0-9]*/stat"):
        try:
            state_, ppid = stat.read_text().rsplit(")", 1)[1].split()[:2]
        except OSError:
            continue
        children.setdefault(int(ppid), []).append((int(stat.parent.name), state_))
    found, todo = [], [os.getpid()]
    while todo:
        for pid, state_ in children.get(todo.pop(), []):
            todo.append(pid)
            if pid not in keep and state_ != "Z":
                found.append(pid)
    return found


def sweep():
    for sig, seconds in ((signal.SIGTERM, 10), (signal.SIGKILL, 5)):
        end = time.monotonic() + seconds
        for pid in descendants():
            try:
                os.kill(pid, sig)
            except ProcessLookupError:
                pass
        while descendants() and time.monotonic() < end:
            time.sleep(0.1)
        if not descendants():
            return


def cli(project, step, log):
    base = ["unity", "--non-interactive", "run" if step["verb"] == "run" else "open", str(project), "--editor-path", str(EDITOR)]
    if step["verb"] == "run":  # -batchmode -quit。-executeMethod が返ったら終わる
        return base + ["--log-file", str(log), "--no-tail", "--timeout", str(step["timeout"]), "--", *step["args"]]
    base += ["--build-target", "StandaloneWindows64", "--wait"]
    if step["verb"] == "open-batch":  # -quit なし。スクリプトが EditorApplication.Exit で終える
        base.append("--batchmode")
    return base + ["--args", shlex.join(["-logFile", str(log), *step["args"]])]


def public(line):
    """ログの 1 行を、返してよい形にする。ライセンス関係なら失敗の理由だけを値を伏せて返し、ほかは None。"""
    if not PRIVATE.search(line):
        return line
    return VALUE.sub("<…>", line) if TROUBLE.search(line) else None


def share_log(log, dest):
    dropped = 0
    with open(log, errors="replace") as src, open(dest, "w") as dst:
        for line in map(public, src):
            if line is None:
                dropped += 1
            else:
                dst.write(line)
        dst.write(f"[hitohako-check] ライセンス関係の行を {dropped} 行除いた\n")


def log_tail():
    """実行中の工程のログの終わり（進み具合を見るため）。"""
    step = next((s for s in run["steps"] if s["result"] == "running"), None) if run else None
    try:
        with open(RAW / run["id"] / f"{step['name']}.log", "rb") as log:
            log.seek(max(0, log.seek(0, os.SEEK_END) - 4000))
            lines = log.read().decode(errors="replace").splitlines()[1:]
    except (TypeError, OSError):
        return []
    return [p[:300] for p in map(public, filter(str.strip, lines)) if p][-8:]


def run_step(rid, step):
    out, log, said = OUT / rid / step["name"], RAW / rid / f"{step['name']}.log", RAW / rid / f"{step['name']}.cli"
    out.mkdir(parents=True)
    log.parent.mkdir(parents=True, exist_ok=True)
    began = time.monotonic()
    with open(said, "wb") as console:
        proc = subprocess.Popen(cli(PROJECTS / run["project"], step, log), stdin=subprocess.DEVNULL, stdout=console, stderr=subprocess.STDOUT,
                                env={**os.environ, "HOME": str(HOME), "HITOHAKO_OUT": str(out)}, cwd=WORK, start_new_session=True)
        result = None
        while proc.poll() is None:
            if cancel.is_set():
                result = "canceled"
            elif time.monotonic() - began > step["timeout"] + (60 if step["verb"] == "run" and step["timeout"] > 60 else 0):
                result = "timeout"  # run は CLI 自身の --timeout を先に働かせる
            if result:
                sweep()
                break
            step["seconds"] = round(time.monotonic() - began)
            time.sleep(0.2)
        step["rc"] = proc.wait()
    sweep()
    try:
        while os.waitpid(-1, os.WNOHANG)[0]:  # ここへ戻ってきた、終わったプロセスの後始末
            pass
    except ChildProcessError:
        pass
    share_log(said, out / "cli.txt")
    if log.exists():
        share_log(log, out / "editor.log")
    client = HOME / ".config/unity3d/Unity/Unity.Licensing.Client.log"
    if step["rc"] and client.exists():
        (RAW / "client.log").write_text("".join(x for x in open(client, errors="replace") if re.search(r" - (WARN|ERROR) *- ", x)))
        share_log(RAW / "client.log", out / "licensing.log")
    step["seconds"] = round(time.monotonic() - began)
    step["result"] = result or ("ok" if step["rc"] == 0 else "failed")


def run_all():
    global state, last_used
    try:
        for step in run["steps"]:
            step["result"] = "running"
            run_step(run["id"], step)
            if step["result"] != "ok":
                run["result"] = step["result"]
                break
        else:
            run["result"] = "ok"
    except Exception as e:  # 受け口は落とさず、理由を状態に残す
        run["result"], run["error"] = "failed", repr(e)[:500]
    for step in run["steps"]:
        if step["result"] in ("waiting", "running"):
            step["result"] = "skipped"
    done.append(f"{run['id']}: {run['result']} " + " ".join(
        f"{s['name']}={s['result']}" + (f"({s['rc']})" if s.get("rc") else "") for s in run["steps"]))
    print(done[-1], flush=True)
    with lock:
        state, last_used = "idle", time.monotonic()


def parse_run(body):
    try:
        req = json.loads(body)
        steps = [{"name": s["name"], "verb": s["verb"], "args": s.get("args", []), "timeout": int(s.get("timeout", 3600)),
                  "result": "waiting"} for s in req["steps"]]
        good = (NAME.fullmatch(req["id"]) and NAME.fullmatch(req["project"]) and steps and len({s["name"] for s in steps}) == len(steps)
                and all(NAME.fullmatch(s["name"]) and s["verb"] in ("run", "open", "open-batch") and s["timeout"] > 0
                        and all(isinstance(a, str) for a in s["args"]) for s in steps))
    except (ValueError, KeyError, TypeError, AttributeError):
        good = False
    if not good:
        raise Refuse(400, "実行の指定が読めない")
    return {"id": req["id"], "project": req["project"], "result": "running", "steps": steps}


class Body:
    """Content-Length のぶんだけ読み、読んだ中身の sha256 を数える。"""

    def __init__(self, src, size):
        self.src, self.left, self.sum = src, size, hashlib.sha256()

    def read(self, n):
        data = self.src.read(min(n, self.left))
        self.left -= len(data)
        self.sum.update(data)
        return data


def replace_dir(dest, body, want):
    new = WORK / "incoming"
    shutil.rmtree(new, ignore_errors=True)
    new.mkdir()
    try:
        with tarfile.open(fileobj=body, mode="r|") as tar:
            for m in tar:
                p = PurePosixPath(m.name)
                if p.is_absolute() or ".." in p.parts or not (m.isfile() or m.isdir()):
                    raise Refuse(400, f"受け取れない中身: {m.name}")
                tar.extract(m, new, filter="data")
        while body.read(1 << 20):
            pass
        if body.sum.hexdigest() != want:
            raise Refuse(400, "sha256 が合わない（途中で切れた・壊れた）")
    except (tarfile.TarError, EOFError, OSError) as e:
        shutil.rmtree(new, ignore_errors=True)
        raise Refuse(400, f"tar を読めない: {e}") from e
    except Refuse:
        shutil.rmtree(new, ignore_errors=True)
        raise
    shutil.rmtree(dest, ignore_errors=True)
    dest.parent.mkdir(parents=True, exist_ok=True)
    new.rename(dest)
    return sum(1 for f in dest.rglob("*") if f.is_file())


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_):
        pass

    def reply(self, code, body, kind="application/json; charset=utf-8"):
        if not isinstance(body, bytes):
            body = (json.dumps(body, ensure_ascii=False) + "\n").encode()
        self.send_response(code)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def handle_any(self):
        global last_used
        self.close_connection = True
        try:
            given = hashlib.sha256(self.headers.get("X-Check-Key", "").encode()).hexdigest()
            if not hmac.compare_digest(given, KEY):
                raise Refuse(403, "合言葉が違う")
            last_used = time.monotonic()
            what, _, place = self.path.lstrip("/").partition("/")
            action = getattr(self, f"{self.command}_{what}", None)
            if not action:
                raise Refuse(404, "無い操作")
            action(place)
        except Refuse as e:
            self.reply(e.code, {"error": str(e)})

    do_GET = do_PUT = do_POST = handle_any

    def take(self, to):
        """待ち受け中のときだけ状態を進める。外へ出られるなら断る。"""
        global state
        with lock:
            if state != "idle":
                raise Refuse(409, f"いまは受け取れない: {state}")
            state = to
        hit = outbound()
        if hit:
            self.give_back()
            raise Refuse(503, f"外へ出られるので動かさない: {' '.join(hit)}")

    def give_back(self):
        global state, last_used
        with lock:
            state, last_used = "idle", time.monotonic()

    def size(self):
        n = self.headers.get("Content-Length", "")
        if not n.isdigit():
            raise Refuse(411, "Content-Length が要る")
        return int(n)

    def PUT_project(self, path):
        name, _, place = path.partition("/")
        if not NAME.fullmatch(name) or not PLACE.fullmatch(place) or ".." in place.split("/"):
            raise Refuse(400, "送れるのは <名前>/ の Assets/… Files/… Packages ProjectSettings だけ")
        size, want = self.size(), self.headers.get("X-Check-Sha256", "")
        self.take("receiving")
        try:
            files = replace_dir(PROJECTS / name / place, Body(self.rfile, size), want)
        finally:
            self.give_back()
        self.reply(200, {"files": files})

    def POST_run(self, _):
        global run, state
        want = parse_run(self.rfile.read(self.size()))
        if (OUT / want["id"]).exists():
            raise Refuse(409, "同じ id は使えない")
        self.take("running")
        run = want
        cancel.clear()
        threading.Thread(target=run_all, daemon=True).start()
        self.reply(202, run)

    def POST_cancel(self, _):
        cancel.set()
        self.reply(200, {})

    def POST_stop(self, _):
        self.reply(200, {})
        stop.set()

    def GET_state(self, _):
        self.reply(200, {"state": state, "run": run, "log": log_tail(), "up": round(time.monotonic() - started), "limit": MAX_SECONDS,
                         "memory": memory(), "disk_free": shutil.disk_usage(WORK).free})

    def GET_screen(self, _):
        shot = SCREEN / "Xvfb_screen0"
        if not shot.exists():
            raise Refuse(404, "仮想画面が無い")
        self.reply(200, shot.read_bytes(), "image/x-xwindowdump")

    def GET_out(self, place):
        parts = place.split("/")
        if not all(NAME.fullmatch(p) for p in parts):
            raise Refuse(400, "読めるのは結果だけ")
        src = OUT.joinpath(*parts)
        if not src.exists():
            raise Refuse(404, "無い")
        self.send_response(200)
        self.send_header("Content-Type", "application/x-tar")
        self.send_header("Connection", "close")
        self.end_headers()
        with tarfile.open(fileobj=self.wfile, mode="w|") as tar:
            tar.add(src, arcname="." if src.is_dir() else src.name)


def memory():
    found = {}
    for name in ("current", "peak", "max"):
        try:
            found[name] = Path(f"/sys/fs/cgroup/memory.{name}").read_text().strip()
        except OSError:
            pass
    return found


def finish(why):
    text = "\n".join([f"end: {why}", f"seconds: {round(time.monotonic() - started)} memory: {json.dumps(memory())}", *done[-40:]])
    print(f"end: {why}", flush=True)
    Path(E("CHECK_TERM", "/dev/termination-log")).write_text(text[:3900] + "\n")
    os._exit(0)  # 失敗でも 0。Job を Complete で終わらせ、再実行も失敗の警報も起こさない


def terminate(*_):
    global stop_reason
    stop_reason = "terminated"
    stop.set()


def prepare():
    ctypes.CDLL(None).prctl(36, 1)  # PR_SET_CHILD_SUBREAPER: 切り離された子もここへ戻す
    os.umask(0o077)
    tmp, runtime = HOME.parent / "tmp", HOME.parent / "runtime"
    licenses = HOME / ".config/unity3d/Unity/licenses"
    for d in (HOME, tmp, runtime, licenses, PROJECTS, OUT, RAW, SCREEN, EDITOR.parent.parent.parent):
        d.mkdir(parents=True, exist_ok=True)
    os.environ.update(TMPDIR=str(tmp), XDG_RUNTIME_DIR=str(runtime))
    EDITOR.parent.parent.symlink_to("/opt/unity")
    source = Path(E("CHECK_LICENSE", "/license/UnityEntitlementLicense.xml"))
    (licenses / source.name).symlink_to(source)  # 本番のファイルを読み取り専用のまま見せる。写しは作らない
    print(f"license: {'present' if source.is_file() else 'missing'}", flush=True)
    if E("CHECK_DISPLAY") != "off":
        env = {**os.environ, "HOME": str(HOME), "DISPLAY": ":1"}
        os.environ["DISPLAY"] = ":1"
        for cmd in (["Xvfb", ":1", "-screen", "0", "1600x900x24", "-nolisten", "tcp", "-dpi", "96", "-fbdir", str(SCREEN)], ["openbox"]):
            with open(RAW / f"{cmd[0]}.log", "wb") as log:
                keep.add(subprocess.Popen(cmd, stdout=log, stderr=subprocess.STDOUT, env=env).pid)
            time.sleep(1)


def main():
    global KEY, state, stop_reason
    KEY = Path(E("CHECK_KEY_FILE", "/app/key.sha256")).read_text().strip()
    if not re.fullmatch(r"[0-9a-f]{64}", KEY):
        finish("no key")
    signal.signal(signal.SIGTERM, terminate)
    prepare()
    end = time.monotonic() + int(E("CHECK_OUTBOUND_WAIT", "120"))  # 通信規則が効き始めるまでの猶予
    while hit := outbound():
        if time.monotonic() > end:
            finish(f"outbound open: {' '.join(hit)}")
        time.sleep(1)
    server = http.server.ThreadingHTTPServer((E("CHECK_BIND", "0.0.0.0"), int(E("CHECK_PORT", "80"))), Handler)
    server.daemon_threads = True
    state = "idle"
    print("ready", flush=True)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    while not stop.wait(0.2):
        now = time.monotonic()
        if now - started > MAX_SECONDS:
            stop_reason = "time limit"
            break
        if state == "idle" and now - last_used > IDLE_SECONDS:
            stop_reason = "idle"
            break
    cancel.set()
    for _ in range(100):  # 実行中の工程が片付くのを待つ
        if state != "running":
            break
        time.sleep(0.2)
    finish(stop_reason)


if __name__ == "__main__":
    main()
