#!/bin/bash
# 新しい非公開のアバターを1体だけ足す道具の、通しの試験（BOXP-1530）。本番と同じイメージの中で流す: リポジトリを /r、公式の com.vrchat.avatars・com.vrchat.base 3.10.1 を /t/Packages に置いて bash /r/tests/vrchat-unity/hitohako-add-test.sh
# 仕様: Obsidian vault Projects/hitohako-3d/vrchat-upload-spec.md の12節。仕組み（argoproj/vrchat-unity/hitohako/）を外す時に、一緒に外す。
# HitohakoStage.cs の送る段と読むだけの段・HitohakoAdd.cs（全部）を、SDK の本物のコード（画面の読み込み・送る内容の控え・Build & Publish・予約・権利の確認・書き出しと送信の順番・失敗の後始末）につないで動かす。
# 代役は、Unity の部品・画面の部品・時計（hitohako-line-test.cs の物を借りる）と、VRChat・書き出しの中身・案内の窓・本人の役（hitohako-add-test.cs）だけ。
# 引数: 同時に流す数（無ければ CPU の数）・全部を何組に分けるか（無ければ同時に流す数）・何番目の組から流すか（無ければ 0。例の表は 0 番の組だけ）。いくつかの容器で手分けする時と、一部だけを速く見る時に使う。ADD_SRC・STAGE_SRC で、別の道具を試せる
set -eu; export LC_ALL=C.UTF-8
R="$(cd "$(dirname "$0")/../.." && pwd)"; M=/opt/unity/Editor/Data/MonoBleedingEdge; P="${SDK_PACKAGES:-/t/Packages}"; T=$(mktemp -d "$( [ -w /dev/shm ] && echo /dev/shm || echo /tmp )/ha.XXXXXX"); trap 'rm -rf "${T:?}"' EXIT
V="$P/com.vrchat.base/Editor/VRCSDK/Dependencies/VRChat"; K="$P/com.vrchat.avatars/Editor/VRCSDK/SDK3A"; H="$R/argoproj/vrchat-unity/hitohako"; AS="${ADD_SRC:-$H/HitohakoAdd.cs}"; SS="${STAGE_SRC:-$H/HitohakoStage.cs}"; L="$R/tests/vrchat-unity/hitohako-line-test.cs"
die() { echo "FAIL $*" >&2; exit 1; }
timed() { sed 's/Task\.Delay(/global::Clock.Delay(/g'; } # 待ちを仮の時計に替える

