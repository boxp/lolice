#!/bin/bash
# series.bb（更新先の台帳）の試験（BOXP-1489）。期待値は vault の Projects/hitohako-3d/vrchat-update-spec.md 2・3節から。通信なし: bash tests/vrchat-unity/hitohako-series-test.sh
set -u; R="$(cd "$(dirname "$0")/../.." && pwd)"; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT; L=$T/l.json; F=0; I=avtr_11111111-2222-3333-4444-555555555555; O=avtr_99999999-2222-3333-4444-555555555555
s() { bb "$R/scripts/vrchat-unity/hitohako-update/series.bb" "$@" --ledger "$L" > "$T/out" 2>&1; }
ok() { local n=$1; shift; if "$@"; then echo "ok   $n"; else echo "FAIL $n: $(cat "$T/out")"; F=1; fi; }
no() { # 名前 理由の一部 命令…: 理由を付けて止まり、台帳は変わらない
  local n=$1 w=$2 b; shift 2; b=$(sha256sum < "$L"); if ! s "$@" && grep -qF "止めました: " "$T/out" && grep -qF "$w" "$T/out" && [ "$b" = "$(sha256sum < "$L")" ]; then echo "ok   $n"; else echo "FAIL $n: $(cat "$T/out")"; F=1; fi; }
is() { [ "$(jq -r "$1" "$L")" = "$2" ]; }
fresh() { jq -n --arg o $O '{series: {a: {set: "x", waiting: "まだ", current: null, retired: [{id: $o, revision: 21}]}, b: {set: "y", current: null}}}' > "$L"; rm -f "$T"/p*.json; }
echo k26 > "$T/k26"; echo k27 > "$T/k27"; echo k28 > "$T/k28"
line() { echo "$1 $2 作者=$3 公開設定=$4 版=2 名前=$5 対応=standalonewindows。前からのアバター 90件のうち変わった物 0件、増えた物 1件" > "$T/end"; }
reg() { echo register --series "${1:-a}" --result "$T/end" --revision 26 --kit "$T/k26" --name ひとはこ --owner-ok "本人が窓でOK"; }
pl() { echo plan --series a --set "${3:-x}" --revision "$1" --kit "$T/$2" --folder Assets/H --scene Assets/S.unity --checker H.C --state /s --out "$T/p$1.json"; }
res() { printf '%s\t%s\t%s\t文\n' "$1" "$2" "${3:-$I}" > "$T/r"; }
# shellcheck disable=SC2046 # 語に分ける
{
fresh; no "更新先が無ければ計画できない" "まだ更新先が無い" $(pl 27 k27)
for c in "要確認 $I 本人 private 同じ" "ok $I 違う private 同じ" "ok $I 本人 public 同じ" "ok $I 本人 private 違う" "ok avtr_1 本人 private 同じ"; do line $c; no "登録しない: $c" "でない" $(reg); done
line ok $O 本人 private 同じ; no "旧版の ID は更新先にしない" "もう台帳にある" $(reg)
line ok $I 本人 private 同じ; no "台帳に無いシリーズ" "台帳に無い" $(reg zzz)
ok "登録する" s $(reg); ok "登録した中身" is '.series.a.current | "\(.id) \(.revision)"' "$I 26"
no "2回は登録しない" "もう更新先がある" $(reg); no "別のシリーズに同じ ID を登録しない" "もう台帳にある" $(reg b)
no "衣装のまとまりが違えば計画できない" "衣装のまとまりが違う" $(pl 27 k27 y); no "今と同じ版は計画できない" "新しくない" $(pl 26 k27)
mv "$T/k26" "$T/k"; no "今の版の一式が無ければ計画できない" "いまの版の一式が無い" $(pl 27 k27); echo x > "$T/k26"; no "今の版の一式が違えば計画できない" "控えと違う" $(pl 27 k27); mv "$T/k" "$T/k26"
ok "計画する" s $(pl 27 k27); ok "計画の更新先は台帳の ID" [ "$(jq -r '"\(.id) \(.revision) \(.set) \(.planId)"' "$T/p27.json")" = "$I 27 x a-27-1" ]
no "結果が決まるまで、次の計画を作らない" "まだ決まっていない" $(pl 28 k28)
res check a-27-1; no "要確認なら台帳を変えない" "要確認のまま" close --series a --result "$T/r"; res ok a-26-1; no "別の計画の結果は受けない" "別の計画" close --series a --result "$T/r"; res ok a-27-1 $O; no "別の ID の結果は受けない" "別の ID" close --series a --result "$T/r"
res unchanged a-27-1; ok "前のままなら計画だけ消す" s close --series a --result "$T/r"; ok "版は26のまま" is '.series.a | "\(.current.revision) \(.pending)"' "26 null"
rm "$T/p27.json"; ok "作り直した計画の番号は変わる" s $(pl 27 k27); ok "番号" [ "$(jq -r .planId "$T/p27.json")" = a-27-2 ]
res ok a-27-2; ok "更新できたら台帳を進める" s close --series a --result "$T/r"; ok "ID は同じで版が進み、旧版の一式が残る" is '.series.a | "\(.current.id) \(.current.revision) \(.history[0].revision) \(.pending)"' "$I 27 26 null"
no "戻す時も、印が無ければ計画できない" "新しくない" $(pl 26 k26); no "控えと違う一式へは戻せない" "同じでない" $(pl 26 k28) --restore true
ok "旧版へ戻す計画" s $(pl 26 k26) --restore true; ok "戻す先も同じ ID" [ "$(jq -r '"\(.id) \(.revision)"' "$T/p26.json")" = "$I 26" ]
res ok a-26-3; ok "戻したと記録する" s close --series a --result "$T/r"; rm "$T/p27.json"; no "戻した後も、使った番号より新しい版だけ" "新しくない" $(pl 27 k28); ok "次は28版" s $(pl 28 k28)
}
[ $F = 0 ] && echo "all ok" || { echo FAILED; exit 1; }
