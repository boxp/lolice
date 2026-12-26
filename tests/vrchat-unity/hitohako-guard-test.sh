#!/bin/bash
# hitohako/HitohakoUpload.cs の AvatarIdGuard（本人の OK を待つ間、予約した ID を守る）の試験（BOXP-1397。元は BOXP-1436）。
# 本番と同じイメージの中で流す: リポジトリを /r、公式の com.vrchat.avatars 3.10.1 を /avatars に置いて bash /r/tests/vrchat-unity/hitohako-guard-test.sh
# 予約・同意・書き出し・失敗時の削除・画面の見張りは、SDK の本物のコードをそのまま抜き出して組む。画面の部品・通信・書き出しの中身は代役。
set -eu
R="$(cd "$(dirname "$0")/../.." && pwd)"; U=/opt/unity/Editor/Data; M=$U/MonoBleedingEdge; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
A="${SDK_AVATARS:-/avatars}/Editor/VRCSDK/SDK3A/VRCSdkControlPanelAvatarBuilder.cs"; S="${HITOHAKO_SRC:-$R/argoproj/vrchat-unity/hitohako}/HitohakoUpload.cs"
member() { # $1=宣言の1行の形: 字下げ8の「}」までを取る。無ければ失敗
  awk -v p="$1" '!on && $0 ~ p {on=1} on {print} on && /^        }\r?$/ {ok=1; exit} END {exit !ok}' "$A" || { echo "FAIL 抜き出しに無い: $1" >&2; exit 1; }
}
{ echo 'using System; using System.Collections.Generic; using System.Reflection; using System.Text.RegularExpressions; using System.Threading.Tasks;'; sed -n '/^public class AvatarIdGuard/,/^}/p' "$S"; } > "$T/guard.cs"
{ echo 'using System; using System.Collections.Generic; using System.Threading; using System.Threading.Tasks;'; echo 'public partial class AvatarBuilder {'
  member 'private bool _uiEnabled;'
  member 'private void CheckBlueprintChanges[(]'
  member 'private async Task CheckCopyrightAgreement[(]'
  member 'public async Task BuildAndUpload[(]GameObject target, VRCAvatar avatar'
  member 'public async Task BuildAndUpload[(]GameObject target, List'
  member 'ReserveAvatarId[(]VRCAvatar avatar, CancellationToken cancellationToken, PipelineManager pM[)]$|ReserveAvatarId[(]VRCAvatar avatar, CancellationToken cancellationToken, PipelineManager pM[)].?$'
  echo '}'
} > "$T/sdk.cs"
for s in 'VRCApi.CreateAvatarRecord' 'VRCApi.DeleteAvatar(pM.blueprintId)' 'pM.blueprintId = avatar.ID' 'if (!UiEnabled) return'; do grep -qF "$s" "$T/sdk.cs" || { echo "FAIL 抜き出しに無い: $s"; exit 1; }; done
"$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -langversion:9.0 -nowarn:0649,0414,0169,0067 -out:"$T/t.exe" "$T/guard.cs" "$T/sdk.cs" "$R/tests/vrchat-unity/hitohako-guard-test.cs"
LC_ALL=C.UTF-8 "$M/bin-linux64/mono" "$T/t.exe"
