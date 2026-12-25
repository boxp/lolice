#!/bin/bash
# oneshot/OkaeriUpload.cs の IdGuard（窓を待つ間に新しい ID を消させない）の試験（BOXP-1409 TD-09）。
# 本番と同じイメージの中で流す: リポジトリを /r、公式の com.vrchat.base と com.vrchat.worlds の 3.10.7 を開いた物を /sdk と /worlds に置いて bash /r/tests/vrchat-unity/okaeri-guard-test.sh
# ID を付ける・見張る・消す・同意を求める所は、SDK の本物のコードをそのまま抜き出して組む。画面の部品・通信・書き出しは代役。
set -eu
R="$(cd "$(dirname "$0")/../.." && pwd)"; M=/opt/unity/Editor/Data/MonoBleedingEdge; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
W="${SDK_WORLDS:-/worlds}/Editor/VRCSDK/SDK3/VRCSdkControlPanelWorldBuilder.cs"; A="${SDK_BASE:-/sdk}/Editor/VRCSDK/Dependencies/VRChat/VRCCopyrightAgreement.cs"
member() { # $1=ファイル $2=宣言の1行の形: 字下げ8の「}」までを取る。無ければ失敗
  awk -v p="$2" '!on && $0 ~ p {on=1} on {print} on && /^        }\r?$/ {ok=1; exit} END {exit !ok}' "$1"
}
{ echo 'using System; using System.Reflection; using System.Text.RegularExpressions; using System.Threading.Tasks;'; sed -n '/^public class IdGuard/,/^}/p' "$R/argoproj/vrchat-unity/oneshot/OkaeriUpload.cs"; } > "$T/guard.cs"
{ cat <<'S'
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Net; using System.Threading; using System.Threading.Tasks; using VRC.Core; using VRC.SDKBase; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api;
namespace VRC.SDK3.Editor { public partial class VRCSdkControlPanelWorldBuilder {
S
  member "$W" 'private bool _uiEnabled;'
  member "$W" 'private void ClearWorldData[(]'
  member "$W" 'private void CheckBlueprintChanges[(]'
  member "$W" 'private async Task CheckCopyrightAgreement[(]'
  member "$W" 'public async Task BuildAndUpload[(]VRCWorld world, string signature'
  echo 'public async void CreateContentInfoGUI(VisualElement root) {' # 画面の部品を並べる所だけを抜く
  member "$W" 'public async void CreateContentInfoGUI[(]' > "$T/gui"
  sed -n '/^            IsNewWorld = false;/,/^            UiEnabled = false;/p; /^            _pipelineManagers = Tools/,/^            if (IsNewWorld)/p' "$T/gui" | sed '$d'
  sed -n '/^            UiEnabled = true;/p; /^            root.schedule.Execute(CheckBlueprintChanges)/p' "$T/gui"
  echo '} } }
namespace VRC.SDKBase { public static class VRCCopyrightAgreement { static List<string> AgreedContentThisSession = new List<string>(); static void SaveContentAgreementToSession(string s) { AgreedContentThisSession.Add(s); }'
  sed -n '/private const int Version/,/upload this content and that/p' "$A"
  member "$A" 'internal static async Task<bool> HasAgreement'; member "$A" 'internal static async Task<bool> Agree[(]'; member "$A" 'public static async Task CheckCopyrightAgreement'
  echo '} }'
} > "$T/sdk.cs"
for s in 'await VRCApi.GetWorld(worldId, true)' 'ClearWorldData(_pipelineManagers\[0\])' 'Every(1000)' 'AssignId(' 'Modal.CreateAndShow'; do grep -q "$s" "$T/sdk.cs" || { echo "FAIL 抜き出しに無い: $s"; exit 1; }; done
"$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -langversion:9.0 -nowarn:0649,0414,0169,0067 -out:"$T/t.exe" "$T/guard.cs" "$T/sdk.cs" "$R/tests/vrchat-unity/okaeri-guard-test.cs"
LC_ALL=C.UTF-8 "$M/bin-linux64/mono" "$T/t.exe"
