#!/bin/sh
# BOXP-815: drive-broker client for Hermes and the codex-workspace runner.
# 仕様: Obsidian Projects/google-drive-broker/spec.md。正本は lolice
# argoproj/drive-broker/client/drive.sh（hermes-agent / codex-workspace の写しは CI で一致を確認）。
#
# The caller's credential is its Kubernetes ServiceAccount token projected with
# audience "drive-broker" (no Google token on this side). The token is read from
# a file and never printed.
#
# usage:
#   drive.sh status
#   drive.sh search [--query 全文] [--name 名前の一部] [--parent フォルダID] [--mime MIME] [--q 'Drive検索式'] [--limit N] [--page TOKEN]
#   drive.sh get FILE_ID
#   drive.sh read FILE_ID
#   drive.sh create < body.json   # {"name":..., "parentId":..., "content"|"contentBase64":..., "mimeType":..., "convertTo":"document", "folder":true}
#   drive.sh update FILE_ID < body.json   # {"name":..., "content"|"contentBase64":..., "mimeType":..., "expectedVersion":...}
#   drive.sh upload PATH [--name 名前] [--parent フォルダID] [--mime MIME]   # 数 GB 可。中断しても同じコマンドの再実行で続きから。最後に sha256 照合
#   drive.sh download FILE_ID OUT   # 数 GB 可。OUT.drive-download/ に足していき、再実行で続きから。最後に sha256 照合して OUT にする
# exit: 0 ok / 2 usage / 3 not connected (503) / 4 refused (4xx) / 5 other failure (再試行の上限を含む) / 6 照合の不一致・照合不能
set -eu

URL="${DRIVE_BROKER_URL:-http://drive-broker.drive-broker.svc.cluster.local:8080}"
TOKEN_FILE="${DRIVE_BROKER_TOKEN_FILE:-/var/run/secrets/drive-broker/token}"

usage() { sed -n '/^# usage:/,/^# exit:/p' "$0" | sed 's/^# \{0,1\}//' >&2; exit 2; }

[ $# -ge 1 ] || usage
cmd="$1"; shift

if [ ! -r "$TOKEN_FILE" ]; then
  echo "drive.sh: ServiceAccount token file not found ($TOKEN_FILE); this Pod is not wired to drive-broker" >&2
  exit 5
fi

umask 077
out="$(mktemp)"; cfg="$(mktemp)"; hdr="$(mktemp)"; piece="$(mktemp)"; meta="$(mktemp)"
trap 'rm -f "$out" "$cfg" "$hdr" "$piece" "$meta"' EXIT

# curl reads the Authorization header from a private config file (mode 600) so
# the token is not visible in the process list; stdin stays free for the body.
printf 'header = "Authorization: Bearer %s"\n' "$(cat "$TOKEN_FILE")" > "$cfg"

call() {
  method="$1"; path="$2"; shift 2
  code="$(curl -sS -o "$out" -w '%{http_code}' -K "$cfg" -X "$method" "$@" "$URL$path")" || { echo "drive.sh: cannot reach drive-broker" >&2; exit 5; }
  cat "$out"; echo
  case "$code" in
    2??) exit 0 ;;
    503) exit 3 ;;
    4??) exit 4 ;;
    *) exit 5 ;;
  esac
}

valid_id() { printf '%s' "$1" | grep -Eq '^[A-Za-z0-9_-]{1,200}$' || { echo "drive.sh: invalid file id" >&2; exit 2; }; }

# ---------------------------------------------------------------- large transfers (spec 2-18〜2-22, BOXP-886)
RETRY_MAX="${DRIVE_RETRY_MAX:-8}"
RETRY_BASE="${DRIVE_RETRY_BASE_SECONDS:-2}"
STATE_DIR="${DRIVE_STATE_DIR:-${XDG_STATE_HOME:-${HOME:-/tmp}/.local/state}/drive-broker}"

