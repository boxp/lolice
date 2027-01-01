#!/bin/sh
# BOXP-1528（Obsidian Projects/codex-drive-backup/spec.md §7-7b）: 取り出した Langfuse の postgres を本番と同じ版で起動し、全部の表を読む。
# postgres は root では動かず、データの持ち主が自分でないと起動しない。だから uid 999 の場所へ写してから起動する。
# 結果は 1 行。不合格でも 0 で終わり、残りの巻の検査を続ける（合否は check.bb がまとめる）。エラーの文は出さない。
set -u
OUT="${VERIFY_OUT:-/extract}"
# 書くのは /extract の中だけ（extract.sh が先に開けている）。
D="$OUT/pg/data"
T="$OUT/pg/tmp"
v=langfuse-postgres
result() { echo "CHECK vol=$v $*" | tee "$OUT/$v.result"; exit 0; }
sql() { psql -X -At -h "$T" -U langfuse -d langfuse -c "$1" 2>/dev/null; }
[ -e "$OUT/$v.ok" ] || result code=not_extracted
rm -rf "$D" "$T"
mkdir -p "$T" 2>/dev/null || result code=copy_failed
cp -r "$OUT/$v/pgdata" "$D" 2>/dev/null && chmod 700 "$D" || result code=copy_failed
pg_ctl -D "$D" -w -t "${PG_WAIT:-300}" -l "$T/postgres.log" -o "-c listen_addresses= -c unix_socket_directories=$T" start > /dev/null 2>&1 || result code=not_started
# pg_dump は全部の表の全部の行を読む。途中で読めなければ 0 以外で終わる。
bytes=$({ pg_dump -h "$T" -U langfuse -d langfuse 2>/dev/null || : > "$T/dump.failed"; } | wc -c | tr -d ' ')
tables=$(sql "select count(*) from pg_tables where schemaname = 'public'")
users=$(sql 'select count(*) from users')
projects=$(sql 'select count(*) from projects')
pg_ctl -D "$D" -m fast -w stop > /dev/null 2>&1
n="tables=${tables:-0} users=${users:-0} projects=${projects:-0} dump_bytes=${bytes:-0}"
[ ! -e "$T/dump.failed" ] || result "code=dump_failed $n"
[ "${tables:-0}" -gt 0 ] && [ "${users:-0}" -gt 0 ] && [ "${projects:-0}" -gt 0 ] || result "code=empty $n"
result "code=done $n"
