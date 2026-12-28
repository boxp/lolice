#!/bin/bash
# hitohako/HitohakoUpload.cs のうち、Unity が無くても動く所の試験（BOXP-1493。見張りの試験の元は BOXP-1436・1397）:
#   AvatarIdGuard（本人の OK を待つ間、予約した ID を守る）・SendLine（送る順番）・AvatarList（前からあるアバターの比べ方）・ServerRead と Ending（送った後の読み方）・RankLine（性能の段階）
# と、HitohakoGate.cs（道具の窓）の押し方の試験（二度押しで止まらないか）。
# 本番と同じイメージの中で流す: リポジトリを /r、公式の com.vrchat.avatars と com.vrchat.base（3.10.1）を /sdk の下に置いて bash /r/tests/vrchat-unity/hitohako-guard-test.sh
# 予約・同意の窓・書き出し・失敗時の削除・画面の見張りは、SDK の本物のコードをそのまま抜き出して組む。画面の部品・通信・書き出しの中身は代役。
set -eu
R="$(cd "$(dirname "$0")/../.." && pwd)"; U=/opt/unity/Editor/Data; M=$U/MonoBleedingEdge; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
A="${SDK:-/sdk}/com.vrchat.avatars/Editor/VRCSDK/SDK3A/VRCSdkControlPanelAvatarBuilder.cs"; C="${SDK:-/sdk}/com.vrchat.base/Editor/VRCSDK/Dependencies/VRChat/VRCCopyrightAgreement.cs"; S="${HITOHAKO_SRC:-$R/argoproj/vrchat-unity/hitohako}/HitohakoUpload.cs"
member() { # $1=宣言の1行の形 $2=ファイル: 字下げ8の「}」までを取る。無ければ失敗
  awk -v p="$1" '!on && $0 ~ p {on=1} on {print} on && /^        }\r?$/ {ok=1; exit} END {exit !ok}' "${2:-$A}" || { echo "FAIL 抜き出しに無い: $1" >&2; exit 1; }
}
{ echo 'using System; using System.Collections.Generic; using System.Linq; using System.Reflection; using System.Text.RegularExpressions; using System.Threading.Tasks;'
  for c in 'class AvatarIdGuard' 'static class SendLine' 'static class AvatarList' 'static class ServerRead' 'static class Ending' 'static class RankLine'; do
    sed -n "/^public $c\$/,/^}/p" "$S" > "$T/one"; [ -s "$T/one" ] || { echo "FAIL 道具に無い: $c" >&2; exit 1; }; cat "$T/one"
  done; } > "$T/guard.cs"
{ echo 'using System; using System.Collections.Generic; using System.Threading; using System.Threading.Tasks;'; echo 'public partial class AvatarBuilder {'
  member 'private bool _uiEnabled;'
  member 'private void CheckBlueprintChanges[(]'
  member 'private async Task CheckCopyrightAgreement[(]'
  member 'public async Task BuildAndUpload[(]GameObject target, VRCAvatar avatar'
  member 'public async Task BuildAndUpload[(]GameObject target, List'
  member 'ReserveAvatarId[(]VRCAvatar avatar, CancellationToken cancellationToken, PipelineManager pM[)]$|ReserveAvatarId[(]VRCAvatar avatar, CancellationToken cancellationToken, PipelineManager pM[)].?$'
  echo '} public static partial class VRCCopyrightAgreement {'
  member 'public static async Task CheckCopyrightAgreement[(]PipelineManager pipelineManager, IVRCContent content[)]' "$C"
  echo '}'
} > "$T/sdk.cs"
for s in 'VRCApi.CreateAvatarRecord' 'VRCApi.DeleteAvatar(pM.blueprintId)' 'pM.blueprintId = avatar.ID' 'if (!UiEnabled) return' 'You must agree to the ownership agreement to upload' 'Failed to agree to the ownership agreement'; do grep -qF "$s" "$T/sdk.cs" || { echo "FAIL 抜き出しに無い: $s"; exit 1; }; done
"$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -langversion:9.0 -nowarn:0649,0169,0067 -out:"$T/g.exe" "${S%/*}/HitohakoGate.cs" "$R/tests/vrchat-unity/hitohako-gate-test.cs"
LC_ALL=C.UTF-8 "$M/bin-linux64/mono" "$T/g.exe"
"$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -langversion:9.0 -nowarn:0649,0414,0169,0067 -out:"$T/t.exe" "$T/guard.cs" "$T/sdk.cs" "$R/tests/vrchat-unity/hitohako-guard-test.cs"
LC_ALL=C.UTF-8 "$M/bin-linux64/mono" "$T/t.exe"