# req METHOD PATH [curl args...]: sets $code (000 = no answer), body in $out, headers in $hdr. Never exits.
req() {
  method="$1"; path="$2"; shift 2
  code="$(curl -sS -o "$out" -D "$hdr" -w '%{http_code}' -K "$cfg" -X "$method" "$@" "$URL$path" 2>/dev/null)" || code=000
}
# Values from the broker's own compact JSON (ids, hashes, times, numbers only).
jstr() { sed -n "s/.*\"$1\":\"\([^\"]*\)\".*/\1/p" "$2" | head -n 1; }
jnum() { sed -n "s/.*\"$1\":\([0-9][0-9]*\).*/\1/p" "$2" | head -n 1; }
jesc() { printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'; }
code_exit() { case "$1" in 503) exit 3 ;; 4??) exit 4 ;; *) exit 5 ;; esac; }
transient() { case "$1" in 000|429|5??) return 0 ;; *) return 1 ;; esac; }
# backoff: 1 failure more; give up after RETRY_MAX in a row (state is kept, rerun continues)
backoff() {
  fails=$((fails + 1))
  if [ "$fails" -ge "$RETRY_MAX" ]; then
    cat "$out" >&2 2>/dev/null; echo >&2
    echo "drive.sh: 転送に続けて $fails 回失敗したので止めた（HTTP $code）。同じコマンドを再実行すれば続きから再開する" >&2
    exit 5
  fi
  wait_s=$RETRY_BASE; i=1
  while [ "$i" -lt "$fails" ]; do wait_s=$((wait_s * 2)); i=$((i + 1)); done
  if [ "$wait_s" -gt 60 ]; then wait_s=60; fi
  sleep "$wait_s"
}
# verify LOCAL_FILE META_JSON -> sets $verified (sha256|md5) or exits 6
verify() {
  rsha="$(jstr sha256Checksum "$2")"; rmd5="$(jstr md5Checksum "$2")"
  if [ -n "$rsha" ]; then
    lsum="$(sha256sum "$1" | cut -d' ' -f1)"; rsum="$rsha"; verified=sha256
  elif [ -n "$rmd5" ]; then
    lsum="$(md5sum "$1" | cut -d' ' -f1)"; rsum="$rmd5"; verified=md5
  else
    echo "drive.sh: hash_unavailable: Drive が照合値を返さなかった" >&2; return 2
  fi
  [ "$lsum" = "$rsum" ] && return 0
  echo "drive.sh: hash_mismatch: 手元 $verified=$lsum / Drive $verified=$rsum" >&2
  return 1
}

upload() {
  [ $# -ge 1 ] || usage
  src="$1"; shift; uname=""; uparent=""; umime=""
  while [ $# -gt 0 ]; do
    [ $# -ge 2 ] || usage
    case "$1" in --name) uname="$2" ;; --parent) uparent="$2" ;; --mime) umime="$2" ;; *) usage ;; esac
    shift 2
  done
  [ -f "$src" ] && [ -r "$src" ] || { echo "drive.sh: 読めるファイルではない: $src" >&2; exit 2; }
  [ -z "$uparent" ] || valid_id "$uparent"
  abs="$(cd "$(dirname "$src")" && pwd)/$(basename "$src")"
  size="$(stat -c %s "$abs")"; mtime="$(stat -c %Y "$abs")"
  [ "$size" -gt 0 ] || { echo "drive.sh: 空のファイルは create を使う" >&2; exit 2; }
  [ -n "$uname" ] || uname="$(basename "$abs")"
  case "$uname$umime" in *"
