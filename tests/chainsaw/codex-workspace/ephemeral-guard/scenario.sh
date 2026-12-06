#!/usr/bin/env bash
# BOXP-1089: 一時コンテナの許可・拒否の表を実 API server で確かめる。
# 期待値の出典: vault Projects/codex-workspace-least-privilege/spec.md「例」。
set -euo pipefail
: "${REPO_ROOT:?REPO_ROOT is required}"
"$REPO_ROOT/tests/workflows/require-isolated-kind.sh"
SA=system:serviceaccount:codex-workspace:codex-workspace
POLICY=codex-workspace-ephemeral-guard
IMAGE=registry.k8s.io/pause:3.10
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

render() {
  if [ -n "${MANIFEST_DIR:-}" ] && [ -f "$MANIFEST_DIR/$1.yaml" ]; then
    cp "$MANIFEST_DIR/$1.yaml" "$tmp/$1.yaml"
  else
    kustomize build "$REPO_ROOT/argoproj/$1" > "$tmp/$1.yaml"
  fi
}
render codex-workspace
render hermes-agent

# 本番 render から、この判定に関わる資源だけを取り出す（Pod 本体・Secret・Docker は持ち込まない）。
yq -o=json -I=0 'select(
  (.kind == "Namespace" and .metadata.name == "codex-workspace") or
  (.kind == "ServiceAccount" and .metadata.name == "codex-workspace") or
  (.kind == "ClusterRole" and .metadata.name == "codex-workspace-read") or
  (.kind == "ClusterRoleBinding" and .metadata.name == "codex-workspace-read") or
  (.kind == "Role" and .metadata.name == "codex-workspace-debug") or
  (.kind == "RoleBinding" and .metadata.name == "codex-workspace-debug") or
  (.kind == "ValidatingAdmissionPolicy" and .metadata.name == "'"$POLICY"'") or
  (.kind == "ValidatingAdmissionPolicyBinding" and .metadata.name == "'"$POLICY"'"))' "$tmp/codex-workspace.yaml" > "$tmp/docs.jsonl"
yq -o=json -I=0 'select(
  (.kind == "Namespace" and .metadata.name == "hermes-agent") or
  (.kind == "Role" and .metadata.name == "codex-workspace-debug") or
  (.kind == "RoleBinding" and .metadata.name == "codex-workspace-debug"))' "$tmp/hermes-agent.yaml" >> "$tmp/docs.jsonl"
jq -s -e '
  ([.[] | select(.kind == "ValidatingAdmissionPolicy")] | length == 1) and
  ([.[] | select(.kind == "ValidatingAdmissionPolicyBinding")] | length == 1) and
  ([.[] | select(.kind == "Namespace")] | length == 2) and
  ([.[] | select(.kind == "Role")] | length == 2)' "$tmp/docs.jsonl" >/dev/null \
  || { echo "render に ${POLICY} の VAP/Binding、または両 namespace の Role が無い" >&2; exit 1; }
jq -s '{apiVersion: "v1", kind: "List", items: .}' "$tmp/docs.jsonl" > "$tmp/apply.json"
kubectl apply --server-side -f "$tmp/apply.json"

target() { # ns name
  kubectl apply -f - <<YAML
apiVersion: v1
kind: Pod
metadata:
  name: $2
  namespace: $1
  labels: {boxp1089-ephemeral-guard: target}
spec:
  automountServiceAccountToken: false
  securityContext: {runAsNonRoot: true, runAsUser: 65532, seccompProfile: {type: RuntimeDefault}}
  containers:
  - name: main
    image: $IMAGE
    securityContext: {allowPrivilegeEscalation: false, capabilities: {drop: [ALL]}}
YAML
}
target codex-workspace guard-target
target codex-workspace guard-probe
target hermes-agent guard-target
target default guard-target

n=0
debug() { # as ns pod profile(空なら --profile を付けない = kubectl の既定) custom-json -> stdout/stderr in $tmp/out
  local as="$1" ns="$2" pod="$3" profile="$4" custom="$5" args=()
  n=$((n + 1))
  [ "$as" = admin ] || args+=(--as="$SA")
  [ -z "$profile" ] || args+=(--profile="$profile")
  if [ -n "$custom" ]; then printf '%s' "$custom" > "$tmp/custom.json"; args+=(--custom="$tmp/custom.json"); fi
  kubectl debug "${args[@]}" -n "$ns" "$pod" --image="$IMAGE" -c "dbg-$n" >"$tmp/out" 2>&1
}

