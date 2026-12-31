"""BOXP-1539（Obsidian Projects/codex-drive-backup/spec.md §7-7c 合格 5）: 渡した SQLite の全部に PRAGMA integrity_check をかける。

使い方: python3 -I home-sqlite.py <場所を NUL 区切りで並べたファイル>（home-manifest.c の DB_LIST）
稼働中の写しなので -wal の取り込みが要り、書込可能に開く（書くのは捨てる復元コピーだけ）。
ログに出すのは場所の sha256・大きさ・決まった語だけ。
SQLite を開くには sqlite3 の CLI か束縛が要り、bb・sh だけではできないので Python の標準ライブラリを使う。
"""
import hashlib
import os
import sqlite3
import sys


def integrity(path):
    try:
        conn = sqlite3.connect(path, timeout=10)
        try:
            rows = conn.execute("PRAGMA integrity_check").fetchall()
        finally:
            conn.close()
    except (sqlite3.Error, OSError) as exc:
        # 例外の文は表の名前などを含み得るので、決まった記号だけ出す。
        return getattr(exc, "sqlite_errorname", None) or type(exc).__name__
    return "ok" if rows == [("ok",)] else "ng"


def main():
    with open(sys.argv[1], "rb") as f:
        paths = [p for p in f.read().split(b"\0") if p]
    ok = 0
    for path in paths:
        size = os.path.getsize(path)
        result = integrity(path)
        ok += result == "ok"
        if result != "ok":
            print(f"HOME-DB p={hashlib.sha256(path).hexdigest()} size={size} result={result}", flush=True)
    code = "no_db" if not paths else "done" if ok == len(paths) else "ng"
    print(f"HOME-DBS code={code} dbs={len(paths)} ok={ok} ng={len(paths) - ok}")
    return 0 if code == "done" else 1


sys.exit(main())
