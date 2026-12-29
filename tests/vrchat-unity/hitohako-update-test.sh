#!/bin/bash
# 同じ ID の更新の見張りと判定（BOXP-1489）、続けて更新する順番（BOXP-1493）の試験。本番と同じイメージの中で流す: リポジトリを /r、公式の com.vrchat.avatars・com.vrchat.base 3.10.1 を /t/Packages に置いて bash /r/tests/vrchat-unity/hitohako-update-test.sh
# 予約・同意の窓の条件・送信の前の照合・失敗時の削除・画面の見張りは、SDK の本物のコードを抜き出して組む。画面の部品・通信・書き出しの中身は代役。
set -eu
R="$(cd "$(dirname "$0")/../.." && pwd)"; M=/opt/unity/Editor/Data/MonoBleedingEdge; P="${SDK_PACKAGES:-/t/Packages}"; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
A="$P/com.vrchat.avatars/Editor/VRCSDK/SDK3A/VRCSdkControlPanelAvatarBuilder.cs"; C="$P/com.vrchat.base/Editor/VRCSDK/Dependencies/VRChat/VRCCopyrightAgreement.cs"; D="$R/scripts/vrchat-unity/hitohako-update"; S="${UPDATE_SRC:-$D/HitohakoUpdate.cs}"; L="${LINE_SRC:-$D/HitohakoLine.cs}"
member() { # $1=宣言の1行の形: 字下げ8の「}」までを取る。無ければ失敗
  awk -v p="$1" '!on && $0 ~ p {on=1} on {print} on && /^        }\r?$/ {ok=1; exit} END {exit !ok}' "$A" || { echo "FAIL 抜き出しに無い: $1" >&2; exit 1; }
}
U='using System; using System.Collections.Generic; using System.Linq; using System.Threading; using System.Threading.Tasks;'
{ echo "$U"; sed -n '/^\/\/ ==== ここから下は Unity に触らない/,$p' "$L"; } > "$T/line.cs"; grep -q 'class UpdateLine' "$T/line.cs" || { echo "FAIL 抜き出しに無い: UpdateLine"; exit 1; }
{ echo 'using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Reflection; using System.Text; using System.Text.RegularExpressions;'; sed -n '/^\[Serializable\] public class UpdatePlan/,$p' "$S"; } > "$T/guard.cs"
{ echo "$U public partial class AvatarBuilder {"
  for m in 'private bool _uiEnabled;' 'private void CheckBlueprintChanges[(]' 'private async Task CheckCopyrightAgreement[(]' 'public async Task BuildAndUpload[(]GameObject target, VRCAvatar avatar' 'public async Task BuildAndUpload[(]GameObject target, List' 'ReserveAvatarId[(]VRCAvatar avatar, CancellationToken cancellationToken, PipelineManager pM[)].?$' 'private void ClearAvatarData[(]'; do member "$m"; done; echo '}'; } > "$T/sdk.cs"
# 同意の窓: 本物の class をそのまま使い、namespace と属性だけを外す
{ echo "$U"; tr -d '\r' < "$C" | sed -n '/public static class VRCCopyrightAgreement/,$p' | sed -e 's/^ *\[PublicAPI\]//' -e '$d'; } > "$T/agree.cs"
for s in 'VRCApi.DeleteAvatar(pM.blueprintId)' 'if (!firstTimeCreation) throw' 'pm.blueprintId = ""'; do grep -qF "$s" "$T/sdk.cs" || { echo "FAIL 抜き出しに無い: $s"; exit 1; }; done
grep -qF 'result.Agreed && hasSessionAgreement' "$T/agree.cs" || { echo "FAIL 抜き出しに無い: 同意の条件"; exit 1; }
# 道具は、送信を始めない・同意を書かない・削除や作成をしない
if sed 's#//.*##' "$S" "$L" | grep -nE 'BuildAndUpload|ContentUploadConsent|\.Agree\(|CheckCopyrightAgreement|DeleteAvatar|CreateAvatarRecord|CreateNewAvatar|UpdateAvatar(Bundle|Info|Image)|SetString\(Consent|SendEvent|Invoke\(panel|OnMainActionClicked|OnBuildAndPublishAction|RunBuildAndPublish|HandleSaveChanges|NavigationSubmit|\.Upload\('; then echo "FAIL 道具が、してはいけない呼び出しを持つ"; exit 1; fi; echo "ok   道具は、送信・同意・作成・削除を呼ばない"
"$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -langversion:preview -nowarn:0649,0414,0169,0067,1998 -out:"$T/t.exe" "$T/guard.cs" "$T/line.cs" "$T/sdk.cs" "$T/agree.cs" "$R/tests/vrchat-unity/hitohako-update-test.cs"
export LC_ALL=C.UTF-8; N=${1:-15}; F=0; H=() # 全部の並びは、最初の出来事（15種類）で分けて、同時に流す
for ((i = 0; i < N; i++)); do "$M/bin-linux64/mono" "$T/t.exe" "$i" "$N" > "$T/o$i" 2>&1 & H+=($!); done
for ((i = 0; i < N; i++)); do wait "${H[$i]}" || F=1; cat "$T/o$i"; done; grep -qE 'うち送れた物 [1-9]' "$T"/o* || { echo "FAIL どの並びでも送れていない"; F=1; }; [ "$F" = 0 ] && echo "all ok 全部" || echo FAILED; exit $F
