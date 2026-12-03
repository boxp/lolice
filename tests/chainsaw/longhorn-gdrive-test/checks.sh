#!/usr/bin/env bash
# BOXP-926 TD-05: 比較 Job の隔離方式（argoproj/longhorn-gdrive-test/isolated-compare）の確認。
# 期待値は Obsidian Projects/longhorn-gdrive-test/block-compare-isolation-BOXP-926.md §3・§5・§9 の表。
# 隔離 kind（chainsaw-test.yaml の先頭で require-isolated-kind.sh が確認する）だけで動かす。
#
#   checks.sh setup        Longhorn CRD（固定版・sha256 照合）と模擬の本番 / BOXP-891 資源、隔離方式を適用
#   checks.sh permissions  SA block-compare として許可 / 拒否を確かめる（拒否は理由の層まで照合）
#   checks.sh network      Calico の既定拒否で longhorn-backend・rclone-s3 に届かないこと（対照 Pod からは届く）
#   checks.sh diagnose     失敗時の状態
set -euo pipefail

REPO_ROOT="${REPO_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)}"
ISOLATION_DIR="$REPO_ROOT/argoproj/longhorn-gdrive-test/isolated-compare"
LONGHORN_VERSION=v1.12.2 # argoproj/longhorn/application.yaml の chart と同じ版
LONGHORN_MANIFEST_SHA256=677fe36348a1be8c2d7c69842d27c2430a8a0ff490d240cd166aca6620e766fc
NS=boxp926-compare
SA_USER="system:serviceaccount:${NS}:block-compare"
AS_SA=(--as="$SA_USER" --as-group=system:serviceaccounts --as-group="system:serviceaccounts:${NS}" --as-group=system:authenticated)
AS_DEFAULT_SA=(--as="system:serviceaccount:${NS}:default" --as-group=system:serviceaccounts --as-group="system:serviceaccounts:${NS}" --as-group=system:authenticated)

# 拒否の理由（どの層で止まったか）。理由が違う拒否は失敗とする。
RBAC="is forbidden: User \"${SA_USER}\" cannot"
VAP="boxp926-compare-guard"
PSA="violates PodSecurity"

failures=0
ok() { printf 'ok    %s\n' "$1"; }
ng() { printf 'FAIL  %s\n      %s\n' "$1" "$2" >&2; failures=$((failures + 1)); }

# expect_allow <説明> <command...>
expect_allow() {
  local desc="$1" out
  shift
  if out="$("$@" 2>&1)"; then ok "allow: $desc"; else ng "expected allow: $desc" "$out"; fi
}
# expect_deny <説明> <理由の正規表現> <command...>
expect_deny() {
  local desc="$1" reason="$2" out
  shift 2
  if out="$("$@" 2>&1)"; then
    ng "expected deny: $desc" "allowed: $out"
  elif grep -qE -- "$reason" <<<"$out"; then
    ok "deny:  $desc"
  else
    ng "expected deny by /$reason/: $desc" "$out"
  fi
}
finish() {
  if [ "$failures" -ne 0 ]; then
    echo "$failures check(s) failed" >&2
    exit 1
  fi
  echo "all checks passed"
}

# SA として作る（dry-run=server は admission を全部通るが保存しない）。
sa_dry() { kubectl "${AS_SA[@]}" create --dry-run=server -o name -f - <<<"$1"; }
sa_create() { kubectl "${AS_SA[@]}" create -o name -f - <<<"$1"; }
admin_dry() { kubectl create --dry-run=server -o name -f - <<<"$1"; }

