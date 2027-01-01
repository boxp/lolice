#!/bin/bash
# 常設の反映（BOXP-1548）の、担当の側の道具。codex-workspace から、受け口（argoproj/vrchat-unity/hanei/uke/）とだけ話す。仕様: Obsidian vault Projects/hitohako-3d/vrchat-standing-reflection-spec.md。手順は README.md
#   hanei.sh ready                     読むだけ。本人の Unity が開かれていないか・画面に触っていないか（許可の PR をマージする直前と、番を出す直前に）
#   hanei.sh send <一式> <計画>         送る。許可に書いた物と違えば、置かれずに失敗で終わる
#   hanei.sh plan '<番号 言葉 着…>'    依頼。例 '2 build kani'（その着をもう一度）・'2 update'（番を出す）・'3 owari'（回を終える）。番号は、前より大きい数
#   hanei.sh state                     様子（JSON）
#   hanei.sh matsu '<jq の条件>' [分]  様子が条件に合うまで待つ。例 '.status.state == "idle"'。分は整数（省くと30）
#   hanei.sh get <置き場> [正規表現]   結果と様子を受け取る（毎回取り直す。中身が変わった時は、前の物を mae/ に残す。vault には置かない）
#   hanei.sh log [件数]                Loki の、この仕組みの行（1日分）
# 番を出しても、送られるのは、本人が公式の画面で Build & Publish と権利の確認の OK を押した分だけ。成否が分からない体がある間は、頼んでも読むだけになる。
set -u; N=vrchat-unity; HERE=$(cd "$(dirname "$0")" && pwd); KYOKA=${HANEI_KYOKA:-$HERE/../../../argoproj/vrchat-unity/hanei/kyoka.json}
die() { echo "$*" >&2; exit 1; }
base() { # いまの許可の口
  local id ip; id=$(jq -re 'select(.permit != "none").permit' "$KYOKA") || die "許可が無い"
  ip=$(kubectl get pods -n $N -l "app=hanei-uke,hanei-kyoka=$id" -o json | jq -r '[.items[] | select(.status.phase == "Running")][0].status.podIP // empty'); [ -n "$ip" ] || die "許可 $id の口が、まだ動いていない"; B="http://$ip:${HANEI_PORT:-80}"
}
to() { curl --noproxy '*' -sS "$@"; }
put() { local r; r=$(to -m 180 -w '\n%{http_code}' "${@:2}" "$B/$1"); [ "${r##*$'\n'}" = 200 ] && echo "$1: 受け取られた" || die "$1: 受け取られなかった（${r//$'\n'/ }）"; } # $1=送り先 $2…=送る物
grafana() { curl -sS -m 40 --variable %GRAFANA_SERVICE_ACCOUNT_TOKEN --expand-header 'Authorization: Bearer {{GRAFANA_SERVICE_ACCOUNT_TOKEN}}' "$@"; } # 合言葉は、引数にも画面にも出さない
source_of() { grafana "$GRAFANA_URL/api/datasources" | jq -r --arg t "$1" '[.[] | select(.type == $t)][0].uid'; }
prom() { grafana -G "$GRAFANA_URL/api/datasources/proxy/uid/$P/api/v1/query" --data-urlencode "query=$1" | jq -r '.data.result[0].value[1] // "読めない"' | cut -c1-7; }
case "${1:-}" in
  ready)
    P=$(source_of prometheus); u="namespace=\"$N\",pod=~\"unity-editor.*\",container=\"unity\""; r="sum(rate(process_network_receive_bytes_total{namespace=\"$N\"}[2m]))"
    echo "スレッド: $(prom "sum(container_threads{$u})")（約104〜120 なら、本人の Unity は開かれていない。開いていると230〜300）"
    echo "画面につながっている数: $(prom "max(max_over_time(cloudflared_tunnel_concurrent_requests_per_tunnel{namespace=\"$N\"}[5m]))")（0 なら誰もいない。開いたままのタブも数える）"
    echo "この30分の通信の波: $(prom "max_over_time(($r)[30m:1m]) / min_over_time(($r)[30m:1m])")（多い時÷少ない時。1.3 より小さければ、開いたままのタブだけで、誰も触っていない。触ると1.5から上）"
    kubectl get pods,jobs -n $N -o wide | cut -c1-150 ;;
  send) [ $# = 3 ] && [ -f "$2" ] && [ -f "$3" ] || die "hanei.sh send <一式> <計画>"; base; put kit -T "$2"; put plans -T "$3" ;;
  plan) base; put plan -X PUT --data-raw "${2:-}" ;;
  state) base; to -m 20 -f "$B/state" ;;
  matsu)
    [[ "${3:-30}" =~ ^[1-9][0-9]*$ ]] || die "分は、1から上の整数で渡す（渡された物: $3）"
    base; for ((i = 0; i < ${3:-30} * 6; i++)); do s=$(to -m 20 -f "$B/state") && jq -e "${2:?条件}" > /dev/null <<< "$s" && { jq -c .status <<< "$s"; exit 0; }; sleep 10; done; die "${3:-30}分待っても、条件に合わなかった: $(jq -c .status <<< "${s:-null}")" ;;
  get)
    to=${2:?置き場}; mkdir -p "$to"; base; s=$(to -m 20 -f "$B/state") || die "様子を読めない"; echo "$s" > "$to/state.json"
    jq -r '.out[].name' <<< "$s" | grep -vx status.json | grep -E -- "${3:-.}" | { bad=0; while IFS= read -r f; do
      to -f -m 900 -o "$to/$f.part" "$B/out/$f" || { echo "受け取れない: $f" >&2; rm -f "$to/$f.part"; bad=1; continue; }
      cmp -s "$to/$f.part" "$to/$f" && { rm "$to/$f.part"; continue; }
      [ ! -f "$to/$f" ] || { mkdir -p "$to/mae" && mv "$to/$f" "$to/mae/$(date -u -r "$to/$f" +%Y%m%dT%H%M%SZ)-$f"; }; mv "$to/$f.part" "$to/$f" && ls -la "$to/$f" || bad=1
    done; exit $bad; } ;; # 1つでも受け取れなければ、失敗で終わる（前に受け取った同じ名前の物と、取り違えない）
  log)
    L=$(source_of loki); E=$(date +%s); grafana -G "$GRAFANA_URL/api/datasources/proxy/uid/$L/loki/api/v1/query_range" --data-urlencode "query={namespace=\"$N\"} |~ \"hanei(\\\\[|:|-uke:)\"" --data-urlencode "start=$((E - 86400))000000000" --data-urlencode "end=${E}000000000" --data-urlencode "limit=${2:-60}" --data-urlencode direction=backward \
      | jq -r '.data.result[]?.values[] | "\(.[0] | tonumber / 1e9 | todate) \(.[1])"' | sort ;;
  *) sed -n '2,10p' "$0" >&2; exit 1 ;;
esac
