#!/usr/bin/env bash
# BOXP-1078 CD-11: yield-watch の pods patch がゲート解除だけに限られることを実 API server で確かめる。
# 期待値の出典: vault Projects/codex-drive-backup/spec.md §3-6b「権限境界の例」。
set -euo pipefail
: "${REPO_ROOT:?REPO_ROOT is required}"
"$REPO_ROOT/tests/workflows/require-isolated-kind.sh"
SA=system:serviceaccount:codex-drive-backup:yield-watch
POLICY=codex-drive-backup-ungate-guard
GATE=drive-backup.lolice.io/main-started
IMAGE=registry.k8s.io/pause:3.10
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

if [ -n "${MANIFEST_DIR:-}" ] && [ -f "$MANIFEST_DIR/codex-workspace.yaml" ]; then
  cp "$MANIFEST_DIR/codex-workspace.yaml" "$tmp/cw.yaml"
else
  kustomize build "$REPO_ROOT/argoproj/codex-workspace" > "$tmp/cw.yaml"
fi
# 本番 render から、この判定に関わる資源だけを取り出す（Pod 本体・Secret・PVC は持ち込まない）。
yq -o=json -I=0 'select(
  (.kind == "Namespace" and .metadata.name == "codex-workspace") or
  (.kind == "Role" and .metadata.name == "yield-watch-pods") or
  (.kind == "RoleBinding" and .metadata.name == "yield-watch-pods") or
  (.kind == "ValidatingAdmissionPolicy" and .metadata.name == "'"$POLICY"'") or
  (.kind == "ValidatingAdmissionPolicyBinding" and .metadata.name == "'"$POLICY"'"))' "$tmp/cw.yaml" > "$tmp/docs.jsonl"
jq -s -e 'map(.kind) | sort == ["Namespace","Role","RoleBinding","ValidatingAdmissionPolicy","ValidatingAdmissionPolicyBinding"]' \
  "$tmp/docs.jsonl" >/dev/null || { echo "render に ${POLICY} の VAP/Binding または yield-watch-pods の Role/RoleBinding が無い" >&2; exit 1; }
jq -s '{apiVersion: "v1", kind: "List", items: .}' "$tmp/docs.jsonl" > "$tmp/apply.json"
kubectl create namespace codex-drive-backup --dry-run=client -o yaml | kubectl apply -f -
kubectl apply --server-side -f "$tmp/apply.json"

pod() { # ns name app gate(yes/no) [cronjob-like]
  local gates=""
  [ "$4" = yes ] && gates="  schedulingGates: [{name: $GATE}]"
  kubectl apply -f - <<YAML
apiVersion: v1
kind: Pod
metadata:
  name: $2
  namespace: $1
  labels: {app: $3, boxp1078-ungate-guard: target}
spec:
$gates
  automountServiceAccountToken: false
  containers:
  - name: main
    image: $IMAGE
YAML
}
fresh() { # name: 毎回作り直した、ゲート付き日次 Pod
  kubectl delete pod -n codex-workspace "$1" --ignore-not-found --wait=true >/dev/null
  pod codex-workspace "$1" codex-drive-backup-job yes >/dev/null
}
pod codex-workspace ungate-main codex-workspace no
pod codex-workspace ungate-ungated codex-drive-backup-job no
pod codex-workspace ungate-other other yes
pod codex-drive-backup ungate-foreign codex-drive-backup-job yes
fresh ungate-probe

UNGATE='[{"op":"remove","path":"/spec/schedulingGates"}]'
# VAP は作成から有効になるまで数秒かかる。probe へのラベル変更が VAP で拒否されるまで待つ。
for i in $(seq 1 30); do
  if ! kubectl patch --as="$SA" -n codex-workspace pod ungate-probe --type=json \
      -p '[{"op":"add","path":"/metadata/labels/x","value":"y"}]' >"$tmp/out" 2>&1; then
    grep -q "$POLICY" "$tmp/out" && break
  else
    kubectl label pod -n codex-workspace ungate-probe x- >/dev/null
  fi
  [ "$i" = 30 ] && { echo "${POLICY} が 60 秒以内に有効にならない" >&2; cat "$tmp/out" >&2; exit 1; }
  sleep 2
done

fail=0
expect() { # want label -- kubectl args...
  local want="$1" label="$2" got
  shift 3
  if kubectl --as="$SA" "$@" >"$tmp/out" 2>&1; then got=allow
  elif grep -q "$POLICY" "$tmp/out"; then got=vap
  elif grep -q "is invalid" "$tmp/out"; then got=api
  elif grep -qi "forbidden" "$tmp/out"; then got=rbac
  else got=error
  fi
  if [ "$got" = "$want" ]; then echo "ok   want=$want $label"
  else echo "FAIL want=$want got=$got $label" >&2; sed 's/^/     /' "$tmp/out" >&2; fail=1
  fi
}
P() { echo patch -n "$1" pod "$2" --type=json -p "$3"; }

