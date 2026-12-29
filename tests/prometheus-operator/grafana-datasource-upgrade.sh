#!/usr/bin/env bash
# BOXP-623: Grafana のデータソース provisioning が、UI で作られた既存データソースを持つ
# DB に対して起動できることを確かめる (#1303 の CrashLoop の回帰テスト)。
#
#   static   : 本番 render の provisioning と ui-datasources.json を照合する (コンテナ不要)
#   prepare  : 本番と同じ Grafana イメージをデータ用 volume 付きで provisioning なしに起動し、
#              ui-datasources.json のデータソースを API (UI と同じ経路) で作る
#   upgrade  : 本番 render の grafana-datasources を mount して同じ volume のまま再起動し、
#              起動・既存行の引き継ぎ・url などの上書きを確かめる
#   restart  : provisioning 済みの状態からもう一度再起動しても起動できることを確かめる
#   diagnose : 失敗時の状態とログを出す
#
# run-docker.sh から呼ぶ。Docker の volume で「既存 DB を持ったまま設定を変えて再起動する」流れだけを
# 再現し、本番 PVC やノード固有の事情 (Longhorn / multipath など) は扱わない。
set -euo pipefail

REPO_ROOT="${REPO_ROOT:-$(git rev-parse --show-toplevel)}"
HERE="$REPO_ROOT/tests/prometheus-operator"
WORK="${GRAFANA_DS_TEST_WORKDIR:-${TMPDIR:-/tmp}/grafana-ds-test}"
FIXTURE="$HERE/ui-datasources.json"
ADMIN_PASSWORD="chainsaw-admin"

mkdir -p "$WORK"

render() {
  # 本番と同じ kustomize render から Grafana のイメージと datasources.yaml を取り出す。
  # 前回の render を使い回すと、変更後の定義を検証しないまま通ってしまうので毎回作り直す。
  kustomize build "$REPO_ROOT/argoproj/prometheus-operator" > "$WORK/rendered.yaml"
  yq -r 'select(.kind == "Deployment" and .metadata.name == "grafana") | .spec.template.spec.containers[] | select(.name == "grafana") | .image' \
    "$WORK/rendered.yaml" > "$WORK/image"
  yq -r 'select(.kind == "Secret" and .metadata.name == "grafana-datasources") | .stringData["datasources.yaml"]' \
    "$WORK/rendered.yaml" > "$WORK/datasources.yaml"
  test -s "$WORK/image" || { echo "grafana Deployment のイメージを render から取り出せません" >&2; exit 1; }
  grep -q '^apiVersion: 1' "$WORK/datasources.yaml" || { echo "grafana-datasources の datasources.yaml を取り出せません" >&2; exit 1; }
}

static_check() {
  render
  local fail=0 name uid want
  while IFS=$'\t' read -r name uid; do
    want="$(yq -r ".datasources[] | select(.name == \"$name\") | .uid // \"\"" "$WORK/datasources.yaml")"
    if [ -z "$want" ]; then
      # provisioning 側が uid を省略した場合も、Grafana は名前で既存行を見つけて更新する。
      continue
    fi
    if [ "$want" != "$uid" ]; then
      echo "NG: provisioning の '$name' が uid=$want を宣言しているが、本番 DB の既存 (UI 作成) は uid=$uid。" >&2
      echo "    Grafana は起動時に 'Datasource provisioning error: data source not found' で終了する。uid を $uid に合わせること。" >&2
      fail=1
    else
      echo "ok: '$name' は既存 uid=$uid を引き継ぐ"
    fi
  done < <(jq -r '.datasources[] | [.name, .uid] | @tsv' "$FIXTURE")
  return "$fail"
}

api() {
  # api METHOD PATH [JSON]
  local method="$1" path="$2" body="${3:-}"
  if [ -n "$body" ]; then
    grafana_exec curl -fsS -u "admin:$ADMIN_PASSWORD" -X "$method" -H 'Content-Type: application/json' \
      --data "$body" "http://127.0.0.1:3000$path"
  else
    grafana_exec curl -fsS -u "admin:$ADMIN_PASSWORD" -X "$method" "http://127.0.0.1:3000$path"
  fi
}

prepare() {
  render
  apply_fixture
  wait_rollout 300
  local ds
  while IFS= read -r ds; do
    api POST /api/datasources "$ds" > /dev/null
  done < <(jq -c '.datasources[]' "$FIXTURE")
  api GET /api/datasources > "$WORK/before.json"
  jq -e --slurpfile f "$FIXTURE" \
    '[$f[0].datasources[] as $w | any(.[]; .name == $w.name and .uid == $w.uid and .readOnly == false)] | all' \
    "$WORK/before.json" > /dev/null || { echo "UI 作成相当のデータソースを用意できません" >&2; cat "$WORK/before.json" >&2; exit 1; }
  echo "既存 DB を用意: $(jq -c '[.[] | {id, name, uid, url, readOnly}]' "$WORK/before.json")"
}

verify_after() {
  api GET /api/datasources > "$WORK/after.json"
  echo "provisioning 後: $(jq -c '[.[] | {id, name, uid, url, readOnly}]' "$WORK/after.json")"
  # UI 作成分は同じ行 (id / uid) のまま provisioning の内容で上書きされる。
  jq -e --slurpfile b "$WORK/before.json" --slurpfile f "$FIXTURE" '
    . as $after
    | [$f[0].datasources[] as $w
       | ($b[0][] | select(.name == $w.name)) as $old
       | ($after[] | select(.name == $w.name)) as $new
       | $new.id == $old.id and $new.uid == $old.uid and $new.readOnly == true]
    | length > 0 and all' "$WORK/after.json" > /dev/null \
    || { echo "UI 作成の既存データソースが同じ行のまま provisioning に引き継がれていません" >&2; exit 1; }
  # provisioning の全データソースが同名 1 件ずつあり、url と uid (宣言時) が一致する。
  local name url uid
  while IFS='|' read -r name url uid; do
    jq -e --arg n "$name" --arg u "$url" --arg id "$uid" \
      '[.[] | select(.name == $n)] | length == 1 and (.[0].url == $u) and ($id == "" or .[0].uid == $id)' \
      "$WORK/after.json" > /dev/null || { echo "provisioning の '$name' が反映されていません" >&2; exit 1; }
  done < <(yq -r '.datasources[] | [.name, (.url // ""), (.uid // "")] | join("|")' "$WORK/datasources.yaml")
  # alertmanager は Grafana 管理ルールを受けない (二重通知をしない)
  jq -e '[.[] | select(.type == "alertmanager")] | all(.jsonData.handleGrafanaManagedAlerts == false)' \
    "$WORK/after.json" > /dev/null || { echo "alertmanager データソースが Grafana 管理ルールを受ける設定です" >&2; exit 1; }
}

upgrade() {
  render
  apply_fixture with-provisioning
  wait_rollout 240
  verify_after
}

# コンテナの起動・再起動・ログ (grafana_exec / apply_fixture / wait_rollout / restart / diagnose)
source "$REPO_ROOT/tests/prometheus-operator/docker-runtime.sh"

case "${1:-}" in
  static) static_check ;;
  prepare) prepare ;;
  upgrade) upgrade ;;
  restart) restart ;;
  diagnose) diagnose ;;
  *) echo "usage: $0 static|prepare|upgrade|restart|diagnose" >&2; exit 2 ;;
esac