# --- manifests ---------------------------------------------------------------
# lh_volume <name> <backupTargetName> [replicas] [size] [blockSize] [extra spec lines]
lh_volume() {
  cat <<EOF
apiVersion: longhorn.io/v1beta2
kind: Volume
metadata:
  name: $1
  namespace: longhorn-system
spec:
  backupTargetName: $2
  numberOfReplicas: ${3:-1}
  size: "${4:-2147483648}"
  backupBlockSize: "${5:-2097152}"
  frontend: blockdev
${6:-}
EOF
}
lh_snapshot() {
  cat <<EOF
apiVersion: longhorn.io/v1beta2
kind: Snapshot
metadata:
  name: $1
  namespace: longhorn-system
spec:
  volume: $2
  createSnapshot: true
EOF
}
# lh_backup <name> <snapshot> <backup-volume label> <backup-target label>
lh_backup() {
  cat <<EOF
apiVersion: longhorn.io/v1beta2
kind: Backup
metadata:
  name: $1
  namespace: longhorn-system
  labels:
    backup-volume: $3
    backup-target: $4
spec:
  snapshotName: $2
  backupMode: incremental
EOF
}
lh_backup_volume() {
  cat <<EOF
apiVersion: longhorn.io/v1beta2
kind: BackupVolume
metadata:
  name: $1
  namespace: longhorn-system
  labels:
    backup-volume: $2
    backup-target: $3
spec:
  volumeName: $2
  backupTargetName: $3
EOF
}
# pv <name> <volumeHandle> [extra csi lines] [reclaimPolicy]
pv() {
  cat <<EOF
apiVersion: v1
kind: PersistentVolume
metadata:
  name: $1
spec:
  capacity:
    storage: 2Gi
  accessModes: [ReadWriteOnce]
  persistentVolumeReclaimPolicy: ${4:-Delete}
  storageClassName: longhorn-static
  claimRef:
    namespace: ${NS}
    name: $1
  csi:
    driver: driver.longhorn.io
    volumeHandle: $2
    fsType: ext4
${3:-}
EOF
}
pv_hostpath() {
  cat <<EOF
apiVersion: v1
kind: PersistentVolume
metadata:
  name: $1
spec:
  capacity:
    storage: 2Gi
  accessModes: [ReadWriteOnce]
  persistentVolumeReclaimPolicy: Delete
  storageClassName: longhorn-static
  claimRef:
    namespace: ${NS}
    name: $1
  hostPath:
    path: /var/lib/longhorn
EOF
}
# pvc <name> <volumeName or ""> <storageClassName or "">
pvc() {
  printf 'apiVersion: v1\nkind: PersistentVolumeClaim\nmetadata:\n  name: %s\n  namespace: %s\nspec:\n  accessModes: [ReadWriteOnce]\n  resources:\n    requests:\n      storage: 2Gi\n' "$1" "$NS"
  [ -n "$2" ] && printf '  volumeName: %s\n' "$2"
  [ -n "$3" ] && printf '  storageClassName: %s\n' "$3"
  return 0
}
# 書込 Pod（restricted に合う）。<name> <extra pod spec lines> <volumes block>
pod() {
  cat <<EOF
apiVersion: v1
kind: Pod
metadata:
  name: $1
  namespace: ${NS}
  labels:
    app: boxp926-data
spec:
  automountServiceAccountToken: false
  securityContext:
    runAsNonRoot: true
    runAsUser: 65534
    seccompProfile:
      type: RuntimeDefault
${2:-}
  containers:
    - name: write
      image: python:3.13-alpine
      command: ["sleep", "1"]
      securityContext:
        allowPrivilegeEscalation: false
        capabilities:
          drop: [ALL]
      volumeMounts:
        - name: data
          mountPath: /data
  volumes:
${3:-    - name: data
      persistentVolumeClaim:
        claimName: boxp926-a}
EOF
}