# ---- SDK の本物のコード
tr -d '\r' < "$K/VRCSdkControlPanelAvatarBuilder.cs" > "$T/A.cs"
member() { awk -v p="$1" '!on && $0 ~ p {on=1} on {print} on && /^        }$/ {ok=1; exit} END {exit !ok}' "$T/A.cs" || die "SDK からの抜き出しに無い: $1"; } # $1=宣言の1行の形: 字下げ8の「}」までを取る
every_second() { awk -v p="$1" '/root.schedule.Execute\(\(\) =>/ {on=1; s=""} on {s = s $0 "\n"} on && /^            }\).Every\(1000\);$/ {if (index(s, p)) {printf "%s", s; ok=1; exit} on=0} END {exit !ok}' "$T/A.cs" || die "SDK からの抜き出しに無い: 1秒ごとの $1"; } # 1秒ごとの見直しのうち、$1 を含む物
U='using System; using System.Collections.Generic; using System.Globalization; using System.IO; using System.Linq; using System.Net; using System.Threading; using System.Threading.Tasks; using UnityEditor; using UnityEditor.SceneManagement; using UnityEngine; using UnityEngine.UIElements; using VRC.Core; using VRC.SDKBase; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api; using VRC.SDKBase.Editor.Elements; using VRC.SDK3A.Editor.Elements; using Object = UnityEngine.Object;'
{ echo "$U namespace VRC.SDK3A.Editor { public partial class AvatarBuilder {"
  for m in 'private bool UiEnabled$' 'private async void HandleAvatarSwitch[(]' 'private void RestoreSessionState[(]' 'private void ClearAvatarData[(]' 'private void HandleSceneClosed[(]' 'private void HandleNameChange[(]' 'private void HandleDescriptionChange[(]' 'private void HandleThumbnailChanged[(]' 'private void HandleVisibilityChange[(]' 'private void HandleToggleTag[(]' 'private void HandleAddTag[(]' 'private bool AvatarDataEqual[(]' 'private bool CheckDirty[(]' 'private void CheckBlueprintChanges[(]' \
    'private void OnMainActionClicked[(]' 'private void BuildAndPublishSetup[(]' 'private void OnBuildAndPublishAction[(]' 'private async Task RunBuildAndPublish[(]' 'private async Task FinishBuild[(]' 'private async Task<Exception> HandleBuildError[(]' 'private async Task<bool> Upload[(]' 'private async Task FinishUpload[(]' 'private async Task<Exception> HandleUploadError[(]' \
    'private async Task CheckCopyrightAgreement[(]' 'private async Task VerifyUploadPermissions[(]' 'private void SubscribePanelToBuildCallbacks[(]' 'private void UnsubscribePanelFromBuildCallbacks[(]' 'private void BuildStart[(]object' 'private async void BuildError[(]object' 'private void BuildStageSuccess[(]' 'private async void RevertThumbnail[(]' 'private void UploadStart[(]object' \
    'private async void UploadSuccess[(]' 'private async void UploadError[(]' 'private void UploadFinish[(]' 'public async Task BuildAndUpload[(]GameObject target, VRCAvatar avatar' 'public async Task BuildAndUpload[(]GameObject target, List' 'ReserveAvatarId[(]VRCAvatar avatar, CancellationToken cancellationToken, PipelineManager pM[)]$' 'public async Task<string> Build[(]GameObject target[)]' 'public void CancelUpload[(]'; do member "$m"; done
  # Build の中の、書き出した物を調べ直す手続きだけは代役（順番と待ち方は本物）
  member 'private async Task<string> Build[(]GameObject target, bool testAvatar' | sed '/^            void OnBuildProgress(/,$d'; echo '            void OnBuildProgress(object s, string b) { } void AvatarValidation(object s, object p) { validationTask.TrySetResult(null); } void RegenerateAnimatorStateHashes(object s, object p) { } void OnBuildError(object s, string e) { errorTask.TrySetResult(e); } void OnBuildSuccess(object s, (string path, string signature) r) { successTask.TrySetResult(r.path); }'; echo '        }'
  echo '        public void Mount(VisualElement root) { var currentAvatars = _avatars.ToList(); { _avatarSelector.RegisterValueChangedCallback(evt => { _selectedAvatar = evt.newValue; HandleAvatarSwitch(root); }); var i = currentAvatars.IndexOf(_selectedAvatar); if (i < 0) i = currentAvatars.Count - 1; _avatarSelector.SetAvatars(currentAvatars, i); }'
  awk '/avatars can be added or removed at any time/ {on=1} on {print} on && /^            }\).Every\(1000\);$/ {ok=1; exit} END {exit !ok}' "$T/A.cs" || die 'SDK からの抜き出しに無い: 1秒ごとの、アバターの見直し'
  echo '            if (_selectedAvatar != null) HandleAvatarSwitch(root); }'
  echo '        VisualElement _mainBuildActionDisabledBlock; Label _mainBuildActionDisabledText; void Covers(VisualElement root) { _mainBuildActionDisabledBlock = root.Q("main-action-disabled-block"); _mainBuildActionDisabledText = new Label();'
  every_second '_mainBuildActionDisabledBlock.AddToClassList("d-none")'; echo '        }'; echo '} }'; } | timed > "$T/sdk.cs"
{ echo "$U namespace VRC.SDKBase {"; tr -d '\r' < "$V/VRCCopyrightAgreement.cs" | sed -n '/public static class VRCCopyrightAgreement/,$p' | sed 's/^ *\[PublicAPI\]//'; } > "$T/agree.cs"
for s in 'await VRCApi.DeleteAvatar(pM.blueprintId)' 'OnSdkBuildStart?.Invoke(this, target)' 'await VRCApi.CreateAvatarRecord(avatar' 'await VRCApi.CreateNewAvatar(avatar.ID' 'Undo.RecordObject(pM, "Assigning a new ID")' 'mainActionButton.SetEnabled(true)' 'Please set a name and thumbnail before uploading' 'special case when the avatar gets removed during upload' 'AvatarBuilderSessionState.AvatarReleaseStatus'; do grep -qF "$s" "$T/sdk.cs" || die "SDK からの抜き出しに無い: $s"; done
for s in 'private void SelectTab(PanelTab tab)' '        Builder,'; do grep -qF "$s" "$V/ControlPanel/VRCSdkControlPanel.cs" || die "SDK の窓に無い: $s"; done # 道具が名前で探す物
grep -qF 'public void HideProgress()' "$V/Elements/BuilderProgress/BuilderProgress.cs" || die 'SDK の進み具合の部品に無い: HideProgress'

