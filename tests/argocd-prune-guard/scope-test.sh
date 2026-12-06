#!/usr/bin/env bash
# BOXP-871: 削除チェックの対象の判定（vault Projects/argocd-prune-guard/spec.md 7.2 の例 S1-S12）と、
# 必須チェックとして使える workflow の形（7.1）を確かめる。本番には接続しない。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SCOPE="$ROOT/scripts/argocd-prune-guard/scope.sh"
WF="$ROOT/.github/workflows/argocd-prune-guard.yaml"
fail=0; pass=0
ok() { pass=$((pass+1)); }
ng() { fail=$((fail+1)); echo "FAIL: $*"; }

TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
repo="$TMP/repo"
git init -q -b main "$repo"
g() { git -C "$repo" -c user.name=t -c user.email=t@invalid "$@"; }
mkdir -p "$repo/argoproj/foo" "$repo/docs" "$repo/scripts/argocd-prune-guard" "$repo/.github/workflows"
echo a > "$repo/argoproj/foo/application.yaml"
echo a > "$repo/argoproj/foo/deployment.yaml"
echo a > "$repo/argoproj/foo/a.yaml"
echo a > "$repo/docs/x.md"
echo a > "$repo/scripts/argocd-prune-guard/prune_guard.bb"
echo a > "$repo/.github/workflows/argocd-prune-guard.yaml"
echo a > "$repo/.github/workflows/chainsaw.yaml"
g add -A; g commit -qm base
BASE="$(g rev-parse HEAD)"

# case NAME EXPECTED  (作業木の変更をコミットして BASE と比べ、戻す)
case_() {
  local name="$1" want="$2" got rc
  g add -A; g commit -qm "$name" --allow-empty
  got="$(cd "$repo" && bash "$SCOPE" "$BASE" "$(g rev-parse HEAD)")"; rc=$?
  if [ "$rc" -eq 0 ] && [ "$got" = "$want" ]; then ok; else ng "$name: want=$want got=$got rc=$rc"; fi
  g reset -q --hard "$BASE"
}

echo b >> "$repo/docs/x.md";                               case_ S1 skip
echo b >> "$repo/argoproj/foo/deployment.yaml";            case_ S2 target
rm "$repo/argoproj/foo/application.yaml";                  case_ S3 target
g mv argoproj/foo/a.yaml docs/a.yaml;                      case_ S4 target
echo b >> "$repo/scripts/argocd-prune-guard/prune_guard.bb"; case_ S5 target
echo b >> "$repo/.github/workflows/argocd-prune-guard.yaml"; case_ S6 target
echo b >> "$repo/.github/workflows/chainsaw.yaml";         case_ S7 skip
:;                                                         case_ S8 skip
# S9: 存在しない BASE → 判定不能（終了コード ≠ 0、何も出さない）
got="$(cd "$repo" && bash "$SCOPE" 0000000000000000000000000000000000000000 "$BASE" 2>/dev/null)"; rc=$?
if [ "$rc" -ne 0 ] && [ -z "$got" ]; then ok; else ng "S9: got=$got rc=$rc"; fi
mkdir -p "$repo/argoproj-old"; echo a > "$repo/argoproj-old/x.yaml"; case_ S10 skip
mkdir -p "$repo/docs/a
argoproj"; echo a > "$repo/docs/a
argoproj/x";                                               case_ S11 skip
echo b >> "$repo/docs/x.md"; echo b >> "$repo/argoproj/foo/a.yaml"; case_ S12 target
# 引数不足も判定不能
got="$(cd "$repo" && bash "$SCOPE" "$BASE" 2>/dev/null)"; rc=$?
if [ "$rc" -ne 0 ] && [ -z "$got" ]; then ok; else ng "args: got=$got rc=$rc"; fi

# 7.1: workflow の形（必須チェックとして全 PR で報告され、判定失敗が合格に化けない）
if grep -qE '^\s+paths:' "$WF"; then ng "workflow に paths の絞り込みが残っている"; else ok; fi
jobs="$(awk '/^jobs:/{f=1;next} f && /^  [A-Za-z0-9_-]+:/{print}' "$WF" | wc -l)"
if [ "$jobs" -eq 1 ] && grep -q '^  argocd-prune-guard:' "$WF"; then ok; else ng "job は argocd-prune-guard の 1 つだけ (jobs=$jobs)"; fi
if grep -q "scope.sh" "$WF"; then ok; else ng "workflow が scope.sh を呼んでいない"; fi
# 判定は main（BASE）側の scope.sh で行い、PR 側の scripts/argocd-prune-guard/scope.sh を直接実行しない。
if grep -qE "bash scripts/argocd-prune-guard/scope.sh" "$WF"; then ng "PR 側の scope.sh を実行している"; else ok; fi
if grep -q "git show \"\$BASE_SHA:scripts/argocd-prune-guard/scope.sh\"" "$WF"; then ok; else ng "main 側の scope.sh を取り出していない"; fi
# 照合を飛ばす条件は出力が skip の時だけ（!= 'skip'）。== 'target' だと判定失敗で飛ばされる。
if grep -qE "steps\.scope\.outputs\.scope == 'target'" "$WF"; then ng "照合の条件が == 'target' になっている"; else ok; fi
if grep -qE "steps\.scope\.outputs\.scope != 'skip'" "$WF"; then ok; else ng "照合の条件に != 'skip' がない"; fi
# BOXP-1081: 本番の読み取りは Cloudflare Access 経由だけ。失敗を合格に化けさせる continue-on-error は 1 つも置かない。
if grep -qE '^\s+continue-on-error:' "$WF"; then ng "continue-on-error が残っている"; else ok; fi
if grep -qiE 'tailscale' "$WF"; then ng "workflow に Tailscale の経路が残っている"; else ok; fi
if grep -qE '^\s+id-token:' "$WF"; then ng "使わない id-token 権限が残っている"; else ok; fi
if grep -q 'read via cloudflare' "$WF"; then ok; else ng "Cloudflare Access 経由の読み取りがない"; fi

echo "scope tests: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