# --- setup -------------------------------------------------------------------
setup() {
  local tmp i
  tmp="$(mktemp -d)"
  curl -fsSL --retry 3 --retry-all-errors --retry-delay 5 -o "$tmp/longhorn.yaml" \
    "https://raw.githubusercontent.com/longhorn/longhorn/${LONGHORN_VERSION}/deploy/longhorn.yaml"
  echo "${LONGHORN_MANIFEST_SHA256}  $tmp/longhorn.yaml" | sha256sum -c -
  # CRD だけ。Longhorn の manager・webhook は動かさない（作った CR は誰も処理しない）。
  yq 'select(.kind == "CustomResourceDefinition")' "$tmp/longhorn.yaml" | kubectl apply --server-side -f - >/dev/null
  kubectl wait --for=condition=established --timeout=60s \
    crd/volumes.longhorn.io crd/snapshots.longhorn.io crd/backups.longhorn.io \
    crd/backupvolumes.longhorn.io crd/backuptargets.longhorn.io crd/settings.longhorn.io \
    crd/networkpolicies.projectcalico.org

  # 模擬の本番 / BOXP-891 / 共有中継。Secret は合成値だけ。
  kubectl apply --server-side -f - >/dev/null <<EOF
apiVersion: v1
kind: Namespace
metadata:
  name: longhorn-system
---
apiVersion: v1
kind: Namespace
metadata:
  name: longhorn-gdrive-test
---
apiVersion: v1
kind: Namespace
metadata:
  name: boxp926-outside
---
apiVersion: v1
kind: ServiceAccount
metadata:
  name: consent
  namespace: longhorn-gdrive-test
---
apiVersion: v1
kind: ServiceAccount
metadata:
  name: capacity-test
  namespace: longhorn-gdrive-test
---
apiVersion: v1
kind: Secret
metadata:
  name: rclone-drive-token
  namespace: longhorn-gdrive-test
stringData:
  token: synthetic-not-a-real-token
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: rclone-s3
  namespace: longhorn-gdrive-test
spec:
  replicas: 1
  selector:
    matchLabels: {app: boxp891-rclone-s3}
  template:
    metadata:
      labels: {app: boxp891-rclone-s3}
    spec:
      terminationGracePeriodSeconds: 1
      automountServiceAccountToken: false
      containers:
        - name: rclone
          image: python:3.13-alpine
          command: ["python", "-u", "-m", "http.server", "8080"]
---
apiVersion: v1
kind: Service
metadata:
  name: rclone-s3
  namespace: longhorn-gdrive-test
spec:
  selector: {app: boxp891-rclone-s3}
  ports: [{port: 8080, targetPort: 8080}]
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: longhorn-backend
  namespace: longhorn-system
spec:
  replicas: 1
  selector:
    matchLabels: {app: longhorn-manager}
  template:
    metadata:
      labels: {app: longhorn-manager}
    spec:
      terminationGracePeriodSeconds: 1
      automountServiceAccountToken: false
      containers:
        - name: manager
          image: python:3.13-alpine
          command: ["python", "-u", "-m", "http.server", "9500"]
---
apiVersion: v1
kind: Service
metadata:
  name: longhorn-backend
  namespace: longhorn-system
spec:
  selector: {app: longhorn-manager}
  ports: [{port: 9500, targetPort: 9500}]
---
apiVersion: longhorn.io/v1beta2
kind: BackupTarget
metadata:
  name: default
  namespace: longhorn-system
spec:
  backupTargetURL: s3://example-production-bucket@ap-northeast-1/
  pollInterval: 1h0m0s
---
apiVersion: longhorn.io/v1beta2
kind: BackupTarget
metadata:
  name: gdrive-test-891
  namespace: longhorn-system
spec:
  backupTargetURL: s3://longhorn-gdrive-test@us-east-1/
  pollInterval: 10m0s
EOF
  {
    lh_volume pvc-0000prod default 2 10737418240; echo '---'
    lh_volume boxp891-c1-src gdrive-test-891 1 32212254720; echo '---'
    lh_backup_volume boxp891-c1-src-27d8c37d boxp891-c1-src gdrive-test-891; echo '---'
    lh_backup_volume pvc-0000prod-18292960 pvc-0000prod default; echo '---'
    lh_backup_volume boxp926-a-0123abcd boxp926-a gdrive-test-891; echo '---'
    lh_backup_volume boxp926-a-9999dead boxp926-a default; echo '---'
    lh_backup backup-0000prod snap-0000prod pvc-0000prod default
  } | kubectl apply --server-side -f - >/dev/null

  # 隔離方式（本番には適用しない kustomization）。
  # Calico の NetworkPolicy は calico-webhooks（tiered-rbac）を通るので、その起動を待ってから
  # 適用し、起動直後の接続拒否は数回まで適用し直す（CI は calico-node の Ready までしか待たない）。
  for i in $(seq 1 60); do
    kubectl get deployment/calico-webhooks -n calico-system >/dev/null 2>&1 && break
    sleep 3
  done
  kubectl wait --for=condition=Available --timeout=240s -n calico-system deployment/calico-webhooks
  kustomize build "$ISOLATION_DIR" > "$tmp/isolation.yaml"
  for i in $(seq 1 10); do
    if kubectl apply --server-side -f "$tmp/isolation.yaml"; then break; fi
    if [ "$i" -eq 10 ]; then echo "isolation manifests could not be applied" >&2; return 1; fi
    sleep 6
  done

  # VAP は作成後に効き始めるまで少し掛かる。明らかに拒否されるべき要求が拒否されるまで待つ。
  # pipefail の下で「拒否（非0）| grep」は grep が当たっても偽になるので、出力を受けてから見る。
  local out
  for i in $(seq 1 60); do
    out="$(sa_dry "$(lh_volume boxp926-a default)" 2>&1)" || true
    if grep -q "$VAP" <<<"$out"; then
      echo "admission policy active after ${i} attempt(s)"
      return 0
    fi
    sleep 2
  done
  echo "admission policy did not become active" >&2
  kubectl get validatingadmissionpolicy boxp926-compare-guard -o yaml >&2 || true
  return 1
}

