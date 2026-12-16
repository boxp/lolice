"""BOXP-1173 spec §6-4f (Obsidian Projects/codex-drive-backup/spec.md): hermes の復元コピーの SQLite を全部確かめる。

先頭 16 バイトが SQLite の印のファイルに PRAGMA integrity_check をかける。稼働中のスナップショットなので -wal の
取り込みが要り、書込可能に開く（書くのは捨てる復元コピーだけ）。ログに出すのはパスの sha256・サイズ・固定の語だけ。
SQLite を開くには sqlite3 の CLI か束縛が要り、bb・sh だけではできないので Python の標準ライブラリを使う。
"""
import hashlib
import os
import sqlite3
import stat
import sys

ROOT = os.environ.get("DATA_ROOT", "/data")
MAGIC = b"SQLite format 3\x00"


def integrity(path):
    try:
        conn = sqlite3.connect(path, timeout=10)
        try:
            rows = conn.execute("PRAGMA integrity_check").fetchall()
        finally:
            conn.close()
    except sqlite3.Error as exc:
        # 例外の文は表の名前などを含み得るので、固定の記号だけ出す。
        return getattr(exc, "sqlite_errorname", None) or type(exc).__name__
    return "ok" if rows == [("ok",)] else "ng"


def main():
    unreadable = 0

    def on_error(_exc):
        nonlocal unreadable
        unreadable += 1

    files, found = 0, []
    for base, _dirs, names in os.walk(ROOT, onerror=on_error):
        for name in names:
            path = os.path.join(base, name)
            try:
                st = os.lstat(path)
                if not stat.S_ISREG(st.st_mode):
                    continue
                files += 1
                with open(path, "rb") as f:
                    if f.read(16) == MAGIC:
                        found.append((os.path.relpath(path, ROOT), st.st_size))
            except OSError:
                unreadable += 1

    ok, state = 0, "absent"
    for rel, size in sorted(found):
        result = integrity(os.path.join(ROOT, rel))
        ok += result == "ok"
        if rel == "state.db":
            state = "ok" if result == "ok" else "ng"
        digest = hashlib.sha256(os.fsencode(rel)).hexdigest()
        print(f"HERMES-DB p={digest} size={size} result={result}", flush=True)

    ng = len(found) - ok
    if unreadable:
        code = "unreadable"
    elif not found:
        code = "no_db"
    elif ng:
        code = "ng"
    elif state != "ok":
        code = "no_state"
    else:
        code = "done"
    extra = f" unreadable={unreadable}" if unreadable else ""
    print(f"HERMES-DBS code={code} files={files} dbs={len(found)} ok={ok} ng={ng} state={state}{extra}")
    return 0 if code == "done" else 80


sys.exit(main())
