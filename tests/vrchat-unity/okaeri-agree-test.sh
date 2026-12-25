#!/bin/bash
# oneshot/OkaeriUpload.cs の AgreeWatch（同意の登録が失敗した理由の記録）の試験（BOXP-1409 TD-04・TD-05）。
# 本番と同じイメージの中で流す: リポジトリを /r、公式の com.vrchat.base 3.10.7 を開いた物を /sdk に置いて bash /r/tests/vrchat-unity/okaeri-agree-test.sh
# SDK の要求の処理と同意の登録は、本物のコードをそのまま抜き出して組む（呼び出し元で見分ける所を本物で確かめるため）。
set -eu
R="$(cd "$(dirname "$0")/../.." && pwd)"; SDK="${SDK_BASE:-/sdk}"; D=/opt/unity/Editor/Data; M=$D/MonoBleedingEdge; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
V="$SDK/Editor/VRCSDK/Dependencies/VRChat"
{ echo 'using System; using System.Collections.Generic; using System.Linq; using System.Reflection; using System.Text.RegularExpressions; using System.Threading.Tasks; using VRC.Core;'; sed -n '/^public class AgreeWatch/,$p' "$R/argoproj/vrchat-unity/oneshot/OkaeriUpload.cs"; } > "$T/w.cs"
{ cat <<'S'
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Net; using System.Net.Http; using System.Net.Http.Headers; using System.Threading; using System.Threading.Tasks; using Newtonsoft.Json; using Newtonsoft.Json.Serialization; using VRC.Core;
class PublicAPIAttribute : Attribute { }
namespace VRC.SDKBase.Editor.Api {
static class VRCApiCache { public static T Get<T>(string k, out bool hit) { hit = false; return default(T); } public static void Invalidate(string k) { } public static void Add<T>(string k, T v) { } }
static class VRCTools { public static async Task IncreaseSendBuffer(Uri u, Task t, CancellationToken c) { await Task.Yield(); } }
class VRCProgressContent : StreamContent { public VRCProgressContent(StreamContent c, Action<float> p) : base(new MemoryStream()) { } }
public static class VRCApi {
internal static JsonSerializerSettings JSON_OPTIONS = new JsonSerializerSettings { NullValueHandling = NullValueHandling.Ignore, MissingMemberHandling = MissingMemberHandling.Ignore, ContractResolver = new CamelCasePropertyNamesContractResolver() };
static int DEFAULT_RETRY_COUNT = 1; static float DEFAULT_RETRY_DELAY = 0, DEFAULT_EXP_BACKOFF = 1;
class EmptyResponse { }
static void SetApiUrl() { } static HttpClient GetClient(Uri u) { return new HttpClient(new Net()); }
static Task<Uri> BuildUrl(string u, Dictionary<string, string> q) { return Task.FromResult(new Uri("https://api.invalid/" + u)); }
S
  sed -n '/public static async Task<(TResponse responseData/,/public static async Task<TResponse> Put</p' "$V/API/VRCApi.cs" | sed '$d' | sed '$d'
  sed -n '/Task<VRCAgreement> ContentUploadConsent/,/internal static async Task ContestModeration/p' "$V/API/VRCApi.cs" | sed '$d'
  echo '} }
namespace VRC.SDKBase { using VRC.SDKBase.Editor.Api; public static class VRCCopyrightAgreement { static List<string> AgreedContentThisSession = new List<string>(); static void SaveContentAgreementToSession(string s) { }'
  sed -n '/private const int Version/,/upload this content and that/p' "$V/VRCCopyrightAgreement.cs"
  sed -n '/internal static async Task<bool> HasAgreement/,/<summary>/p' "$V/VRCCopyrightAgreement.cs" | sed '$d'; echo '} }'
} > "$T/sdk.cs"
grep -q 'catch (ApiErrorException e)' "$T/sdk.cs" && grep -q 'throw new RequestFailedException' "$T/sdk.cs" # 抜き出しが空でない
grep -hv '^\[assembly' "$V/API/VRCApiExceptions.cs" > "$T/ex.cs"; cp "$V/API/VRCAgreement.cs" "$V/API/VRCApiError.cs" "$T/"
cp "$SDK/Runtime/VRCSDK/Plugins/VRCCore-Editor.dll" "$D/Managed/UnityEngine/UnityEngine.CoreModule.dll" "$D/Managed/Newtonsoft.Json.dll" "$T/"
F=$(ls "$M"/lib/mono/unityjit-linux/Facades/netstandard.dll "$M"/lib/mono/4.5/Facades/netstandard.dll 2>/dev/null | head -n1)
for o in - +; do # SDK が最適化ありで組まれても、なしでも同じ
  "$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -optimize$o -langversion:9.0 -nowarn:1701,1702 -r:"$F" -r:System.Net.Http.dll -r:"$T/Newtonsoft.Json.dll" -r:"$T/VRCCore-Editor.dll" -r:"$T/UnityEngine.CoreModule.dll" -out:"$T/t.exe" "$T"/{w,sdk,ex,VRCAgreement,VRCApiError}.cs "$R/tests/vrchat-unity/okaeri-agree-test.cs"
  echo "== 最適化 $o"; LC_ALL=C.UTF-8 "$M/bin-linux64/mono" "$T/t.exe"
done
