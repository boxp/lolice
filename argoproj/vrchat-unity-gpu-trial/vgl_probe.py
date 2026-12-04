# BOXP-920 TD-09 段階2b（CD-08・CD-09）: VirtualGL を通した GLX が golyat-3 の内蔵 GPU で描くかを 1 回だけ確かめる。
# 仕様: Obsidian Projects/vrchat-avatar-on-lolice/gpu-trial-spec.md §5.2。Unity は起動しない。
# 段階1 の probe.py と同じく Python（標準ライブラリだけ）。結果は引数のファイル（終了メッセージ）にだけ書き、
# 標準出力には出さない。どの段で失敗しても全行を出して rc=0 で終わる。
import os
import subprocess
import sys
import time

DISPLAY = ":99"
SYS_DRM = "/sys/class/drm"
DEV_DRI = "/dev/dri"
BIN = os.environ.get("VGL_PROBE_BIN", "/opt/VirtualGL/bin")
XVFB = os.environ.get("VGL_PROBE_XVFB", "/usr/bin/Xvfb")
KEY_R = "OpenGL renderer string"
KEY_V = "OpenGL core profile version string"


def short(e):
    return ("error:" + str(e))[:120].replace("\n", " ")


def judge(renderer):
    r = (renderer or "").lower()
    return "vgl-ok" if ("intel" in r and "llvmpipe" not in r and not r.startswith("error")) else "vgl-none"


def egl_device(sys_drm=SYS_DRM, dev_dri=DEV_DRI):
    # VirtualGL 3.1.5 は -d を EGL_DRM_DEVICE_FILE_EXT と完全一致で照合し、Mesa はそこに primary ノード
    # （cardN）を返す。renderD128 と同じ GPU の cardN がコンテナ内にあればそれ、無ければ最初の EGL デバイス。
    try:
        names = sorted(os.listdir(os.path.join(sys_drm, "renderD128", "device", "drm")))
    except OSError:
        names = []
    for n in names:
        if n.startswith("card") and n[4:].isdigit() and os.path.exists(os.path.join(dev_dri, n)):
            return os.path.join(dev_dri, n)
    return "egl"


def pick(text, key):
    for line in (text or "").splitlines():
        line = line.strip()
        if line.startswith(key + ":"):
            return line.split(":", 1)[1].strip()[:120]
    return "error:no-line"


def start_xvfb():
    try:
        proc = subprocess.Popen([XVFB, DISPLAY, "-screen", "0", "640x480x24", "-nolisten", "tcp"],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    except OSError:
        return None
    for _ in range(50):
        if os.path.exists("/tmp/.X11-unix/X99"):
            return proc
        if proc.poll() is not None:
            return None
        time.sleep(0.2)
    return proc


def glxinfo(device):
    cmd = [os.path.join(BIN, "glxinfo"), "-B"]
    if device:
        cmd = [os.path.join(BIN, "vglrun"), "-d", device] + cmd
    env = dict(os.environ, DISPLAY=DISPLAY)
    try:
        p = subprocess.run(cmd, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                           stderr=subprocess.STDOUT, timeout=30, text=True, errors="replace")
    except subprocess.TimeoutExpired:
        return None, "error:timeout"
    except OSError as e:
        return None, short(e)
    if p.returncode != 0:
        return None, "error:rc=%d" % p.returncode
    return p.stdout, None


def main(out):
    lines = {}
    device = egl_device()
    xvfb = start_xvfb()
    try:
        if xvfb is None:
            lines = {k: "error:no-xvfb" for k in ("plain", "vgl", "ver")}
        else:
            text, err = glxinfo(None)
            lines["plain"] = err or pick(text, KEY_R)
            text, err = glxinfo(device)
            lines["vgl"] = err or pick(text, KEY_R)
            lines["ver"] = err or pick(text, KEY_V)
    finally:
        if xvfb is not None:
            xvfb.terminate()
    msg = ("plain-glx-renderer: %s\nvgl-device: %s\nvgl-glx-renderer: %s\nvgl-glx-version: %s\nresult: %s\n"
           % (lines["plain"], device, lines["vgl"], lines["ver"], judge(lines["vgl"])))
    with open(out, "w") as f:
        f.write(msg[:4096])


if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except Exception as e:  # noqa: BLE001 — 何があっても終了メッセージを残す
        with open(sys.argv[1], "w") as f:
            f.write("plain-glx-renderer: %s\nvgl-device: %s\nvgl-glx-renderer: %s\nvgl-glx-version: %s\nresult: vgl-none\n"
                    % ((short(e),) * 4))
    sys.exit(0)
