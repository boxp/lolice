# BOXP-920 TD-09（CD-08・CD-09）: golyat-3 の内蔵 GPU が特権なしのコンテナから使えるかを確かめる 1 回きりの確認。
# 仕様: Obsidian Projects/vrchat-avatar-on-lolice/gpu-trial-spec.md §2。Unity は起動しない。
# Vulkan・EGL・Xlib を直接呼ぶ必要があり、イメージに bb が無く shell では書けないので Python（標準ライブラリの ctypes だけ）で書く。
# 結果は引数のファイル（終了メッセージ）にだけ書き、標準出力には出さない。どの段で失敗しても全行を出して rc=0 で終わる。
import ctypes
import os
import struct
import subprocess
import sys
import time

VK_TYPES = {0: "other", 1: "integrated", 2: "discrete", 3: "virtual", 4: "cpu"}
DISPLAY = ":99"


def short(e):
    return ("error:" + type(e).__name__ + ":" + str(e))[:120].replace("\n", " ")


def judge(dri, vk_devices, egl):
    have_dri = dri == "ok"
    have_vk = any(t == "integrated" and "intel" in n.lower() for n, t in vk_devices)
    egl_l = (egl or "").lower()
    have_egl = "intel" in egl_l and "llvmpipe" not in egl_l and not egl_l.startswith("error")
    n = sum([have_dri, have_vk, have_egl])
    return "gpu-ok" if n == 3 else ("gpu-partial" if n > 0 else "gpu-none")


def check_dri():
    try:
        nodes = sorted(x for x in os.listdir("/dev/dri") if x.startswith("renderD"))
    except OSError:
        return "missing"
    if not nodes:
        return "missing"
    p = "/dev/dri/" + nodes[0]
    try:
        os.close(os.open(p, os.O_RDWR))
        return "ok"
    except PermissionError:
        return "perm(gid=%d)" % os.stat(p).st_gid
    except OSError as e:
        return short(e)


def start_xvfb(path):
    try:
        proc = subprocess.Popen([path, DISPLAY, "-screen", "0", "640x480x24", "-nolisten", "tcp"],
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


def vulkan(xdisplay_ok):
    """[(name, type)], present"""
    vk = ctypes.CDLL("libvulkan.so.1")

    class AppInfo(ctypes.Structure):
        _fields_ = [("sType", ctypes.c_uint), ("pNext", ctypes.c_void_p), ("pApplicationName", ctypes.c_char_p),
                    ("applicationVersion", ctypes.c_uint), ("pEngineName", ctypes.c_char_p),
                    ("engineVersion", ctypes.c_uint), ("apiVersion", ctypes.c_uint)]

    class InstInfo(ctypes.Structure):
        _fields_ = [("sType", ctypes.c_uint), ("pNext", ctypes.c_void_p), ("flags", ctypes.c_uint),
                    ("pApplicationInfo", ctypes.POINTER(AppInfo)), ("enabledLayerCount", ctypes.c_uint),
                    ("ppEnabledLayerNames", ctypes.c_void_p), ("enabledExtensionCount", ctypes.c_uint),
                    ("ppEnabledExtensionNames", ctypes.POINTER(ctypes.c_char_p))]

    vk.vkCreateInstance.argtypes = [ctypes.POINTER(InstInfo), ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)]
    vk.vkEnumeratePhysicalDevices.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_uint), ctypes.c_void_p]
    vk.vkGetPhysicalDeviceProperties.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    vk.vkGetPhysicalDeviceQueueFamilyProperties.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_uint),
                                                            ctypes.c_void_p]
    vk.vkGetInstanceProcAddr.argtypes = [ctypes.c_void_p, ctypes.c_char_p]
    vk.vkGetInstanceProcAddr.restype = ctypes.c_void_p

    app = AppInfo(0, None, b"gpu-probe", 1, b"none", 1, (1 << 22) | (1 << 12))
    inst = ctypes.c_void_p()
    rc = -1
    with_x = False
    if xdisplay_ok:
        exts = (ctypes.c_char_p * 2)(b"VK_KHR_surface", b"VK_KHR_xlib_surface")
        rc = vk.vkCreateInstance(ctypes.byref(InstInfo(1, None, 0, ctypes.pointer(app), 0, None, 2, exts)), None,
                                 ctypes.byref(inst))
        with_x = rc == 0
    if rc != 0:
        rc = vk.vkCreateInstance(ctypes.byref(InstInfo(1, None, 0, ctypes.pointer(app), 0, None, 0, None)), None,
                                 ctypes.byref(inst))
    if rc != 0:
        raise RuntimeError("vkCreateInstance rc=%d" % rc)
    n = ctypes.c_uint(0)
    vk.vkEnumeratePhysicalDevices(inst, ctypes.byref(n), None)
    arr = (ctypes.c_void_p * max(n.value, 1))()
    vk.vkEnumeratePhysicalDevices(inst, ctypes.byref(n), arr)
    devices = []
    present = "no-integrated"
    xpresent = None
    dpy = visual_id = None
    if with_x:
        x11 = ctypes.CDLL("libX11.so.6")
        x11.XOpenDisplay.restype = ctypes.c_void_p
        x11.XOpenDisplay.argtypes = [ctypes.c_char_p]
        x11.XDefaultScreen.argtypes = [ctypes.c_void_p]
        x11.XDefaultVisual.restype = ctypes.c_void_p
        x11.XDefaultVisual.argtypes = [ctypes.c_void_p, ctypes.c_int]
        x11.XVisualIDFromVisual.restype = ctypes.c_ulong
        x11.XVisualIDFromVisual.argtypes = [ctypes.c_void_p]
        dpy = x11.XOpenDisplay(DISPLAY.encode())
        if dpy:
            visual_id = x11.XVisualIDFromVisual(x11.XDefaultVisual(dpy, x11.XDefaultScreen(dpy)))
            addr = vk.vkGetInstanceProcAddr(inst, b"vkGetPhysicalDeviceXlibPresentationSupportKHR")
            if addr:
                xpresent = ctypes.CFUNCTYPE(ctypes.c_uint, ctypes.c_void_p, ctypes.c_uint, ctypes.c_void_p,
                                            ctypes.c_ulong)(addr)
    for i in range(n.value):
        buf = ctypes.create_string_buffer(4096)
        vk.vkGetPhysicalDeviceProperties(arr[i], buf)
        dtype = VK_TYPES.get(struct.unpack_from("<5I", buf.raw, 0)[4], "other")
        name = buf.raw[20:276].split(b"\0", 1)[0].decode("utf-8", "replace")
        devices.append((name, dtype))
        if dtype == "integrated" and present == "no-integrated":
            if xpresent is None:
                present = "error:no-xlib"
                continue
            qn = ctypes.c_uint(0)
            vk.vkGetPhysicalDeviceQueueFamilyProperties(arr[i], ctypes.byref(qn), None)
            qbuf = ctypes.create_string_buffer(24 * max(qn.value, 1))
            vk.vkGetPhysicalDeviceQueueFamilyProperties(arr[i], ctypes.byref(qn), qbuf)
            gq = [q for q in range(qn.value) if struct.unpack_from("<I", qbuf.raw, 24 * q)[0] & 1]
            present = "yes" if gq and xpresent(arr[i], gq[0], dpy, visual_id) else "no"
    return devices, present


