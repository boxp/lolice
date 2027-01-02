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
res() { printf '%s\t%s\t%s\t%s\t文\n' "$1" "$2" "${3:-$I}" "${4-ひとはこ}" > "$T/r"; } # 結果 計画 ID 読んだ名前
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
mkdir "$T/p27.json.tmp"; b=$(sha256sum < "$L"); s $(pl 27 k27) && r=1 || r=0; ok "決まり12: 計画を書き出せなければ、台帳を変えない" [ "$r $b" = "0 $(sha256sum < "$L")" ]; rmdir "$T/p27.json.tmp"
no "計画が無ければ出し直せない" "待っている計画が無い" reissue --series a --out "$T/q.json"
for c in '--state s' '--folder Assets' '--folder Assets/../x' '--scene Assets/../S.unity' '--scene Assets/S'; do no "決まり12: Unity の道具が受け取らない計画は作らない: $c" "計画の置き場所が違う" $(pl 27 k27) $c; ok "計画のファイルも残らない" [ ! -e "$T/p27.json" ]; done
ok "登録したら、待っている印は消える" is '.series.a | has("waiting")' false
ok "計画する" s $(pl 27 k27); ok "計画に、台帳の今の名前が入る" [ "$(jq -r .name "$T/p27.json")" = ひとはこ ]; ok "計画の更新先は台帳の ID" [ "$(jq -r '"\(.id) \(.revision) \(.set) \(.planId)"' "$T/p27.json")" = "$I 27 x a-27-1" ]
no "計画のファイルがあれば上書きしない" "もうある" reissue --series a --out "$T/p27.json"; mv "$T/p27.json" "$T/was.json"; b=$(sha256sum < "$L"); ok "決まり12: 無くした計画を出し直す" s reissue --series a --out "$T/p27.json"; ok "中身も番号も同じで、台帳は変わらない" [ "$(cat "$T/was.json") $b" = "$(cat "$T/p27.json") $(sha256sum < "$L")" ]
no "結果が決まるまで、次の計画を作らない" "まだ決まっていない" $(pl 28 k28)
res check a-27-1; no "要確認なら台帳を変えない" "要確認のまま" close --series a --result "$T/r"; res ok a-26-1; no "別の計画の結果は受けない" "別の計画" close --series a --result "$T/r"; res ok a-27-1 $O; no "別の ID の結果は受けない" "別の ID" close --series a --result "$T/r"
res unchanged a-27-1; ok "前のままなら計画だけ消す" s close --series a --result "$T/r"; ok "版は26のまま" is '.series.a | "\(.current.revision) \(.pending)"' "26 null"
rm "$T/p27.json"; ok "作り直した計画の番号は変わる" s $(pl 27 k27); ok "番号" [ "$(jq -r .planId "$T/p27.json")" = a-27-2 ]
res ok a-27-2; ok "更新できたら台帳を進める" s close --series a --result "$T/r"; ok "ID は同じで版が進み、旧版の一式が残る" is '.series.a | "\(.current.id) \(.current.revision) \(.history[0].revision) \(.pending)"' "$I 27 26 null"
no "戻す時も、印が無ければ計画できない" "新しくない" $(pl 26 k26); no "控えと違う一式へは戻せない" "同じでない" $(pl 26 k28) --restore true
ok "旧版へ戻す計画" s $(pl 26 k26) --restore true; ok "戻す先も同じ ID" [ "$(jq -r '"\(.id) \(.revision)"' "$T/p26.json")" = "$I 26" ]
res ok a-26-3 $I 体操服; no "決まり11: 許していない名前の結果は受けない" "名前" close --series a --result "$T/r"; res ok a-26-3; ok "戻したと記録する" s close --series a --result "$T/r"; rm "$T/p27.json"; no "戻した後も、使った番号より新しい版だけ" "新しくない" $(pl 27 k28); ok "次は28版。新しい名前を許す" s $(pl 28 k28) --new-name 'ひとはこ 新'; ok "決まり3: 今の名前と、許す名前を分ける" [ "$(jq -c '[.name, .names]' "$T/p28.json")" = '["ひとはこ",["ひとはこ","ひとはこ 新"]]' ]
res ok a-28-4; ok "名前を替えずに送った" s close --series a --result "$T/r"; ok "決まり11: 台帳の名前は、読んだ名前" is '.series.a.current | "\(.revision) \(.name)"' "28 ひとはこ"
ok "29版" s $(pl 29 k27) --new-name 'ひとはこ 新'; res ok a-29-5 $I 'ひとはこ 新'; ok "名前を替えて送った" s close --series a --result "$T/r"; ok "新しい名前になる" is '.series.a.current | "\(.revision) \(.name)"' "29 ひとはこ 新"
# 名前か表紙だけが変わり、中身は前のまま（決まり7・11）。版は進めず、名前だけを、いま読んだ物に直す
ok "30版" s $(pl 30 k28) --new-name 'ひとはこ 30'; h=$(jq -c '.series.a | [.history, .current.kit]' "$L")
for c in 体操服 ''; do res unchanged a-30-6 $I "$c"; no "決まり11: 前のままでも、許していない名前の結果は受けない（「$c」）" "名前" close --series a --result "$T/r"; done
res unchanged a-30-6 $I 'ひとはこ 30'; ok "中身は前のままで、名前だけが変わった" s close --series a --result "$T/r"; ok "決まり11: 版は進まず、名前は読んだ物になり、待っている計画は消える" is '.series.a | "\(.current.revision) \(.current.name) \(.pending)"' "29 ひとはこ 30 null"; ok "前の版の控えと、いまの一式は変わらない" [ "$h" = "$(jq -c '.series.a | [.history, .current.kit]' "$L")" ]
rm "$T/p30.json"; ok "同じ版を、次の計画で送れる" s $(pl 30 k28) --new-name 'ひとはこ 30'; ok "その計画は、いまの名前から始まる" [ "$(jq -c '[.planId, .name, .names]' "$T/p30.json")" = '["a-30-7","ひとはこ 30",["ひとはこ 30"]]' ]
}
[ $F = 0 ] && echo "all ok" || { echo FAILED; exit 1; }