"*) echo "drive.sh: 名前に改行は使えない" >&2; exit 2 ;; esac
  key="$(printf '%s\n' "$abs" "$size" "$mtime" "$uname" "$uparent" "$umime" | sha256sum | cut -c1-32)"
  mkdir -p "$STATE_DIR"; chmod 700 "$STATE_DIR"
  sf="$STATE_DIR/upload-$key"
  fails=0; uid=""; offset=""; chunk=""; ckey=""
  if [ -f "$sf" ]; then
    uid="$(sed -n 's/^uploadId=//p' "$sf")"; ckey="$(sed -n 's/^clientKey=//p' "$sf")"
  fi
  # spec 2-19/2-22: one random clientKey per upload, kept across lost uploads so that a file
  # Drive already completed (broker restarted before answering) is found instead of made twice.
  if ! printf '%s' "$ckey" | grep -Eq '^[0-9a-f]{32}$'; then
    ckey="$(od -An -tx1 -N16 /dev/urandom | tr -d ' \n')"
    printf 'uploadId=%s\nclientKey=%s\npath=%s\nsize=%s\nmtime=%s\n' "$uid" "$ckey" "$abs" "$size" "$mtime" > "$sf"
  fi
  while :; do
    if [ -z "$uid" ]; then
      body="{\"name\":\"$(jesc "$uname")\",\"size\":$size,\"clientKey\":\"$ckey\""
      [ -z "$uparent" ] || body="$body,\"parentId\":\"$uparent\""
      [ -z "$umime" ] || body="$body,\"mimeType\":\"$(jesc "$umime")\""
      req POST /v1/uploads -H 'Content-Type: application/json' --data-binary "$body}"
      if [ "$code" = 200 ]; then
        # a retried start may hand back the same upload already under way (spec 2-19): its offset, or empty = ask
        uid="$(jstr uploadId "$out")"; offset="$(jnum offset "$out")"; chunk="$(jnum chunkBytes "$out")"; fails=0
        printf 'uploadId=%s\nclientKey=%s\npath=%s\nsize=%s\nmtime=%s\n' "$uid" "$ckey" "$abs" "$size" "$mtime" > "$sf"
      elif [ "$code" = 000 ] || [ "${code#5}" != "$code" ]; then backoff; continue
      else cat "$out"; echo; code_exit "$code"; fi
    fi
    if [ -z "$offset" ]; then
      req GET "/v1/uploads/$uid"
      case "$code" in
        200) offset="$(jnum offset "$out")"; chunk="$(jnum chunkBytes "$out")" ;;
        404|410) echo "drive.sh: 前のアップロードは失われていた。同じ clientKey で始め直す（完了済みならそのファイルを使う）" >&2; uid=""; continue ;;
        *) if transient "$code"; then backoff; continue; fi; cat "$out"; echo; code_exit "$code" ;;
      esac
    fi
    if grep -q '"complete":true' "$out"; then break; fi
    if [ "$offset" -ge "$size" ]; then offset=""; continue; fi
    len=$((size - offset)); [ "$len" -gt "$chunk" ] && len="$chunk"
    end=$((offset + len - 1))
    tail -c +"$((offset + 1))" "$abs" | head -c "$len" > "$piece"
    req PUT "/v1/uploads/$uid" -H "Content-Range: bytes $offset-$end/$size" -H 'Content-Type: application/octet-stream' --data-binary @"$piece"
    case "$code" in
      200) fails=0; grep -q '"complete":true' "$out" && break; offset="$(jnum offset "$out")" ;;
      409) offset="$(jnum offset "$out")"; grep -q '"complete":true' "$out" && break ;;
      404|410) echo "drive.sh: アップロードが失われた（broker の再起動・失効）。同じ clientKey で始め直す" >&2; uid=""; offset="" ;;
      *) if transient "$code"; then backoff; offset=""; else cat "$out"; echo; code_exit "$code"; fi ;;
    esac
  done
  # spec 2-22: the state file (clientKey) stays until the hash matched, so a rerun after an
  # interrupted or failed check finds the same finished file instead of making a second one.
  sed 's/.*"file":\({.*}\)}$/\1/' "$out" > "$piece"
  # check against what Drive says now (the broker keeps the completion answer for a while)
  fid="$(jstr id "$piece")"
  if printf '%s' "$fid" | grep -Eq '^[A-Za-z0-9_-]{1,200}$'; then
    req GET "/v1/files/$fid"
    [ "$code" != 200 ] || cp "$out" "$piece"
  fi
  cat "$piece"; echo
  rc=0; verify "$abs" "$piece" || rc=$?
  [ "$rc" -eq 0 ] || { echo "drive.sh: Drive 上のファイル（id=$(jstr id "$piece")）は消せないので Owner に知らせること。状態ファイル $sf は残した（再実行は同じファイルを照合し直す。新しく送り直すなら Owner の判断で消す）" >&2; exit 6; }
  rm -f "$sf"
  echo "verified $verified $lsum"
}