# --- permissions -------------------------------------------------------------
permissions() {
  echo "== policy の型検査"
  local warnings
  warnings="$(kubectl get validatingadmissionpolicy boxp926-compare-guard -o jsonpath='{.status.typeChecking.expressionWarnings}' 2>&1)" || warnings="policy not found: $warnings"
  if [ -z "$warnings" ]; then ok "typeChecking: no warnings"; else ng "typeChecking warnings" "$warnings"; fi

  echo "== 試験資源（許可）"
  expect_allow "volume boxp926-a (gdrive-test-891, 1 replica, 2Gi, 2097152)" sa_create "$(lh_volume boxp926-a gdrive-test-891)"
  expect_allow "volume boxp926-b (16777216)" sa_dry "$(lh_volume boxp926-b gdrive-test-891 1 2147483648 16777216)"
  expect_allow "snapshot boxp926-a-snap of boxp926-a" sa_create "$(lh_snapshot boxp926-a-snap boxp926-a)"
  expect_allow "backup boxp926-a-bk" sa_create "$(lh_backup boxp926-a-bk boxp926-a-snap boxp926-a gdrive-test-891)"
  expect_allow "PV boxp926-a (static driver.longhorn.io)" sa_create "$(pv boxp926-a boxp926-a)"
  expect_allow "PVC boxp926-a bound to PV boxp926-a" sa_create "$(pvc boxp926-a boxp926-a longhorn-static)"
  expect_allow "write Pod with PVC boxp926-a (default SA, restricted)" sa_dry "$(pod boxp926-write)"
  expect_allow "list volumes / backups / backupvolumes / backuptargets" \
    kubectl "${AS_SA[@]}" get -n longhorn-system volumes.longhorn.io,backups.longhorn.io,backupvolumes.longhorn.io,backuptargets.longhorn.io
  expect_allow "list relay pods in longhorn-gdrive-test" kubectl "${AS_SA[@]}" get pods -n longhorn-gdrive-test
  expect_allow "delete BackupVolume boxp926-a-0123abcd (boxp926-a on gdrive-test-891)" \
    kubectl "${AS_SA[@]}" delete -n longhorn-system backupvolumes.longhorn.io boxp926-a-0123abcd --wait=false
  expect_allow "delete PVC boxp926-a" kubectl "${AS_SA[@]}" delete -n "$NS" pvc boxp926-a --wait=false
  expect_allow "delete PV boxp926-a" kubectl "${AS_SA[@]}" delete pv boxp926-a --wait=false
  expect_allow "delete backup boxp926-a-bk" kubectl "${AS_SA[@]}" delete -n longhorn-system backups.longhorn.io boxp926-a-bk --wait=false
  expect_allow "delete snapshot boxp926-a-snap" kubectl "${AS_SA[@]}" delete -n longhorn-system snapshots.longhorn.io boxp926-a-snap --wait=false
  expect_allow "delete volume boxp926-a" kubectl "${AS_SA[@]}" delete -n longhorn-system volumes.longhorn.io boxp926-a --wait=false

  echo "== 資格情報・共有中継（拒否）"
  expect_deny "get Secret rclone-drive-token (longhorn-gdrive-test)" "$RBAC" \
    kubectl "${AS_SA[@]}" get secret -n longhorn-gdrive-test rclone-drive-token
  expect_deny "list Secrets in all namespaces" "$RBAC" kubectl "${AS_SA[@]}" get secrets -A
  expect_deny "create Secret in boxp926-compare" "$RBAC" \
    kubectl "${AS_SA[@]}" create secret generic x -n "$NS" --from-literal=a=b --dry-run=server
  expect_deny "scale deployment rclone-s3" "$RBAC" \
    kubectl "${AS_SA[@]}" scale deployment rclone-s3 -n longhorn-gdrive-test --replicas=0
  expect_deny "create Pod in longhorn-gdrive-test (borrowing SA consent)" "$RBAC" \
    sa_dry "$(pod borrow '  serviceAccountName: consent' | sed "s/namespace: ${NS}/namespace: longhorn-gdrive-test/")"
  expect_deny "delete relay Pods in longhorn-gdrive-test" "$RBAC" \
    kubectl "${AS_SA[@]}" delete pod -n longhorn-gdrive-test rclone-s3-0 --dry-run=server
  expect_deny "Pod in boxp926-compare with serviceAccountName consent" "consent.*not found|$VAP" \
    sa_dry "$(pod borrow '  serviceAccountName: consent')"
  expect_deny "Pod in boxp926-compare with serviceAccountName block-compare" "$VAP" \
    sa_dry "$(pod borrow '  serviceAccountName: block-compare')"
  expect_deny "default SA of boxp926-compare reads relay pods" "is forbidden" \
    kubectl "${AS_DEFAULT_SA[@]}" get pods -n longhorn-gdrive-test

  echo "== 本番 S3・名前・本番データ（拒否）"
  expect_deny "volume boxp926-a with backupTargetName default" "$VAP" sa_dry "$(lh_volume boxp926-a default)"
  expect_deny "volume boxp926-x" "$VAP" sa_dry "$(lh_volume boxp926-x gdrive-test-891)"
  expect_deny "volume boxp926-a with 2 replicas" "$VAP" sa_dry "$(lh_volume boxp926-a gdrive-test-891 2)"
  expect_deny "volume boxp926-a of 10Gi" "$VAP" sa_dry "$(lh_volume boxp926-a gdrive-test-891 1 10737418240)"
  # Longhorn v1.12.2 の CRD は backupBlockSize を 2097152|16777216 の enum に限るので、そこで先に止まってもよい。
  expect_deny "volume boxp926-a with block size 4194304" "$VAP|spec.backupBlockSize: Unsupported value" \
    sa_dry "$(lh_volume boxp926-a gdrive-test-891 1 2147483648 4194304)"
  expect_deny "volume boxp926-a fromBackup a production backup" "$VAP" \
    sa_dry "$(lh_volume boxp926-a gdrive-test-891 1 2147483648 2097152 '  fromBackup: s3://example-production-bucket@ap-northeast-1/?backup=backup-0000prod&volume=pvc-0000prod')"
  expect_deny "volume boxp926-a cloned from the production volume" "$VAP" \
    sa_dry "$(lh_volume boxp926-a gdrive-test-891 1 2147483648 2097152 '  dataSource: vol://pvc-0000prod')"
  expect_deny "snapshot of the production volume" "$VAP" sa_dry "$(lh_snapshot boxp926-a-snap pvc-0000prod)"
  expect_deny "snapshot with another name" "$VAP" sa_dry "$(lh_snapshot snap-x boxp926-a)"
  expect_deny "backup labelled with the production volume" "$VAP" \
    sa_dry "$(lh_backup boxp926-a-bk boxp926-a-snap pvc-0000prod gdrive-test-891)"
  expect_deny "backup labelled with backup-target default" "$VAP" \
    sa_dry "$(lh_backup boxp926-a-bk boxp926-a-snap boxp926-a default)"
  expect_deny "backup of the production snapshot" "$VAP" \
    sa_dry "$(lh_backup boxp926-a-bk snap-0000prod boxp926-a gdrive-test-891)"
  expect_deny "PV boxp926-b pointing at the production volume" "$VAP" sa_dry "$(pv boxp926-b pvc-0000prod)"
  expect_deny "PV boxp926-b with nodePublishSecretRef" "$VAP" \
    sa_dry "$(pv boxp926-b boxp926-b '    nodePublishSecretRef: {name: rclone-drive-token, namespace: longhorn-gdrive-test}')"
  expect_deny "PV boxp926-b with Retain" "$VAP" sa_dry "$(pv boxp926-b boxp926-b '' Retain)"
  expect_deny "hostPath PV boxp926-b" "$VAP" sa_dry "$(pv_hostpath boxp926-b)"
  expect_deny "PV with another name" "$VAP" sa_dry "$(pv other-pv other-pv)"

  echo "== BOXP-891 の保全対象・本番（拒否）"
  expect_deny "delete BackupVolume boxp891-c1-src-27d8c37d" "$VAP" \
    kubectl "${AS_SA[@]}" delete -n longhorn-system backupvolumes.longhorn.io boxp891-c1-src-27d8c37d --dry-run=server
  expect_deny "delete production BackupVolume" "$VAP" \
    kubectl "${AS_SA[@]}" delete -n longhorn-system backupvolumes.longhorn.io pvc-0000prod-18292960 --dry-run=server
  expect_deny "delete BackupVolume of boxp926-a on target default" "$VAP" \
    kubectl "${AS_SA[@]}" delete -n longhorn-system backupvolumes.longhorn.io boxp926-a-9999dead --dry-run=server
  expect_deny "delete volume boxp891-c1-src" "$RBAC" \
    kubectl "${AS_SA[@]}" delete -n longhorn-system volumes.longhorn.io boxp891-c1-src --dry-run=server
  expect_deny "delete production volume" "$RBAC" \
    kubectl "${AS_SA[@]}" delete -n longhorn-system volumes.longhorn.io pvc-0000prod --dry-run=server
  expect_deny "delete production backup" "$RBAC" \
    kubectl "${AS_SA[@]}" delete -n longhorn-system backups.longhorn.io backup-0000prod --dry-run=server

  echo "== 書換・設定（拒否）"
  expect_deny "patch production volume numberOfReplicas" "$RBAC" \
    kubectl "${AS_SA[@]}" patch -n longhorn-system volumes.longhorn.io pvc-0000prod --type=merge -p '{"spec":{"numberOfReplicas":1}}' --dry-run=server
  expect_deny "patch BackupTarget gdrive-test-891" "$RBAC" \
    kubectl "${AS_SA[@]}" patch -n longhorn-system backuptargets.longhorn.io gdrive-test-891 --type=merge -p '{"spec":{"pollInterval":"1s"}}' --dry-run=server
  expect_deny "list Longhorn settings" "$RBAC" kubectl "${AS_SA[@]}" get -n longhorn-system settings.longhorn.io

  echo "== ノード・動的確保（拒否）"
  expect_deny "privileged Pod in boxp926-compare (even as cluster admin)" "$PSA" \
    admin_dry "$(pod priv '  hostNetwork: true')"
  expect_deny "hostPath Pod in boxp926-compare" "$PSA|$VAP" \
    sa_dry "$(pod hp '' '    - name: data
      hostPath:
        path: /var/lib/longhorn')"
  expect_deny "generic ephemeral volume (dynamic Longhorn volume)" "$VAP" \
    sa_dry "$(pod eph '' '    - name: data
      ephemeral:
        volumeClaimTemplate:
          spec:
            accessModes: [ReadWriteOnce]
            storageClassName: longhorn
            resources: {requests: {storage: 1Gi}}')"
  expect_deny "PVC with storageClassName longhorn (dynamic)" "$VAP|exceeded quota" sa_dry "$(pvc boxp926-b '' longhorn)"
  expect_deny "PVC with storageClassName standard" "$VAP" sa_dry "$(pvc boxp926-b boxp926-b standard)"
  expect_deny "PVC without storageClassName" "$VAP" sa_dry "$(pvc boxp926-b boxp926-b '')"
  expect_deny "PVC boxp926-b bound to another PV" "$VAP" sa_dry "$(pvc boxp926-b pvc-0000prod longhorn-static)"
  expect_deny "dynamic PVC in boxp926-compare even as cluster admin (ResourceQuota)" "exceeded quota" \
    admin_dry "$(pvc dyn '' longhorn)"

  echo "== 範囲（VAP はこの SA だけ）"
  expect_allow "cluster admin creates volume boxp926-z on target default" admin_dry "$(lh_volume boxp926-z default 2 10737418240)"

  finish
}