fresh ungate-daily
expect vap   "ゲート解除と同時にラベル変更" -- $(P codex-workspace ungate-daily '[{"op":"remove","path":"/spec/schedulingGates"},{"op":"add","path":"/metadata/labels/app","value":"x"}]')
expect vap   "ゲート解除と同時に注釈追加" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"remove","path":"/spec/schedulingGates"},{"op":"add","path":"/metadata/annotations","value":{"a":"b"}}]'
expect vap   "ゲート解除と同時に nodeSelector" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"remove","path":"/spec/schedulingGates"},{"op":"add","path":"/spec/nodeSelector","value":{"kubernetes.io/hostname":"x"}}]'
expect vap   "ゲート中に nodeSelector だけ足す" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"add","path":"/spec/nodeSelector","value":{"kubernetes.io/hostname":"x"}}]'
expect vap   "ゲート中に nodeAffinity を足す" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"add","path":"/spec/affinity","value":{"nodeAffinity":{"requiredDuringSchedulingIgnoredDuringExecution":{"nodeSelectorTerms":[{"matchExpressions":[{"key":"kubernetes.io/hostname","operator":"In","values":["x"]}]}]}}}}]'
expect vap   "ゲートを残したまま image を変える" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"replace","path":"/spec/containers/0/image","value":"registry.k8s.io/pause:3.9"}]'
expect vap   "ゲートを残したまま tolerations を足す" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"add","path":"/spec/tolerations/-","value":{"key":"k","operator":"Exists"}}]'
expect vap   "ゲートを残したまま activeDeadlineSeconds" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"add","path":"/spec/activeDeadlineSeconds","value":5}]'
expect api   "日次 Pod へ別のゲートを足す（API 自体が拒否）" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"add","path":"/spec/schedulingGates/-","value":{"name":"x/y"}}]'
expect vap   "日次 Pod に finalizer を足す" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"add","path":"/metadata/finalizers","value":["x/y"]}]'
# lolice#1762 9f96416 の P0: 要求本文の managedFields で他の利用者の所有記録を消す・変えることはできない。
expect vap   "ゲート解除と同時に managedFields を空にする" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"remove","path":"/spec/schedulingGates"},{"op":"replace","path":"/metadata/managedFields","value":[{}]}]'
expect vap   "ゲート解除と同時に他の記録の manager を変える" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"remove","path":"/spec/schedulingGates"},{"op":"replace","path":"/metadata/managedFields/0/manager","value":"x"}]'
expect vap   "ゲート解除と同時に他の記録の所有項目を消す" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"remove","path":"/spec/schedulingGates"},{"op":"remove","path":"/metadata/managedFields/0/fieldsV1/f:spec/f:containers"}]'
expect vap   "ゲート解除と同時に他の記録の time を変える" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"remove","path":"/spec/schedulingGates"},{"op":"replace","path":"/metadata/managedFields/0/time","value":"2020-01-01T00:00:00Z"}]'
expect vap   "app が日次でない Pod（同じゲート）からゲートを外す" -- $(P codex-workspace ungate-other "$UNGATE")
expect vap   "本体 Pod（app=codex-workspace）にラベルを足す" -- patch -n codex-workspace pod ungate-main --type=json -p '[{"op":"add","path":"/metadata/labels/x","value":"y"}]'
expect vap   "ゲートのない日次 Pod に注釈" -- patch -n codex-workspace pod ungate-ungated --type=json -p '[{"op":"add","path":"/metadata/annotations","value":{"a":"b"}}]'
expect rbac  "日次 Pod を update（PUT）" -- replace -f <(kubectl get pod -n codex-workspace ungate-daily -o json)
expect rbac  "日次 Pod を delete" -- delete pod -n codex-workspace ungate-daily --wait=false
expect rbac  "Pod を create" -- run -n codex-workspace ungate-new --image="$IMAGE" --restart=Never
expect rbac  "pods/status を patch" -- patch -n codex-workspace pod ungate-daily --subresource=status --type=merge -p '{"status":{"message":"x"}}'
expect rbac  "pods/exec" -- exec -n codex-workspace ungate-main -- true
expect rbac  "他 ns（codex-drive-backup）の日次 Pod からゲートを外す" -- $(P codex-drive-backup ungate-foreign "$UNGATE")
expect rbac  "Secret を読む" -- get secret -n codex-workspace
expect allow "ゲート付き日次 Pod からゲートだけを外す（JSON Patch・test 付き）" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"test","path":"/spec/schedulingGates","value":[{"name":"'"$GATE"'"}]},{"op":"remove","path":"/spec/schedulingGates"}]'
expect vap   "ゲートを外した後の日次 Pod をもう一度 patch" -- patch -n codex-workspace pod ungate-daily --type=json -p '[{"op":"add","path":"/metadata/labels/x","value":"y"}]'
fresh ungate-daily
expect allow "ゲートだけを外す（strategic merge で空にする）" -- patch -n codex-workspace pod ungate-daily --type=merge -p '{"spec":{"schedulingGates":null}}'
# 管理者の要求は評価しない（matchConditions）。
if kubectl label pod -n codex-workspace ungate-other x=y >/dev/null; then echo "ok   want=allow 管理者のラベル変更は評価しない"
else echo "FAIL 管理者のラベル変更が拒否された" >&2; fail=1; fi
exit "$fail"