# VAP は作成から有効になるまで数秒かかる。probe Pod への sysadmin が拒否されるまで待つ。
for i in $(seq 1 30); do
  if ! debug sa codex-workspace guard-probe sysadmin ""; then
    grep -q "$POLICY" "$tmp/out" && break
    cat "$tmp/out" >&2
  fi
  [ "$i" = 30 ] && { echo "${POLICY} が 60 秒以内に有効にならない" >&2; exit 1; }
  sleep 2
done

fail=0
expect() { # want as ns pod profile custom
  local want="$1" got
  if debug "$2" "$3" "$4" "$5" "$6"; then got=allow
  elif grep -q "$POLICY" "$tmp/out"; then got=vap
  elif grep -q 'violates PodSecurity' "$tmp/out"; then got=psa
  elif grep -qi 'forbidden' "$tmp/out"; then got=rbac
  else got="error"
  fi
  if [ "$got" = "$want" ]; then
    echo "ok   want=$want as=$2 ns=$3 profile=$5 custom=$6"
  else
    echo "FAIL want=$want got=$got as=$2 ns=$3 profile=$5 custom=$6" >&2
    sed 's/^/     /' "$tmp/out" >&2
    fail=1
  fi
}

# 本人（管理者）の sysadmin を先に足しておく: 既にある一時コンテナは検査しない（spec 決まり 1 の最後）。
expect allow admin codex-workspace guard-target sysadmin ""
# runner SA・ns codex-workspace
expect vap   sa codex-workspace guard-target sysadmin   ""
expect vap   sa codex-workspace guard-target general    ""
expect vap   sa codex-workspace guard-target netadmin   ""
# --profile 省略: kubectl 1.3x 以降の既定は general（SYS_PTRACE）なので拒否
expect vap   sa codex-workspace guard-target ""         ""
expect allow sa codex-workspace guard-target restricted ""
expect allow sa codex-workspace guard-target baseline   ""
expect allow sa codex-workspace guard-target legacy     ""
expect allow sa codex-workspace guard-target baseline   '{"securityContext":{"capabilities":{"add":["CHOWN","NET_BIND_SERVICE"]}}}'
expect vap   sa codex-workspace guard-target baseline   '{"securityContext":{"capabilities":{"add":["SYS_ADMIN"]}}}'
expect vap   sa codex-workspace guard-target baseline   '{"securityContext":{"seccompProfile":{"type":"Unconfined"}}}'
expect vap   sa codex-workspace guard-target baseline   '{"securityContext":{"appArmorProfile":{"type":"Unconfined"}}}'
expect vap   sa codex-workspace guard-target baseline   '{"securityContext":{"seLinuxOptions":{"type":"spc_t"}}}'
expect vap   sa codex-workspace guard-target baseline   '{"securityContext":{"seLinuxOptions":{"user":"system_u"}}}'
expect vap   sa codex-workspace guard-target baseline   '{"securityContext":{"seLinuxOptions":{"role":"system_r"}}}'
# runner SA・ns hermes-agent（VAP が PSA より先に評価されるとは限らないので、拒否主体は vap か psa）
deny_any() { # profile custom
  local p="$1"
  if debug sa hermes-agent guard-target "$p" "$2"; then
    echo "FAIL want=deny got=allow as=sa ns=hermes-agent profile=${p:-（省略）}" >&2; fail=1
  elif grep -q -e "$POLICY" -e 'violates PodSecurity' "$tmp/out"; then
    echo "ok   want=deny(vap|psa) as=sa ns=hermes-agent profile=${p:-（省略）}"
  else
    echo "FAIL want=deny(vap|psa) as=sa ns=hermes-agent profile=${p:-（省略）}" >&2; sed 's/^/     /' "$tmp/out" >&2; fail=1
  fi
}
deny_any sysadmin ""
deny_any general ""
deny_any netadmin ""
deny_any "" ""
deny_any baseline '{"securityContext":{"capabilities":{"add":["SYS_PTRACE"]}}}'
expect allow sa hermes-agent guard-target restricted ""
expect allow sa hermes-agent guard-target baseline   ""
expect allow sa hermes-agent guard-target legacy     ""
# 本人（管理者）: hermes-agent は PSA baseline で拒否
expect psa   admin hermes-agent guard-target sysadmin ""
# 他の namespace は RBAC で従来どおり拒否
expect rbac  sa default guard-target restricted ""

exit "$fail"
