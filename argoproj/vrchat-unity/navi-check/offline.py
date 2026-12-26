#!/usr/bin/env python3
"""コマンドとその子の全部を、外とつながらない形で起こす（BOXP-1433）。使い方: offline.py <コマンド> [引数…]

仕様: Obsidian vault Projects/kohako-vrchat-companion/navi-companion-spec.md 7節の4
1024 番より小さい番号への TCP の接続を、カーネル（Landlock）が断る。この Pod の通信規則が外へ開けているのは 443 番だけなので、
外へは出られない。Unity が内側で使う 1024 番以上はそのまま。一度かけると外せず、かけていないプロセス（本人の Unity・Hub）には効かない。
断れない時は、コマンドを起こさずに 3 で終わる。
"""
import ctypes
import errno
import os
import socket
import struct
import sys

FIRST_INSIDE = 1024
CONNECT_TCP = 2  # LANDLOCK_ACCESS_NET_CONNECT_TCP（Landlock の版 4 から）
libc = ctypes.CDLL(None, use_errno=True)
libc.syscall.restype = ctypes.c_long


def call(number, *args):
    r = libc.syscall(ctypes.c_long(number), *(ctypes.c_long(a) if isinstance(a, int) else a for a in args))
    if r < 0:
        raise OSError(ctypes.get_errno(), os.strerror(ctypes.get_errno()))
    return r


def reach(port):  # 自分の 127.0.0.1 へつないでみた結果。0 はつながった
    with socket.socket() as s:
        s.settimeout(5)
        return s.connect_ex(("127.0.0.1", port))


def lock():
    if call(444, None, 0, 1) < 4:  # landlock_create_ruleset（版を聞く）
        raise OSError("Landlock の版が古い")
    rules = call(444, struct.pack("QQ", 0, CONNECT_TCP), 16, 0)  # 扱うのは TCP の接続だけ
    for port in range(FIRST_INSIDE, 65536):
        call(445, rules, 2, struct.pack("QQ", CONNECT_TCP, port), 0)  # landlock_add_rule: つないでよい番号
    if libc.prctl(38, 1, 0, 0, 0):  # PR_SET_NO_NEW_PRIVS
        raise OSError("no_new_privs を付けられない")
    call(446, rules, 0)  # landlock_restrict_self
    os.close(rules)
    with socket.create_server(("127.0.0.1", 0)) as inside:  # 本当に効いたかを、外へ何も送らずに確かめる
        if reach(443) != errno.EACCES or reach(inside.getsockname()[1]) != 0:
            raise OSError("かけたのに効いていない")


try:
    lock()
except OSError as e:
    print(f"offline: 外とつながらない形にできません（{e}）", file=sys.stderr)
    sys.exit(3)
os.execvp(sys.argv[1], sys.argv[1:])
