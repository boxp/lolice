"""BOXP-1539（Obsidian Projects/codex-drive-backup/spec.md §7-7c 合格 5）: SQLite の全部に PRAGMA integrity_check をかける。

使い方: python3 -I home-sqlite.py <home> <戻した側の台帳> <控えの前の台帳>
調べるのは、どちらかの台帳（home-manifest.c）の末尾の一覧にある物。先頭が壊れて SQLite に見えなくなった物は、戻した側の一覧に無い。
稼働中の写しなので -wal の取り込みが要り、書込可能に開く（書くのは捨てる復元コピーだけ）。
ログに出すのは場所（home からの相対）の sha256・大きさ・決まった語だけ。
環境変数 KNOWN_NG: 稼働中の home でも通らない物の、場所の sha256（, 区切り）。known=1 で出し、ng に数えない。
SQLite を開くには sqlite3 の CLI か束縛が要り、bb・sh だけではできないので Python の標準ライブラリを使う。
"""
import hashlib
import os
import sqlite3
import stat
import sys


def databases(manifest):
    with open(manifest, "rb") as f:
        size, count = os.fstat(f.fileno()).st_size, int.from_bytes(f.read(16)[8:], "big")
        f.seek(min(size, 64 * (count + 1)))
        return {p for p in f.read().split(b"\0") if p}


def is_file(path):
    try:
        return stat.S_ISREG(os.lstat(path).st_mode)
    except OSError:
        return False


def integrity(path):
    if not is_file(path):
        return "missing"  # 開くと空の DB が作られ、ok になってしまう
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
    home, restored, ledger = os.fsencode(sys.argv[1]), databases(sys.argv[2]), databases(sys.argv[3])
    listed = os.environ.get("KNOWN_NG", "").split(",")
    gone = {name for name in ledger - restored if not is_file(os.path.join(home, name))}
    names = sorted((restored | ledger) - gone)
    ok = known = 0
    for name in names:
        path = os.path.join(home, name)
        result = integrity(path)
        if result == "ok":
            ok += 1
            continue
        ident = hashlib.sha256(name).hexdigest()
        known += ident in listed
        size = -1 if result == "missing" else os.path.getsize(path)
        print(f"HOME-DB p={ident} size={size} result={result} known={int(ident in listed)}", flush=True)
    ng = len(names) - ok - known
    code = "ng" if ng else "done" if restored and ledger - gone else "no_db"
    print(f"HOME-DBS code={code} dbs={len(names)} ledger={len(ledger)} gone={len(gone)} ok={ok} ng={ng} known={known}")
    return 0 if code == "done" else 1


sys.exit(main())