# spec 2-22: a file in the work directory is used only if it is a plain file of ours with one link
# (a hard link to someone else's file would be truncated/appended through otherwise)
wd_file_ok() {
  [ ! -e "$1" ] && [ ! -L "$1" ] && return 0
  [ -f "$1" ] && [ ! -L "$1" ] && [ "$(stat -c %u "$1")" = "$(id -u)" ] && [ "$(stat -c %h "$1")" = 1 ]
}
# never truncate an existing inode: unlink the name, then create exclusively (noclobber)
fresh() { rm -f "$1" && (set -C; cat > "$1"); }
fid_of() { stat -c %d:%i "$1"; }
# start data over: a new empty data, then info naming its inode (data is ours only if it matches)
new_data() {
  fresh "$part" < /dev/null
  printf '%s\ndata=%s\n' "$want" "$(fid_of "$part")" | fresh "$info"
  have=0
}

download() {
  [ $# -eq 2 ] || usage
  did="$1"; dst="$2"; valid_id "$did"
  [ -e "$dst" ] && { echo "drive.sh: $dst は既にある（上書きしない）" >&2; exit 2; }
  # spec 2-22: everything unfinished lives only in a work directory this script created itself
  # with mkdir (exclusive). Files outside it (OUT.part etc.) are never truncated or deleted.
  wd="$dst.drive-download"; part="$wd/data"; info="$wd/info"
  mine=no
  if [ -L "$wd" ] || { [ -e "$wd" ] && [ ! -d "$wd" ]; }; then
    echo "drive.sh: $wd は drive.sh の作業ディレクトリではない（触らない）。確かめて消すか別の OUT を指定する" >&2; exit 2
  elif [ -d "$wd" ]; then
    if [ -f "$info" ] && [ ! -L "$info" ]; then
      case "$(head -n 1 "$info")" in
        "drive.sh-download fileId=$did "*) mine=yes ;;
        *) echo "drive.sh: $wd は別の取得のもの（触らない）。消すか別の OUT を指定する" >&2; exit 2 ;;
      esac
    else
      echo "drive.sh: $wd に info が無い（drive.sh の途中のものと確かめられないので触らない）。確かめて消すか別の OUT を指定する" >&2; exit 2
    fi
    [ "$(stat -c %u "$wd")" = "$(id -u)" ] || { echo "drive.sh: $wd は自分の持ち物ではない（触らない）" >&2; exit 2; }
    for f in "$info" "$part"; do
      wd_file_ok "$f" || { echo "drive.sh: $f が自分だけの普通のファイルではない（リンク・別の持ち主。触らない）" >&2; exit 2; }
    done
    # data must be the very file this script created (inode recorded in info); a file moved in
    # from elsewhere is someone else's and is never truncated, appended to or deleted
    if [ -e "$part" ] && [ "$(sed -n 2p "$info")" != "data=$(fid_of "$part")" ]; then
      echo "drive.sh: $part は drive.sh が作った途中のファイルと一致しない（置き換えられている。触らない）。確かめて消すか別の OUT を指定する" >&2; exit 2
    fi
  fi
  req GET "/v1/files/$did"
  [ "$code" = 200 ] || { cat "$out"; echo; code_exit "$code"; }
  size="$(jstr size "$out")"; ver="$(jstr version "$out")"
  [ -n "$size" ] || { echo "drive.sh: このファイルには本体が無い（Google 形式・フォルダは read を使う）" >&2; exit 4; }
  want="drive.sh-download fileId=$did version=$ver size=$size"
  if [ "$mine" = no ]; then
    mkdir -m 700 "$wd" 2>/dev/null || { echo "drive.sh: $wd を作れない（既にある・置けない）" >&2; exit 2; }
    new_data
  elif [ "$(head -n 1 "$info")" = "$want" ] && [ -f "$part" ]; then
    have="$(stat -c %s "$part")"
    [ "$have" -le "$size" ] || new_data
    if [ "$have" -gt 0 ]; then echo "drive.sh: $have bytes から続ける" >&2; fi
  else
    [ ! -f "$part" ] || echo "drive.sh: Drive 側の版が変わったので最初から" >&2
    new_data
  fi
  cp "$out" "$meta"
  # append only through one descriptor whose inode was checked to have a single link
  exec 9>>"$part"
  { [ -f /dev/fd/9 ] && [ "$(stat -L -c %h /dev/fd/9)" = 1 ] && [ "$(stat -L -c %d:%i /dev/fd/9)" = "$(sed -n 2p "$info" | sed 's/^data=//')" ]; } || { echo "drive.sh: $part が自分だけの普通のファイルではない（触らない）" >&2; exit 2; }
  avail="$(df -Pk "$wd" | awk 'NR==2 {print $4}')"
  if [ -n "$avail" ] && [ "$avail" -lt $(((size - have) / 1024 + 1)) ]; then
    echo "drive.sh: 手元の空き（${avail} KiB）が足りない" >&2; exit 5
  fi
  fails=0
  while [ "$have" -lt "$size" ]; do
    req GET "/v1/files/$did/media" -H "Range: bytes=$have-"
    if [ "$code" = 206 ]; then
      cp "$out" "$piece"
      cr="$(tr -d '\r' < "$hdr" | sed -n 's/^[Cc]ontent-[Rr]ange: bytes \([0-9]*\)-\([0-9]*\)\/\([0-9]*\)$/\1 \2 \3/p' | tail -n 1)"
      set -- $cr
      got="$(stat -c %s "$piece")"
      if [ "${1:-x}" = "$have" ] && [ "${3:-x}" = "$size" ] && [ "$got" -eq $(($2 - $1 + 1)) ]; then
        cat "$piece" >&9; have=$((have + got)); fails=0; continue
      fi
      code=000
    fi
    if transient "$code"; then backoff; continue; fi
    cat "$out"; echo; code_exit "$code"
  done
  rc=0; verify "$part" "$meta" || rc=$?
  # the name must still point at the inode written through fd 9 before it is removed or linked
  [ "$(fid_of "$part" 2>/dev/null)" = "$(stat -L -c %d:%i /dev/fd/9)" ] || { echo "drive.sh: $part が途中で置き換えられた（触らない）" >&2; exit 2; }
  exec 9>&-
  if [ "$rc" -ne 0 ]; then rm -f "$part" "$info"; rmdir "$wd" 2>/dev/null || true; exit 6; fi
  # never overwrite an OUT that appeared meanwhile: ln fails if it exists
  ln "$part" "$dst" 2>/dev/null || { echo "drive.sh: $dst を作れない（既にある・置けない）。照合済みの中身は $part に残した" >&2; exit 2; }
  rm -f "$part" "$info"; rmdir "$wd" 2>/dev/null || true
  printf '{"fileId":"%s","path":"%s","size":%s,"verified":"%s","%s":"%s"}\n' "$did" "$(jesc "$dst")" "$size" "$verified" "$verified" "$lsum"
}

