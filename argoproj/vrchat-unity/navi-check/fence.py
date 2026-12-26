#!/usr/bin/env python3
"""コマンドとその子の全部を、カーネル（Landlock）の囲いの中で起こす（BOXP-1433）。
使い方: fence.py [--hide <隠すフォルダー>]… [--write <書けるフォルダー>]… -- <コマンド> [引数…]

仕様: Obsidian vault Projects/kohako-vrchat-companion/navi-companion-spec.md 7節の4
- 隠すフォルダー（原本と本人の HOME がある所）は、読むことも書くこともできない。その中でも、書けるフォルダーに挙げた所は使える。
  そのほかの場所は、読む・実行するだけ。
- 1024 番より小さい番号への TCP の接続はできない。この Pod の通信規則が外へ開けているのは 443 番だけなので、外へは出られない。
  Unity が内側で使う 1024 番以上はそのまま。
一度入ると外せず、入っていないプロセス（本人の Unity・Hub）には効かない。囲えない時は、コマンドを起こさずに 3 で終わる。
"""
import ctypes
import errno
import os
import socket
import stat
import struct
import sys

# Landlock の権利（linux/landlock.h）。版 4 までにある物
READ = 1 << 0 | 1 << 2 | 1 << 3  # 実行・ファイルを読む・フォルダーを見る
WRITE = 1 << 1 | sum(1 << n for n in range(4, 15))  # 書く・消す・作る・別のフォルダーへ移す・縮める
ON_FILE = 1 << 0 | 1 << 1 | 1 << 2 | 1 << 14  # フォルダーでない物に付けられる権利
CONNECT_TCP = 1 << 1
FIRST_INSIDE = 1024
libc = ctypes.CDLL(None, use_errno=True)
libc.syscall.restype = ctypes.c_long


def call(number, *args):
    r = libc.syscall(ctypes.c_long(number), *(ctypes.c_long(a) if isinstance(a, int) else a for a in args))
    if r < 0:
        raise OSError(ctypes.get_errno(), os.strerror(ctypes.get_errno()))
    return r


def within(path, top):
    return path == top or path.startswith(top.rstrip("/") + "/")


def reach(port):  # 自分の 127.0.0.1 へつないでみた結果。0 はつながった
    with socket.socket() as s:
        s.settimeout(5)
        return s.connect_ex(("127.0.0.1", port))


def readable(path):
    try:
        os.close(os.open(path, os.O_RDONLY | os.O_DIRECTORY))
        return True
    except PermissionError:
        return False


def fence(hide, write):
    if call(444, None, 0, 1) < 4:  # landlock_create_ruleset（版を聞く）
        raise OSError("Landlock の版が古い")
    rules = call(444, struct.pack("QQ", READ | WRITE, CONNECT_TCP), 16, 0)

    def allow(path, access):  # landlock_add_rule: このフォルダーから下で、してよい事
        fd = os.open(path, os.O_PATH | os.O_CLOEXEC)
        if not stat.S_ISDIR(os.fstat(fd).st_mode):
            access &= ON_FILE
        # カーネルが読むのは先頭の 12 バイト（packed。security/landlock/syscalls.c が大きさを確かめている）。後ろの 4 バイトは 0
        call(445, rules, 1, struct.pack("=Qi4x", access, fd), 0)
        os.close(fd)

    for top in (os.path.realpath(e.path) for e in os.scandir("/")):
        if not any(within(h, top) or within(top, h) for h in hide):
            allow(top, READ)
    for path in write:
        allow(path, READ | WRITE)
    for port in range(FIRST_INSIDE, 65536):
        call(445, rules, 2, struct.pack("QQ", CONNECT_TCP, port), 0)  # つないでよい番号
    if libc.prctl(38, 1, 0, 0, 0):  # PR_SET_NO_NEW_PRIVS
        raise OSError("no_new_privs を付けられない")
    call(446, rules, 0)  # landlock_restrict_self
    os.close(rules)
    # 本当に効いたかを、外へ何も送らずに確かめる
    if any(readable(h) for h in hide):
        raise OSError("隠したのに読める")
    with socket.create_server(("127.0.0.1", 0)) as inside:
        if reach(443) != errno.EACCES or reach(inside.getsockname()[1]) != 0:
            raise OSError("接続の決まりが効いていない")


args, places = sys.argv[1:], {"--hide": [], "--write": []}
while args and args[0] in places:
    places[args[0]].append(os.path.realpath(args[1]))
    args = args[2:]
command = args[1:]
try:
    if args[:1] != ["--"] or not command:
        raise OSError("使い方が違う")
    fence(places["--hide"], places["--write"])
except OSError as e:
    print(f"fence: 囲いを作れません（{e}）", file=sys.stderr)
    sys.exit(3)
os.execvp(command[0], command)