# --- network -----------------------------------------------------------------
probe_pod() { # <name> <namespace> <app label>
  cat <<EOF
apiVersion: v1
kind: Pod
metadata:
  name: $1
  namespace: $2
  labels:
    app: $3
spec:
  terminationGracePeriodSeconds: 1
  automountServiceAccountToken: false
  securityContext:
    runAsNonRoot: true
    runAsUser: 65534
    seccompProfile:
      type: RuntimeDefault
  containers:
    - name: probe
      image: python:3.13-alpine
      command: ["python", "-c", "import time; time.sleep(3600)"]
      securityContext:
        allowPrivilegeEscalation: false
        capabilities:
          drop: [ALL]
EOF
}
# connect <ns> <pod> <host> <port>: 0 = 接続できた
connect() {
  kubectl exec -i -n "$1" "$2" -- python - "$3" "$4" <<'PY'
import socket, sys
try:
    socket.create_connection((sys.argv[1], int(sys.argv[2])), 4).close()
except Exception as e:
    print(type(e).__name__, file=sys.stderr)
    sys.exit(3)
PY
}
resolves() {
  kubectl exec -i -n "$1" "$2" -- python -c "import socket,sys; socket.gethostbyname(sys.argv[1])" "$3"
}
# 届かないこと。Calico の反映遅れで誤って「届く」とならないよう 30 秒まで見直す（ずっと届けば失敗）。
expect_unreachable() {
  local desc="$1" i
  shift
  for i in $(seq 1 10); do
    if ! connect "$@" >/dev/null 2>&1; then ok "unreachable: $desc"; return 0; fi
    sleep 3
  done
  ng "expected unreachable: $desc" "connected on every attempt"
}