# ---- Unity と画面の代役。hitohako-line-test.cs から借りて、この試験で要る所だけを替える（替える所が見つからなければ止まる）
tr -d '\r' < "$L" | awk '/^namespace VRC.SDKBase.Editor.Api$/ {exit} {print}' > "$T/stubs.cs"
swap() { grep -qF -- "$1" "$T/stubs.cs" || die "代役に、替える所が無い: $1"; A="$1" B="$2" perl -0pi -e 's/\Q$ENV{A}\E/$ENV{B}/' "$T/stubs.cs"; }
swap 'while (posted.Count > 0) posted.Dequeue()();' 'while (posted.Count > 0) { World.Between(false); posted.Dequeue()(); }'
swap 'timers.Remove(k.Key); k.Value(); Drain();' 'timers.Remove(k.Key); World.Between(false); k.Value(); Drain();'
swap 'if (Now >= next) { frame();' 'if (Now >= next) { World.Between(true); frame();'
swap 'World.Dialogs.Add(b); return false;' 'return World.Dialog(b);'
swap 'public class Field<T> : VisualElement {' 'public class Field<T> : VisualElement { public void SetValueWithoutNotify(T x) { v = x; Shown?.Invoke(x); }'
swap 'public static void RecordObject(object o, string s) { }' 'public static void RecordObject(object o, string s) { World.Undo(s); }'
swap 'await CheckCopyrightAgreement(pM, content); var path = await Build(target, false, PerPlatformOverrides.GetPlatformOverrides(target)); World.Violate("機種を2つ選んで書き出した");' 'bool first; string path; (content, first) = await ReserveAvatarId(content, _avatarUploadCancellationTokenSource.Token, pM); try { await CheckCopyrightAgreement(pM, content); path = await Build(target, false, PerPlatformOverrides.GetPlatformOverrides(target)); } catch { if (!first) throw; await VRCApi.DeleteAvatar(pM.blueprintId); pM.blueprintId = ""; throw; } World.Violate("機種を2つ選んで書き出した");' # 新しい体の時は、機種が2つでも先に予約し、書き出しまでに止まると消す（SDK 3.10.1 の BuildAndUploadMultiPlatform の順番）
swap 'public static class EditorSceneManager' 'public enum NewSceneSetup { EmptyScene } public enum NewSceneMode { Single } public static class EditorSceneManager'
swap 'public static void OpenScene(string path)' 'public static void NewScene(NewSceneSetup a, NewSceneMode b) { if (Open != null) { foreach (var o in Open.Parts.OfType<UnityEngine.Object>()) o.Dead = true; var old = Open.Scene; Open = null; sceneClosed?.Invoke(old); } Open = new Opened { Scene = new Scene { path = "" } }; }
        public static void OpenScene(string path)'
swap '(World.SceneGrows ? "書き出しで付いた行" + World.Exports + "\n" : "")' '(World.Touched || World.Kept ? "本人の直し\n" : "")'
swap 'World.Server.Values.Skip(from)' 'World.List().Skip(from)'
swap 'Path = l[0] + "/a.fbx"' 'Path = "Assets/" + l[0] + "/a.fbx"'
swap 'public static void SaveAssets() { }' 'public static void SaveAssets() { World.Save(); }'
swap 'public IEnumerable<VisualElement> All() { return new[] { this }.Concat(Kids.ToArray().SelectMany(k => k.All())); }' 'public List<VisualElement> All() { var l = new List<VisualElement>(); Walk(l); return l; } void Walk(List<VisualElement> l) { l.Add(this); for (var i = 0; i < Kids.Count; i++) Kids[i].Walk(l); }' # 中身は同じで、速い物
perl -0pi -e 's/public static class AvatarBuilderSessionState \{.*?\} \} public static class VRCMultiPlatformBuild \{/public static class VRCMultiPlatformBuild { public static bool MPB;/; s/void HandleVisibilityChange\(ChangeEvent<string> e\) \{ \} //; s/void HandleToggleTag\(object s, string t\) \{ \} void HandleAddTag\(object s, string t\) \{ \} //; s/\n        void RestoreSessionState\(\) \{[^\n]*//; s/FindAvatars\(\); Mount\(info\);/FindAvatars(); Covers(top); Mount(info);/' "$T/stubs.cs"
for s in 'class AvatarBuilderSessionState' 'void HandleVisibilityChange' 'void HandleAddTag' 'void RestoreSessionState'; do ! grep -qF "$s" "$T/stubs.cs" || die "代役が残っている: $s"; done; for s in 'public static bool MPB;' 'Covers(top);'; do grep -qF "$s" "$T/stubs.cs" || die "代役に足せていない: $s"; done