case "$cmd" in
  status) call GET /v1/status ;;
  search)
    params=""
    while [ $# -gt 0 ]; do
      [ $# -ge 2 ] || usage
      case "$1" in
        --query) k=query ;; --name) k=name ;; --parent) k=parentId ;; --mime) k=mimeType ;;
        --q) k=q ;; --limit) k=limit ;; --page) k=pageToken ;; *) usage ;;
      esac
      params="$params
$k=$2"
      shift 2
    done
    # one --data-urlencode per parameter (values may contain spaces/quotes)
    set --
    old_ifs="$IFS"; IFS='
'
    for kv in $params; do set -- "$@" --data-urlencode "$kv"; done
    IFS="$old_ifs"
    call GET /v1/files -G "$@" ;;
  get) [ $# -eq 1 ] || usage; valid_id "$1"; call GET "/v1/files/$1" ;;
  read) [ $# -eq 1 ] || usage; valid_id "$1"; call GET "/v1/files/$1/content" ;;
  create) [ $# -eq 0 ] || usage; call POST /v1/files -H 'Content-Type: application/json' --data-binary @- ;;
  update) [ $# -eq 1 ] || usage; valid_id "$1"; call PATCH "/v1/files/$1" -H 'Content-Type: application/json' --data-binary @- ;;
  upload) upload "$@" ;;
  download) download "$@" ;;
  *) usage ;;
esac
