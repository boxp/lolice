"""BOXP-1173 spec §6-4f-2 (Obsidian Projects/codex-drive-backup/spec.md): ng だった SQLite 1 個の sha256 と、指摘の種類別の数を出す。

書かない（読取専用で付けた復元コピーを mode=ro&immutable=1 で開く）。指摘の文・表の名前・ファイル名はログに出さず、
対象は名前の sha256 で出す。s7-hermes-sqlite.py と同じ理由で Python の標準ライブラリを使う。
"""
import collections
import hashlib
import os
import re
import sqlite3
import sys
import time
import urllib.parse

# SQLite の PRAGMA integrity_check の文 → 種類。対象の名前が取れるものは 1 つ目の組で取る。
RULES = [
    ("fts", r"inverted index for FTS\d* table (\S+?):?(?:\s|$)"),
    ("index", r"(?:missing from|entries in|entry in|differ from|of) index (\S+)$"),
    ("value", r"^(?:NULL|NUMERIC|TEXT|INT|non-\w+) value in (\S+)$"),
    ("value", r"^CHECK constraint failed in (\S+)$"),
    ("page", r"^(?:Tree \d+|Page \d+|On tree page|Freelist|Main freelist|Pointer map page|Outstanding page|Failed to read)"),
]
CLASSES = ("page", "index", "fts", "value", "other")


def classify(text):
    for kind, pattern in RULES:
        m = re.search(pattern, text)
        if m:
            return kind, m.group(1) if m.groups() else "-"
    return "other", "-"


def digest(text):
    return hashlib.sha256(text.encode("utf-8", "surrogateescape")).hexdigest()


def main():
    path = os.environ["DB_FILE"]
    if not os.path.isfile(path):
        print("HERMES-DIAG code=no_file", flush=True)
        return 81
    with open(path, "rb") as f:
        sha = hashlib.file_digest(f, "sha256").hexdigest()
    head = f"size={os.path.getsize(path)} sha256={sha} sqlite={sqlite3.sqlite_version}"
    counts, objects, rows = collections.Counter(), collections.Counter(), 0
    code = "ok"
    try:
        conn = sqlite3.connect(f"file:{urllib.parse.quote(path)}?mode=ro&immutable=1", uri=True)
        for (text,) in conn.execute("PRAGMA integrity_check(1000000)"):
            for line in text.splitlines():
                # 「*** in database main ***」は見出しで、指摘ではない。
                if line == "ok" or line.startswith("*** in database"):
                    continue
                kind, name = classify(line)
                rows += 1
                counts[kind] += 1
                if name != "-":
                    objects[(kind, name)] += 1
        conn.close()
        code = "ng" if rows else "ok"
    except sqlite3.Error as exc:
        # 例外の文は表の名前などを含み得るので、固定の記号だけ出す。
        code = getattr(exc, "sqlite_errorname", None) or type(exc).__name__
    print(f"HERMES-DIAG code={code} {head} rows={rows} " + " ".join(f"{c}={counts[c]}" for c in CLASSES), flush=True)
    for (kind, name), n in objects.most_common(50):
        print(f"HERMES-DIAG-OBJ class={kind} obj={digest(name)} rows={n}", flush=True)
    return 0


if __name__ == "__main__":
    status = main()
    # すぐ終わる Pod のログは Loki に届かないことがあるので、少し待つ。
    time.sleep(int(os.environ.get("HOLD_SECONDS", "90")))
    sys.exit(status)