# ---- 試す道具。HitohakoStage.cs は、組み立ての段（Unity が要る）を除く。案内の窓は代役
{ echo "$U using System.Reflection; using System.Security.Cryptography; using System.Text; using System.Text.RegularExpressions; using VRC.SDK3A.Editor;"
  tr -d '\r' < "$SS" | awk '/^public static class HitohakoStage$/ {on=1} /^    static PipelineManager Fresh[(][)]/ {on=0} /^    \/\/ ---- 送る前の書き出しの試し/ {on=1} on {print} on && /^}$/ {exit}' | sed 's/^public static class HitohakoStage$/public static partial class HitohakoStage/' | timed; } > "$T/stage.cs"
for s in 'static void Load()' 'static void Tick()' 'static void TickPanel(bool verify)' 'static async Task UploadAll()' 'static async Task ReadAll()' 'static async Task<string> DryRun('; do grep -qF "$s" "$T/stage.cs" || die "台本からの抜き出しに無い: $s"; done
timed < "$AS" > "$T/add.cs"
{ grep -m1 '^made() {.*}' "$H/run.sh" || die '起動の台本に無い: made'; echo 'SRC=$1 AVATAR=$2 NEW_SCENE=$3; made'; } > "$T/made.sh"; export MADE="$T/made.sh" # 検査した時の控えを書く、本物の手続き
"$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -langversion:preview -nowarn:0649,0414,0169,0067,1998,0108,0660,0661,4014,0436,0162 -r:System.Runtime.Serialization.dll -r:System.Net.Http.dll -out:"$T/t.exe" "$T/add.cs" "$T/stage.cs" "$T/sdk.cs" "$T/agree.cs" "$T/stubs.cs" "$K/AvatarBuilderSessionState.cs" "$V/API/"{IVRCContent,VRCUnityPackage,VRCAgreement,VRCAvatar,VRCFile}.cs "$R/tests/vrchat-unity/hitohako-add-test.cs"

N=${1:-$(nproc)}; ALL=${2:-$N}; B=${3:-0}; mkdir -p "$T/w"; for ((i = B; i < B + N; i++)); do (mkdir "$T/w/$i"; cd "$T/w/$i"; "$M/bin-linux64/mono" "$T/t.exe" "$i" "$ALL" "$H/sets.tsv" > "$T/o$i" 2>&1 || echo "FAIL $i 番目の組" >> "$T/o$i") & done; wait
for ((i = B; i < B + N; i++)); do if [ "$i" = 0 ]; then cat "$T/o$i"; else grep -E '^FAIL|^ +|例外|^並び|^ずらし' "$T/o$i" || true; fi; done | tee "$T/all"
if grep -q '^FAIL' "$T/all" || [ "$(grep -c '^並び' "$T/all")" != "$N" ] || [ "$(grep -c '^ずらし' "$T/all")" != "$N" ] || { [ "$B" = 0 ] && ! grep -q '^例 ' "$T/all"; }; then echo FAILED; exit 1; fi
echo "all ok（全部で $ALL 組のうち $B 番から $N 組）$(grep -c '^ok ' "$T/all")件、$(grep '^並び' "$T/all" | awk '{n += $2; s += $4} END {print "並び " n "通り（うち送信済み " s "通り）"}')、$(grep '^ずらし' "$T/all" | awk '{n += $2; s += $4} END {print "時をずらした物 " n "通り（うち送信済み " s "通り）"}')"
