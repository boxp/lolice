#!/usr/bin/env bash
# BOXP-1094: prepull DaemonSet の namespace 分離（設計 A1）を実 API server で確かめる。
# 期待値の出典: vault Projects/codex-workspace-least-privilege/spec.md「例（BOXP-1094）」。
set -euo pipefail
: "${REPO_ROOT:?REPO_ROOT is required}"
"$REPO_ROOT/tests/workflows/require-isolated-kind.sh"
SA=system:serviceaccount:codex-workspace:codex-workspace
NS=codex-workspace-prepull
DS=codex-workspace-image-prepull
IMAGE=registry.k8s.io/pause:3.10
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

if [ -n "${MANIFEST_DIR:-}" ] && [ -f "$MANIFEST_DIR/codex-workspace.yaml" ]; then
  cp "$MANIFEST_DIR/codex-workspace.yaml" "$tmp/render.yaml"
else
  kustomize build "$REPO_ROOT/argoproj/codex-workspace" > "$tmp/render.yaml"
fi

# 判定に関わる資源だけを取り出す（本体 Pod・Secret・Docker は持ち込まない）。
yq -o=json -I=0 'select(
  .kind == "Namespace" or
  (.kind == "ServiceAccount" and .metadata.name == "codex-workspace") or
  .kind == "ClusterRole" or .kind == "ClusterRoleBinding" or
  .kind == "Role" or .kind == "RoleBinding")' "$tmp/render.yaml" > "$tmp/docs.jsonl"
yq -o=json -I=0 'select(.kind == "DaemonSet" and .metadata.name == "'"$DS"'")' "$tmp/render.yaml" > "$tmp/ds.json"
jq -s -e --arg ns "$NS" '
  ([.[] | select(.kind == "Namespace" and .metadata.name == $ns)] | length == 1) and
  ([.[] | select((.kind == "Role" or .kind == "RoleBinding") and .metadata.namespace == $ns)] | length == 0)' \
  "$tmp/docs.jsonl" >/dev/null || { echo "render に ns $NS が無い、または $NS 宛ての Role/RoleBinding がある" >&2; exit 1; }
jq -e --arg ns "$NS" '.metadata.namespace == $ns' "$tmp/ds.json" >/dev/null \
  || { echo "DaemonSet $DS が ns $NS に無い" >&2; exit 1; }
jq -s '{apiVersion: "v1", kind: "List", items: .}' "$tmp/docs.jsonl" > "$tmp/apply.json"
kubectl apply --server-side -f "$tmp/apply.json"

fail=0
ok() { echo "ok   $*"; }
ng() { echo "FAIL $*" >&2; fail=1; }

# 1. prepull の Pod 定義（本番 render のまま。重いイメージは pull しないよう server dry-run）が PSA restricted を通る。
jq --arg ns "$NS" '{apiVersion: "v1", kind: "Pod",
  metadata: {name: "prepull-shape", namespace: $ns, labels: {"boxp1094-prepull": "target"}},
  spec: .spec.template.spec}' "$tmp/ds.json" > "$tmp/prepull-pod.json"
if kubectl create --dry-run=server -f "$tmp/prepull-pod.json" >"$tmp/out" 2>&1; then
  ok "prepull Pod 定義は restricted で許可"
else
  ng "prepull Pod 定義が拒否された"; sed 's/^/     /' "$tmp/out" >&2
fi
if grep -qi 'warning' "$tmp/out"; then ng "prepull Pod 定義に PSA 警告"; sed 's/^/     /' "$tmp/out" >&2; fi

# 2. 特権 Pod・seccomp 指定なしの Pod は PSA restricted で拒否（誰が作っても）。
deny_pod() { # label pod-json
  printf '%s' "$2" > "$tmp/bad.json"
  if kubectl create --dry-run=server -f "$tmp/bad.json" >"$tmp/out" 2>&1; then
    ng "$1 が許可された"
  elif grep -q 'violates PodSecurity' "$tmp/out"; then ok "$1 は PSA で拒否"
  else ng "$1 が PSA 以外で失敗"; sed 's/^/     /' "$tmp/out" >&2
  fi
}
deny_pod "privileged Pod" '{"apiVersion":"v1","kind":"Pod","metadata":{"name":"bad-priv","namespace":"'"$NS"'"},"spec":{"containers":[{"name":"c","image":"'"$IMAGE"'","securityContext":{"privileged":true}}]}}'
deny_pod "seccomp 指定なしの Pod" '{"apiVersion":"v1","kind":"Pod","metadata":{"name":"bad-seccomp","namespace":"'"$NS"'"},"spec":{"securityContext":{"runAsNonRoot":true,"runAsUser":1000},"containers":[{"name":"c","image":"'"$IMAGE"'","securityContext":{"allowPrivilegeEscalation":false,"capabilities":{"drop":["ALL"]}}}]}}'

# 3. runner SA の can-i（RBAC 判定のみ）。
cani() { # want verb resource [subresource]（"pods/exec" と書くと名前 exec の pods と解釈されるので --subresource で渡す）
  local want="$1" verb="$2" res="$3" sub="${4:-}" got
  local args=(--as="$SA" -n "$NS" "$verb" "$res")
  [ -n "$sub" ] && args+=(--subresource="$sub")
  got="$(kubectl auth can-i "${args[@]}" 2>/dev/null || true)"
  if [ "$got" = "$want" ]; then ok "can-i $verb $res${sub:+/$sub} = $got"; else ng "can-i $verb $res${sub:+/$sub} want=$want got=$got"; fi
}
cani no create pods exec
cani no create pods attach
cani no patch pods ephemeralcontainers
cani no update pods ephemeralcontainers
cani no  create pods
cani no  delete pods
cani no  patch  daemonsets.apps
cani no  delete daemonsets.apps
cani no  get    secrets
cani yes list   daemonsets.apps
cani yes get    pods

# 4. 実際の kubectl debug（--profile=restricted）も RBAC で拒否。対象は restricted 適合の pause Pod。
kubectl apply -f - <<YAML
apiVersion: v1
kind: Pod
metadata:
  name: prepull-target
  namespace: $NS
  labels: {boxp1094-prepull: target}
spec:
  automountServiceAccountToken: false
  securityContext: {runAsNonRoot: true, runAsUser: 65532, seccompProfile: {type: RuntimeDefault}}
  containers:
  - name: main
    image: $IMAGE
    securityContext: {allowPrivilegeEscalation: false, capabilities: {drop: [ALL]}}
YAML
if kubectl debug --as="$SA" -n "$NS" prepull-target --profile=restricted --image="$IMAGE" -c dbg >"$tmp/out" 2>&1; then
  ng "runner SA の kubectl debug が許可された"
elif grep -qF "User \"$SA\" cannot patch resource \"pods/ephemeralcontainers\"" "$tmp/out"; then ok "runner SA の kubectl debug は RBAC で拒否"
else ng "runner SA の kubectl debug が RBAC 以外で失敗"; sed 's/^/     /' "$tmp/out" >&2
fi
if kubectl exec --as="$SA" -n "$NS" prepull-target -- true >"$tmp/out" 2>&1; then
  ng "runner SA の kubectl exec が許可された"
elif grep -qF "User \"$SA\" cannot create resource \"pods/exec\"" "$tmp/out"; then ok "runner SA の kubectl exec は RBAC で拒否"
else ng "runner SA の kubectl exec が RBAC 以外で失敗"; sed 's/^/     /' "$tmp/out" >&2
fi

exit "$fail"
