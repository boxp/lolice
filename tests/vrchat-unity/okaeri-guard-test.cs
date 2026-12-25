// IdGuard の試験（BOXP-1409 TD-09）。期待値は vault の okaeri-room-upload-spec.md「窓を待つ間、新しい ID を守る」の表から決めた。
// 代役: 画面の部品、VRChat（まだ無い ID の確認には 404、空の ID の同意には 400 を返す）、書き出しと送信。時間は 1/50 に縮める。
using System; using System.Collections.Concurrent; using System.Collections.Generic; using System.Linq; using System.Net; using System.Threading; using System.Threading.Tasks;
using VRC.Core; using VRC.SDK3.Editor; using VRC.SDKBase; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api;

public class PublicAPIAttribute : Attribute { }
public class VisualElement
{
    public class Clock { Action f; public Clock Execute(Action a) { f = a; return this; } public async void Every(int ms) { var g = T.Round; while (g == T.Round) { await Task.Delay(ms / T.Speed); if (g == T.Round) f(); } } }
    public Clock schedule { get { return new Clock(); } } public void SetEnabled(bool b) { } public VisualElement Q(string n) { return this; }
}
public class Modal { public event EventHandler OnCancel; public static Action Ok; public static bool Shown; public static Modal CreateAndShow(string t, string x, Action ok, string b, VisualElement p) { Ok = ok; Shown = true; return new Modal(); } public void No() { OnCancel?.Invoke(this, null); } }
public class VRCSdkControlPanel { public class Win { public VisualElement rootVisualElement = new VisualElement(); } public static Win window = new Win(); }
public static class EditorUtility { public static bool DisplayDialog(string a, string b, string c, string d) { throw new Exception("画面の外の窓"); } }
public static class Undo { public static void RecordObject(object o, string s) { } }
public static class Debug { public static void LogError(string s) { } public static void LogException(Exception e) { } }
public static class VRC_EditorTools { public static bool DryRunState; }
public static class Tools { public static X[] FindSceneObjectsOfTypeAll<X>() { return new[] { (X)(object)T.Pm }; } }
public class Scene { public object udonProducts; }
public enum SdkBuildState { Idle, Building } public enum SdkUploadState { Idle, Uploading, Failure }
public class UploadException : Exception { public UploadException(string m) : base(m) { } }
namespace VRC.Core
{
    public class PipelineManager { public enum ContentType { world } public string blueprintId = ""; public void AssignId(ContentType c) { blueprintId = "wrld_" + Guid.NewGuid(); } }
    public static class Logger { public static void LogError(string s) { T.Said = s; } public static void LogWarning(string s) { } public static void LogException(Exception e) { } }
    public class APIUser { public string id = "me"; public static APIUser CurrentUser = new APIUser(); }
}
namespace VRC.SDKBase.Editor { public class OwnershipException : Exception { public OwnershipException(string m) : base(m) { } } }
namespace VRC.SDKBase.Editor.Api
{
    public interface IVRCContent { string ID { get; } }
    public struct VRCWorld : IVRCContent { public string ID { get; set; } public string AuthorId; public object UdonProducts; }
    public class VRCAgreementCheckRequest { public string AgreementCode, ContentId; public int Version; } public class VRCAgreementCheckResponse { public bool Agreed; }
    public struct VRCAgreement { public string AgreementCode, AgreementFulltext, ContentId; public int Version; }
    public class ApiErrorException : Exception { public HttpStatusCode StatusCode; public string ErrorMessage; public ApiErrorException(HttpStatusCode c, string m) { StatusCode = c; ErrorMessage = m; } }
    public static class VRCApi
    {
        public static async Task<VRCWorld> GetWorld(string id, bool force) { await Task.Delay(300 / T.Speed); T.Looked++; throw new ApiErrorException(HttpStatusCode.NotFound, "not found"); }
        public static async Task<VRCAgreementCheckResponse> CheckContentUploadConsent(VRCAgreementCheckRequest r) { await Task.Delay(100 / T.Speed); return new VRCAgreementCheckResponse(); }
        public static async Task<VRCAgreement> ContentUploadConsent(VRCAgreement r)
        {
            await Task.Delay(100 / T.Speed); T.Asked = r.ContentId;
            if (!r.ContentId.StartsWith("wrld_")) throw new ApiErrorException(HttpStatusCode.BadRequest, "contentId must be an ID: '" + r.ContentId + "'"); return r;
        }
    }
}
namespace VRC.SDK3.Editor
{
public partial class VRCSdkControlPanelWorldBuilder
{
    PipelineManager[] _pipelineManagers = { }; string _lastBlueprintId; VRCWorld _worldData; bool IsNewWorld; SdkBuildState _buildState; SdkUploadState _uploadState; Scene[] _scenes = { new Scene() };
    VisualElement _visualRoot = new VisualElement(), _infoFoldout = new VisualElement(), _saveChangesButton = new VisualElement(), _discardChangesButton = new VisualElement(), _thumbnailBlock = new VisualElement(), _visibilityBlock = new VisualElement();
    public EventHandler OnContentChanged; public event EventHandler OnSdkBuildStart, OnSdkUploadStart; public string SentId;
    public void Open() { CreateContentInfoGUI(_visualRoot); } public void Rebuild() { CreateContentInfoGUI(_visualRoot); } public void Off() { UiEnabled = false; }
    async Task<Exception> HandleUploadError(Exception e) { await Task.Delay(100 / T.Speed); return e; }
    Task VerifyUploadPermissions() { return Task.CompletedTask; } Task VerifyAiUsageSelection(VRCWorld w, CancellationToken c) { return Task.CompletedTask; }
    async Task<(string path, string signature)> BuildWithSignature() { OnSdkBuildStart?.Invoke(this, EventArgs.Empty); _buildState = SdkBuildState.Building; await Task.Delay(2000 / T.Speed); _buildState = SdkBuildState.Idle; await Task.Delay(3000 / T.Speed); return ("p", "s"); }
    async Task Upload(VRCWorld w, string p, string s, string t, CancellationToken c) { _uploadState = SdkUploadState.Uploading; OnSdkUploadStart?.Invoke(this, EventArgs.Empty); await Task.Delay(100 / T.Speed); SentId = T.Pm.blueprintId; }
}
}
public class Loop : SynchronizationContext // Unity と同じく、続きを1本のスレッドで流す
{
    readonly BlockingCollection<Action> q = new BlockingCollection<Action>();
    public override void Post(SendOrPostCallback d, object s) { try { q.Add(() => d(s)); } catch (InvalidOperationException) { } }
    public static void Run(Func<Task> f) { var l = new Loop(); SetSynchronizationContext(l); var t = f(); t.ContinueWith(_ => l.q.CompleteAdding(), TaskScheduler.Default); foreach (var a in l.q.GetConsumingEnumerable()) a(); t.GetAwaiter().GetResult(); }
}
public class NoScreen { }
static class T
{
    public const int Speed = 50; public static int Round, Looked; public static PipelineManager Pm; public static string Asked, Said; static bool failed;
    static void Ok(string name, bool ok, string got) { Console.WriteLine((ok ? "ok   " : "FAIL ") + name + (ok ? "" : " → " + got)); failed |= !ok; }
    static Task Sec(double s) { return Task.Delay(TimeSpan.FromSeconds(s / Speed)); }
    class R { public string Error, First, Sent; public int Ready; public bool Agreed; public override string ToString() { return "error=" + Error + " first=" + First + " asked=" + Asked + " sent=" + Sent + " ready=" + Ready + " said=" + Said; } }
    // 1回分。guard=false は前の3回と同じ送り方。ok=本人が窓を押すまでの秒数（0 なら押さない）
    static R One(bool guard, double ok, Func<VRCSdkControlPanelWorldBuilder, Task> during = null, Action<VRCSdkControlPanelWorldBuilder> before = null)
    {
        var r = new R(); Round++; Looked = 0; Asked = Said = null; Pm = new PipelineManager(); Modal.Shown = false; IdGuard.Second = 1.0 / Speed;
        Loop.Run(async () =>
        {
            var b = new VRCSdkControlPanelWorldBuilder(); b.Open(); await Sec(3); before?.Invoke(b);
            var g = new IdGuard(b, () => Pm.blueprintId); b.OnSdkBuildStart += (s, e) => { if (guard) g.Check(); r.Agreed = true; }; if (guard) b.OnSdkUploadStart += (s, e) => g.Check();
            Func<Task> send = () => { var t = b.BuildAndUpload(new VRCWorld(), null); r.First = Pm.blueprintId; return t; };
            Func<Task> person = async () => { while (!Modal.Shown) await Sec(1); if (during != null) await during(b); await Sec(ok); if (ok > 0) Modal.Ok(); }; var p = person();
            try { await (guard ? g.Hold(send, () => r.Agreed, () => r.Ready++) : send()); } catch (Exception e) { r.Error = e.Message; }
            r.Sent = b.SentId; Round++;
        });
        return r;
    }
    static int Main()
    {
        var x = One(false, 30); Ok("直す前: 窓の間に ID が消え、空の ID で断られる（本番の文と同じ）", x.First.StartsWith("wrld_") && Asked == "" && Said == "contentId must be an ID: ''" && x.Error == "Failed to agree to the ownership agreement" && x.Sent == null, x.ToString());
        x = One(true, 30); Ok("直した後: 付いた ID のまま同意・書き出し・送信まで進む", x.Error == null && x.First.StartsWith("wrld_") && Asked == x.First && x.Sent == x.First && Looked == 0, x.ToString());
        Ok("案内は20秒残ったのを見てから1回", x.Ready == 1, x.ToString());
        x = One(true, 90); Ok("長く待っても残る", x.Error == null && x.Sent == x.First && x.Ready == 1, x.ToString());
        x = One(true, 3); Ok("案内の前に押しても進む", x.Error == null && x.Sent == x.First, x.ToString());
        x = One(true, 0, b => { b.Rebuild(); return Task.CompletedTask; }); Ok("それでも消えたら、同意も送信もせず止まる", x.Error == "新しい ID が途中で変わった" && Asked == null && x.Sent == null && x.Ready == 0, x.ToString());
        x = One(true, 0, b => { Pm.blueprintId = "wrld_" + Guid.NewGuid(); return Task.CompletedTask; }); Ok("別の ID に変わっても止まる", x.Error == "新しい ID が途中で変わった" && x.Sent == null, x.ToString());
        x = One(true, 5, b => { b.OnSdkBuildStart += (s, e) => { Later(); }; return Task.CompletedTask; }); Ok("書き出しの間に変わったら、送信の前に止まる", x.Error == "新しい ID が途中で変わった" && x.Sent == null, x.ToString());
        x = One(true, 5, null, b => { Pm.blueprintId = "wrld_" + Guid.NewGuid(); b.Off(); Wake(b); }); Ok("始める前に ID があれば送らない", x.Error == "送る前のシーンに ID がある" && x.First == null, x.ToString());
        x = One(true, 5, null, b => b.Off()); Ok("SDK の画面の用意が終わらなければ送らない", x.Error == "SDK の画面の用意が終わらない" && x.First == null, x.ToString());
        try { new IdGuard(new NoScreen(), () => ""); Ok("止める所が無ければ送らない", false, "例外なし"); } catch (Exception e) { Ok("止める所が無ければ送らない", e.Message == "SDK の画面を止める所が見つからない", e.Message); }
        Console.WriteLine(failed ? "FAILED" : "all ok"); return failed ? 1 : 0;
    }
    static async void Later() { await Sec(1); Pm.blueprintId = ""; }
    static async void Wake(VRCSdkControlPanelWorldBuilder b) { await Sec(2); typeof(VRCSdkControlPanelWorldBuilder).GetField("_uiEnabled", System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Instance).SetValue(b, true); }
}
