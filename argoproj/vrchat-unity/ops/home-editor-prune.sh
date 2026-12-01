#!/bin/bash
# BOXP-884 TD-03/TD-04: home PVC の ~/Unity/Hub/Editor にある撤去版（PRUNE_VERSION）だけを、未使用を確かめてから
# id ごとに 1 回だけ消す。1 回目（CD-02）は 2022.3.22f1 と見込んだが実物は別版で refused。2 回目は Owner 承認 CD-04
# （選択1）で 6000.6.11f1（本人の projects create 時に公式 CLI 既定で入った版、約 17GB）だけ。
# 3 回目（prune-20261201-3）: 2 回目は同梱の unity_license.json を「ライセンスらしい」と見て refused。同梱品（/opt/unity にも同じ相対パス）は除く。
# 4 回目（prune-20261201-4）: 3 回目は WebGL モジュールの第三者ライセンス表記 unity_license.json（/opt/unity に無い）で refused。
#   名前を Unity の認証ファイル（*.ulf・Unity_lic.*・UnityEntitlementLicense*）に絞る。unity_license.json は該当しない。
# 仕様: vault Projects/vrchat-avatar-on-lolice/home-editor-prune-spec.md
#
# - init container `cli-build` の先頭から呼ばれる（本体コンテナの Hub・Editor が起動する前）。
# - ops/home-editor-prune-id が none 以外で、その id の結果がまだ無いときだけ動く。
# - 現用の Editor（イメージ内 /opt/unity）・ライセンス・キャッシュ・~/My project・/work・PVC サイズには触れない。
# - 前提が 1 つでも欠けたら何も消さずに refused を書く。要約は /work/.ops/home-editor-prune/<id>/summary.txt。
# - 出すのはパス・大きさ・sha256 の先頭だけで、ファイルの中身は出さない。失敗しても exit 0。
set -uo pipefail

OPS_DIR="${VRCHAT_UNITY_OPS_DIR:-/etc/vrchat-unity/ops}"
WORK="${VRCHAT_UNITY_WORK:-/work}"
OPT_UNITY="${OPT_UNITY:-/opt/unity}"
PRUNE_VERSION=6000.6.11f1    # 消す版（CD-04）
CURRENT_VERSION=2022.3.22f1  # 現用版（/opt/unity）。消さない
ID="$(tr -d '[:space:]' < "$OPS_DIR/home-editor-prune-id" 2>/dev/null || echo none)"
[ -z "$ID" ] || [ "$ID" = none ] && exit 0
printf '%s' "$ID" | grep -Eq '^[A-Za-z0-9._-]{1,64}$' || exit 0

OUT="$WORK/.ops/home-editor-prune/$ID"
SUMMARY="$OUT/summary.txt"
if [ -f "$SUMMARY" ] && grep -q '^result: ' "$SUMMARY"; then
  exit 0
