#!/usr/bin/env bash
# BOXP-1089: hermes-agent の PSA baseline と本番 Pod 定義の互換性。
set -euo pipefail
: "${REPO_ROOT:?REPO_ROOT is required}"
"$REPO_ROOT/tests/workflows/require-isolated-kind.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
if [ -n "${MANIFEST_DIR:-}" ] && [ -f "$MANIFEST_DIR/hermes-agent.yaml" ]; then
  cp "$MANIFEST_DIR/hermes-agent.yaml" "$tmp/render.yaml"
else
  kustomize build "$REPO_ROOT/argoproj/hermes-agent" > "$tmp/render.yaml"
fi

yq -o=json 'select(.kind == "Namespace" and .metadata.name == "hermes-agent")' "$tmp/render.yaml" > "$tmp/ns.json"
for mode in enforce warn audit; do
  jq -e --arg m "$mode" '.metadata.labels["pod-security.kubernetes.io/" + $m] == "baseline"' "$tmp/ns.json" >/dev/null \
    || { echo "Namespace hermes-agent に pod-security.kubernetes.io/${mode}=baseline が無い" >&2; exit 1; }
done
kubectl apply --server-side -f "$tmp/ns.json"
for i in $(seq 1 30); do
  kubectl get serviceaccount default -n hermes-agent >/dev/null 2>&1 && break
  [ "$i" = 30 ] && { echo "default ServiceAccount が作られない" >&2; exit 1; }
  sleep 1
done

# 本番 Deployment の Pod テンプレートを、そのまま Pod として server-side dry-run する（PSA は Pod にだけ効く）。
yq -o=json 'select(.kind == "Deployment" and .metadata.name == "hermes-agent")' "$tmp/render.yaml" \
  | jq '{apiVersion: "v1", kind: "Pod",
         metadata: {name: "psa-probe", namespace: "hermes-agent", labels: .spec.template.metadata.labels,
                   annotations: (.spec.template.metadata.annotations // {})},
         spec: .spec.template.spec}' > "$tmp/pod.json"
kubectl create --dry-run=server -f "$tmp/pod.json" > "$tmp/ok.out" 2>&1 \
  || { cat "$tmp/ok.out" >&2; echo "本番の Pod 定義が baseline で拒否された" >&2; exit 1; }
if grep -qi 'warning' "$tmp/ok.out"; then cat "$tmp/ok.out" >&2; echo "PSA の警告が出た" >&2; exit 1; fi
echo "ok   本番 Pod 定義は baseline で作成できる"

# 特権コンテナは拒否される。
kubectl create --dry-run=server -f - > "$tmp/ng.out" 2>&1 <<'YAML' && { cat "$tmp/ng.out" >&2; echo "特権 Pod が通った" >&2; exit 1; }
apiVersion: v1
kind: Pod
metadata: {name: psa-privileged-probe, namespace: hermes-agent}
spec:
  automountServiceAccountToken: false
  containers:
  - name: main
    image: registry.k8s.io/pause:3.10
    securityContext: {privileged: true}
YAML
grep -q 'violates PodSecurity "baseline' "$tmp/ng.out" || { cat "$tmp/ng.out" >&2; echo "拒否理由が PSA baseline でない" >&2; exit 1; }
echo "ok   特権 Pod は PSA baseline で拒否される"