def egl_renderer():
    egl = ctypes.CDLL("libEGL.so.1")
    egl.eglGetPlatformDisplay.restype = ctypes.c_void_p
    egl.eglGetPlatformDisplay.argtypes = [ctypes.c_uint, ctypes.c_void_p, ctypes.c_void_p]
    egl.eglInitialize.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p]
    egl.eglBindAPI.argtypes = [ctypes.c_uint]
    egl.eglCreateContext.restype = ctypes.c_void_p
    egl.eglCreateContext.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p]
    egl.eglMakeCurrent.argtypes = [ctypes.c_void_p] * 4
    egl.eglGetProcAddress.restype = ctypes.c_void_p
    egl.eglGetProcAddress.argtypes = [ctypes.c_char_p]
    dpy = egl.eglGetPlatformDisplay(0x31DD, None, None)  # EGL_PLATFORM_SURFACELESS_MESA
    if not dpy or not egl.eglInitialize(dpy, None, None):
        return "error:eglInitialize"
    if not egl.eglBindAPI(0x30A2):  # EGL_OPENGL_API
        return "error:eglBindAPI"
    attrs = (ctypes.c_int * 1)(0x3038)  # EGL_NONE
    ctx = egl.eglCreateContext(dpy, None, None, attrs)  # EGL_NO_CONFIG_KHR
    if not ctx or not egl.eglMakeCurrent(dpy, None, None, ctx):
        return "error:eglCreateContext"
    get_string = ctypes.CFUNCTYPE(ctypes.c_char_p, ctypes.c_uint)(egl.eglGetProcAddress(b"glGetString"))
    r = get_string(0x1F01)  # GL_RENDERER
    return r.decode("utf-8", "replace") if r else "error:no-renderer"


def main(out):
    lines = []
    dri = check_dri()
    lines.append("dri: renderD128=" + dri)
    xvfb = start_xvfb(os.environ.get("PROBE_XVFB", "/usr/bin/Xvfb"))
    os.environ["DISPLAY"] = DISPLAY
    devices = []
    try:
        devices, present = vulkan(xvfb is not None)
        lines.append("vk-devices: " + ("; ".join("%s/%s" % d for d in devices) or "none"))
        lines.append("vk-xlib-present: " + (present if xvfb is not None else "error:no-xvfb"))
    except Exception as e:  # noqa: BLE001 - 仕様 §2 の例外: その行を error にして続ける
        lines.append("vk-devices: " + short(e))
        lines.append("vk-xlib-present: " + short(e))
    try:
        egl = egl_renderer()
    except Exception as e:  # noqa: BLE001
        egl = short(e)
    lines.append("egl-renderer: " + egl)
    lines.append("result: " + judge(dri, devices, egl))
    if xvfb is not None:
        xvfb.terminate()
    with open(out, "w", encoding="utf-8") as f:
        f.write("\n".join(lines)[:4000] + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else "/dev/termination-log"))