fi
mkdir -p "$OUT" || exit 0
: > "$SUMMARY"
say() { echo "$*" | tee -a "$SUMMARY"; }
finish() { say "result: $1"; exit 0; }
avail_m() { df -B1M --output=avail "$HOME" 2>/dev/null | tail -n1 | tr -d ' '; }
# 既知のライセンスの置き場の、名前・大きさ・sha256 先頭 12 文字の一覧（中身は出さない）。
license_list() {
  local p
  for p in "$HOME"/.config/unity3d/Unity/licenses/* "$HOME"/.local/share/unity3d/Unity/Unity_lic.ulf; do
    [ -f "$p" ] || continue
    echo "${p#"$HOME"/} $(stat -c %s "$p") $(sha256sum < "$p" | cut -c1-12)"
  done
}

TARGET="$HOME/Unity/Hub/Editor"
say "home-editor-prune[$ID]: start $(date -u +%FT%TZ) target=~/Unity/Hub/Editor version=$PRUNE_VERSION current=$CURRENT_VERSION phase=init"
[ "$PRUNE_VERSION" = "$CURRENT_VERSION" ] && finish "refused: target is current version"
say "home-avail-before: $(avail_m)M"

# 1. 対象が HOME の PVC 上の実在ディレクトリであること。
[ -L "$TARGET" ] && finish "refused: target is symlink"
[ -d "$TARGET" ] || finish "refused: target missing"
real_target=$(realpath -e "$TARGET") || finish "refused: target unresolvable"
[ "$real_target" = "$(realpath -e "$HOME")/Unity/Hub/Editor" ] || finish "refused: target resolves elsewhere"
[ "$(stat -c %d "$real_target")" = "$(stat -c %d "$HOME")" ] || finish "refused: target on another filesystem"

# 2. 現用 Editor（/opt/unity）が実在し、対象の外にあること。
[ -x "$OPT_UNITY/Editor/Unity" ] || finish "refused: current editor missing"
real_opt=$(realpath -e "$OPT_UNITY") || finish "refused: current editor missing"
case "$real_opt/" in "$real_target"/*) finish "refused: current editor inside target" ;; esac
say "opt-unity-before: ok"

# 3. ops が使う現用版の Editor のリンク（~/.vrchat-unity/editors/<現用版>）が /opt/unity を指すか、無いこと。
LINK="$HOME/.vrchat-unity/editors/$CURRENT_VERSION"
if [ -e "$LINK" ] || [ -L "$LINK" ]; then
  real_link=$(realpath -m "$LINK")
  case "$real_link/" in "$real_target"/*) finish "refused: editor link points into target" ;; esac
  [ "$real_link" = "$real_opt" ] || finish "refused: editor link not /opt/unity"
fi

# 4. HOME 内（対象の外）に対象の中を指すリンクが無いこと。
while IFS= read -r -d '' l; do
  r=$(realpath -m "$l")
  case "$r/" in "$real_target"/*) finish "refused: symlink into target (${l#"$HOME"/})" ;; esac
done < <(find "$HOME" -xdev -maxdepth 6 -path "$real_target" -prune -o -type l -print0 2>/dev/null)

# 5. 消す候補: 対象直下の <版>/Editor/Unity。それ以外は残して名前と大きさを出す。
CAND="$real_target/$PRUNE_VERSION"
for e in "$real_target"/* "$real_target"/.[!.]*; do
  [ -e "$e" ] || [ -L "$e" ] || continue
  [ "$e" = "$CAND" ] && continue
  say "kept: $(basename "$e") $(du -sm "$e" 2>/dev/null | cut -f1)M"
done
{ [ -d "$CAND" ] && [ ! -L "$CAND" ] && [ -f "$CAND/Editor/Unity" ]; } || finish "refused: target version missing"
say "candidate: $PRUNE_VERSION $(du -sm "$CAND" 2>/dev/null | cut -f1)M files=$(find "$CAND" -type f | wc -l)"

# 6. 候補の中にライセンスらしいファイル（*.ulf・Unity_lic.*・UnityEntitlementLicense*）が無いこと。ただし現用 /opt/unity にも同じ相対パスで在るもの（Unity 本体の同梱品。
#    第三者ライセンス表記の unity_license.json は名前が該当しない）は除く。一致したものは名前と大きさだけ出す。
lic_bad=0
while IFS= read -r -d '' f; do
  rel=${f#"$CAND"/}
  if [ -f "$real_opt/$rel" ] && [ ! -L "$real_opt/$rel" ]; then kind=shipped; else kind=not-shipped; lic_bad=1; fi
  say "license-like: $rel $(stat -c %s "$f" 2>/dev/null) $kind"
done < <(find "$CAND" \( -iname '*.ulf' -o -iname 'Unity_lic.*' -o -iname 'UnityEntitlementLicense*' \) -print0 2>/dev/null)
[ "$lic_bad" = 0 ] || finish "refused: license-like file in target"

# 7. 候補の中を実行中・開いているプロセスが無いこと（見えるのは同じ Pod の init 内だけ。本体コンテナは未起動）。
for p in /proc/[0-9]*; do
  [ "${p#/proc/}" = "$$" ] && continue
  for f in "$p/exe" "$p/cwd" "$p"/fd/*; do
    r=$(readlink "$f" 2>/dev/null) || continue
    case "$r/" in "$CAND"/*) finish "refused: in use (pid ${p#/proc/})" ;; esac
  done
done

LIC_BEFORE=$(license_list)
before=$(avail_m)
rm -rf --one-file-system -- "$CAND"
rc=$?
rmdir "$real_target" 2>/dev/null && say "target-dir: removed (empty)"
after=$(avail_m)
say "removed: $PRUNE_VERSION rc=$rc"
say "freed: $((after - before))M"
say "home-avail: ${after}M"
[ "$after" -ge 2048 ] && say "cd01: met" || say "cd01: not-met"

bad=
[ -e "$CAND" ] && bad="$bad candidate-remains"
[ -x "$OPT_UNITY/Editor/Unity" ] && say "opt-unity: ok" || { say "opt-unity: missing"; bad="$bad opt-unity"; }
if [ -e "$LINK" ] || [ -L "$LINK" ]; then
  [ "$(realpath -m "$LINK")" = "$real_opt" ] && say "editor-link: ok" || { say "editor-link: changed"; bad="$bad editor-link"; }
else
  say "editor-link: ok (absent)"
fi
LIC_AFTER=$(license_list)
[ "$LIC_BEFORE" = "$LIC_AFTER" ] && say "license: unchanged files=$(printf '%s' "$LIC_AFTER" | grep -c .)" \
  || { say "license: changed"; bad="$bad license"; }
refs=$(grep -rlsF "Unity/Hub/Editor" "$HOME/.config/UnityHub" "$HOME/.config/unityhub" --include='*.json' 2>/dev/null \
  | sed "s#^$HOME/#~/#" | head -n 5 | tr '\n' ' ')
say "hub-refs: ${refs:-none}"
[ -z "$bad" ] && [ "$rc" = 0 ] && finish "ok" || finish "failed:${bad:- rm rc=$rc}"
