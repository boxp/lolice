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
# exit: 0 ok / 2 usage / 3 not connected (503) / 4 refused (4xx) / 5 other failure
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
out="$(mktemp)"; cfg="$(mktemp)"; trap 'rm -f "$out" "$cfg"' EXIT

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
  *) usage ;;
esac