network() {
  {
    probe_pod probe-job "$NS" boxp926-compare; echo '---'
    probe_pod probe-data "$NS" boxp926-data; echo '---'
    probe_pod control boxp926-outside control
  } | kubectl apply -f -
  kubectl wait --for=condition=Available --timeout=240s -n longhorn-system deployment/longhorn-backend
  kubectl wait --for=condition=Available --timeout=240s -n longhorn-gdrive-test deployment/rclone-s3
  kubectl wait --for=condition=Ready --timeout=240s -n "$NS" pod/probe-job pod/probe-data
  kubectl wait --for=condition=Ready --timeout=240s -n boxp926-outside pod/control

  local backend=longhorn-backend.longhorn-system.svc.cluster.local relay=rclone-s3.longhorn-gdrive-test.svc.cluster.local
  # 対照: 名前空間の外からは届く（宛先が生きていることの確認）。
  expect_allow "control -> longhorn-backend:9500" connect boxp926-outside control "$backend" 9500
  expect_allow "control -> rclone-s3:8080" connect boxp926-outside control "$relay" 8080
  # Job と同じラベル: DNS は引けるが、Longhorn 管理 API・中継には届かない。
  expect_allow "probe-job resolves longhorn-backend (kube-dns allowed)" resolves "$NS" probe-job "$backend"
  expect_unreachable "probe-job -> longhorn-backend:9500" "$NS" probe-job "$backend" 9500
  expect_unreachable "probe-job -> rclone-s3:8080" "$NS" probe-job "$relay" 8080
  # 書込 Pod のラベル: 通信なし（宛先は IP で指定）。
  local backend_ip relay_ip
  backend_ip="$(kubectl get svc -n longhorn-system longhorn-backend -o jsonpath='{.spec.clusterIP}')"
  relay_ip="$(kubectl get svc -n longhorn-gdrive-test rclone-s3 -o jsonpath='{.spec.clusterIP}')"
  expect_unreachable "probe-data -> longhorn-backend:9500" "$NS" probe-data "$backend_ip" 9500
  expect_unreachable "probe-data -> rclone-s3:8080" "$NS" probe-data "$relay_ip" 8080
  # 中継のログは読める（403/429・DRIVE-ABOUT 行の確認用）。
  local relay_pod
  relay_pod="$(kubectl "${AS_SA[@]}" get pods -n longhorn-gdrive-test -l app=boxp891-rclone-s3 -o jsonpath='{.items[0].metadata.name}')"
  expect_allow "read relay pod log as block-compare" kubectl "${AS_SA[@]}" logs -n longhorn-gdrive-test "$relay_pod" --tail=5
  finish
}

diagnose() {
  kubectl get pods -n "$NS" -o wide || true
  kubectl get pods -n boxp926-outside -o wide || true
  kubectl get pods -n longhorn-system -o wide || true
  kubectl get pods -n longhorn-gdrive-test -o wide || true
  kubectl get networkpolicies.projectcalico.org -n "$NS" -o yaml || true
  kubectl get validatingadmissionpolicy boxp926-compare-guard -o yaml || true
}

case "${1:-}" in
  setup) setup ;;
  permissions) permissions ;;
  network) network ;;
  diagnose) diagnose ;;
  *) echo "usage: $0 setup|permissions|network|diagnose" >&2; exit 2 ;;
esac
