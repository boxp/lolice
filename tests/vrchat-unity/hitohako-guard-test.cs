// AvatarIdGuard の試験（BOXP-1397。元は BOXP-1436）。期待値は vault の Projects/hitohako-3d/vrchat-upload-spec.md 1節（前からあるアバターは変えない）と3節の4・5から決めた。
// 代役: 画面の部品、VRChat（予約・削除を記録する）、書き出しと送信。時間は 1/50 に縮める。
using System; using System.Collections.Concurrent; using System.Collections.Generic; using System.Linq; using System.Reflection; using System.Threading; using System.Threading.Tasks;

public class El { public void SetEnabled(bool b) { } public bool PopupEnabled; }
public class PipelineManager { public string blueprintId = ""; }
public class GameObject { public PipelineManager Pm; public bool TryGetComponent<X>(out PipelineManager p) { p = Pm; return true; } }
public struct VRCAvatar { public string ID; }
public class PerPlatformOverrides { public class Option { } }
public static class VRC_EditorTools { public static bool DryRunState; }
public static class VRC_SdkBuilder { public enum BuildType { Publish } public static BuildType ActiveBuildType; }
public static class Undo { public static void RecordObject(object o, string s) { } }
public static class Core { public static class Logger { public static void Log(string s) { } } }
public class UploadException : Exception { public UploadException(string m) : base(m) { } }
public class BuilderException : Exception { public BuilderException(string m) : base(m) { } }
public static class VRCApi
{
    public static async Task<VRCAvatar> CreateAvatarRecord(VRCAvatar a, Action<string, float> p, CancellationToken c) { await T.Sec(1); a.ID = T.Give; T.Made.Add(a.ID); return a; }
    public static async Task DeleteAvatar(string id) { T.Deleted.Add(id); await T.Sec(1); }
}
public static class VRCCopyrightAgreement { public static async Task CheckCopyrightAgreement(PipelineManager p, VRCAvatar a) { T.Window = new TaskCompletionSource<bool>(); if (!await T.Window.Task) throw new Exception("やめた"); T.AgreedId = p.blueprintId; } }
public partial class AvatarBuilder
{
    El _infoFoldout = new El(), _saveChangesButton = new El(), _discardChangesButton = new El(), _buildAndTestButton = new El(), _buildAndUploadButton = new El(), _thumbnail = new El(), _avatarSelector = new El(), _primaryStyleField, _secondaryStyleField, _visualRoot;
    GameObject _selectedAvatar; string _lastBlueprintId = ""; CancellationTokenSource _avatarUploadCancellationTokenSource; CancellationToken _avatarUploadCancellationToken;
    public event EventHandler OnSdkBuildStart, OnSdkUploadStart, OnSdkBuildError; public event EventHandler<(string, float)> OnSdkUploadProgress; public string Sent; public bool BuildFails;
    public async void Open(GameObject g, double ready) { _selectedAvatar = g; await T.Sec(ready); UiEnabled = true; var r = T.Round; while (r == T.Round) { await T.Sec(1); if (r == T.Round) CheckBlueprintChanges(); } }
    async void HandleAvatarSwitch(El e) { UiEnabled = false; await T.Sec(1); _selectedAvatar.Pm.blueprintId = ""; UiEnabled = true; } // 記録を読めなかった時に、SDK が場面の ID を消す動き
    async Task<Exception> HandleUploadError(Exception e) { await T.Sec(0.1); return e; } async Task<Exception> HandleBuildError(Exception e) { OnSdkBuildError?.Invoke(this, EventArgs.Empty); await T.Sec(0.1); return e; } Task VerifyUploadPermissions() { return Task.CompletedTask; }
    async Task<string> Build(GameObject g, bool t, List<PerPlatformOverrides.Option> o) { OnSdkBuildStart?.Invoke(this, EventArgs.Empty); await T.Sec(5); if (BuildFails) throw await HandleBuildError(new BuilderException("書き出せない")); return "p"; }
    async Task Upload(GameObject g, VRCAvatar a, bool first, string b, string t, CancellationToken c) { OnSdkUploadStart?.Invoke(this, EventArgs.Empty); await T.Sec(1); Sent = g.Pm.blueprintId; }
}
public class Loop : SynchronizationContext // Unity と同じく、続きを1本のスレッドで流す
{
    readonly BlockingCollection<Action> q = new BlockingCollection<Action>();
    public override void Post(SendOrPostCallback d, object s) { try { q.Add(() => d(s)); } catch (InvalidOperationException) { } }
    public static void Run(Func<Task> f) { var l = new Loop(); SetSynchronizationContext(l); var t = f(); t.ContinueWith(_ => l.q.CompleteAdding(), TaskScheduler.Default); foreach (var a in l.q.GetConsumingEnumerable()) a(); t.GetAwaiter().GetResult(); }
}
static class T
{
    const double Speed = 50; public static int Round; public static string Give, AgreedId; public static List<string> Made = new List<string>(), Deleted = new List<string>(); public static TaskCompletionSource<bool> Window; static bool failed;
    static readonly string New = "avtr_" + Guid.NewGuid(), Old = "avtr_" + Guid.NewGuid();
    public static Task Sec(double s) { return Task.Delay(TimeSpan.FromSeconds(s / Speed)); }
    class R { public string Error, Sent, Id; public int Ready; public List<string> Named = new List<string>(); }
    static void Ok(string name, bool ok, R r) { Console.WriteLine((ok ? "ok   " : "FAIL ") + name + (ok ? "" : " → error=" + r?.Error + " sent=" + r?.Sent + " id=" + r?.Id + " agreed=" + AgreedId + " named=" + r?.Named.Count + " ready=" + r?.Ready + " deleted=" + string.Join(",", Deleted))); failed |= !ok; }
    // answer: 窓が出てから本人が答えるまでの秒と答え。during: 窓が出ている間に場面へ起きること
    static R One(bool guard, double wait, bool yes, Action<PipelineManager> during = null, string start = "", string give = null, double open = 1, bool buildFails = false, Action<PipelineManager> building = null, double late = 2)
    {
        var r = new R(); Round++; Give = give ?? New; AgreedId = null; Made.Clear(); Deleted.Clear(); Window = null; AvatarIdGuard.Second = 1 / Speed;
        Loop.Run(async () =>
        {
            var g = new GameObject { Pm = new PipelineManager { blueprintId = start } }; var b = new AvatarBuilder { BuildFails = buildFails }; b.Open(g, open); if (!guard) await Sec(3); var agreed = false;
            var w = new AvatarIdGuard(b, () => g.Pm.blueprintId, v => g.Pm.blueprintId = v, new[] { Old });
            b.OnSdkBuildStart += (s, e) => { if (guard) w.Check(); agreed = true; Later(building, g.Pm, late); }; b.OnSdkBuildError += (s, e) => w.Keep(); b.OnSdkUploadStart += (s, e) => { if (guard) w.Check(); };
            Func<Task> person = async () => { while (Window == null) { if (r.Error != null) return; await Sec(0.2); } await Sec(5); during?.Invoke(g.Pm); await Sec(wait - 5); Window.TrySetResult(yes); }; var p = person();
            Func<Task> send = () => b.BuildAndUpload(g, new VRCAvatar());
            try { await (guard ? w.Hold(send, () => agreed, id => r.Named.Add(id), () => r.Ready++) : send()); } catch (Exception e) { r.Error = e.Message; }
            if (Window != null) await p; await Sec(8); r.Sent = b.Sent; r.Id = g.Pm.blueprintId; Round++; // 止めた後に本人が答えた時の、SDK の後始末まで見る
        });
        return r;
    }
    static async void Later(Action<PipelineManager> f, PipelineManager p, double s) { if (f == null) return; await Sec(s); f(p); }
    static int Main()
    {
        var x = One(false, 30, true); Ok("見張り無し: 窓の間に、SDK の画面が場面の ID を消してしまう", AgreedId == "", x);
        x = One(true, 30, true); Ok("見張りあり: 予約した ID のまま、同意・書き出し・送信まで進む", x.Error == null && x.Sent == New && AgreedId == New && x.Named.SequenceEqual(new[] { New }) && Deleted.Count == 0, x);
        Ok("案内は、20秒残ったのを見てから1回", x.Ready == 1, x);
        x = One(true, 90, true); Ok("長く待っても残る。案内は1回", x.Error == null && x.Sent == New && x.Ready == 1, x);
        x = One(true, 6, true); Ok("案内の前に押しても進む", x.Error == null && x.Sent == New && x.Ready == 0, x);
        x = One(true, 30, false); Ok("本人がやめたら送らない。消えるのは予約だけ", x.Error == "やめた" && x.Sent == null && Deleted.SequenceEqual(new[] { New }), x);
        x = One(true, 6, true, buildFails: true); Ok("書き出しに失敗したら、消えるのは予約だけ", x.Error == "書き出せない" && x.Sent == null && Deleted.SequenceEqual(new[] { New }), x);
        x = One(true, 30, false, p => p.blueprintId = Old); Ok("窓の間に既存の ID へ変わったら止まる。その後に本人がやめても、既存のアバターは消えない", x.Error == "新しい ID が途中で変わった" && x.Sent == null && !Deleted.Contains(Old), x);
        x = One(true, 6, true, building: p => p.blueprintId = Old); Ok("書き出しの間に既存の ID へ変わったら、送信の前に止まり、既存のアバターへ送らない・消さない", x.Error == "新しい ID が途中で変わった" && x.Sent == null && !Deleted.Contains(Old), x);
        x = One(true, 6, true, buildFails: true, building: p => p.blueprintId = Old); Ok("書き出しの間に既存の ID へ変わり、書き出しも失敗しても、既存のアバターは消えない", x.Error == "書き出せない" && x.Sent == null && !Deleted.Contains(Old), x);
        x = One(true, 6, true, buildFails: true, building: p => p.blueprintId = Old, late: 4.95); Ok("失敗の直前に変わっても、既存のアバターは消えない", x.Error == "書き出せない" && x.Sent == null && !Deleted.Contains(Old), x);
        x = One(true, 30, true, give: Old); Ok("予約が既存の ID だったら止まる", x.Error == "新しい ID ではない" && x.Named.Count == 0, x);
        x = One(true, 30, true, give: "../x"); Ok("予約の形が違えば止まる", x.Error == "新しい ID ではない" && x.Named.Count == 0, x);
        x = One(true, 30, true, start: Old); Ok("始める前に ID があれば、予約も作らない", x.Error == "送る前の場面に ID がある" && Made.Count == 0, x);
        x = One(true, 30, true, open: 100); Ok("SDK の画面の用意が終わらなければ、予約も作らない", x.Error == "SDK の画面の用意が終わらない" && Made.Count == 0, x);
        try { new AvatarIdGuard(new El(), () => "", v => { }, new string[0]); Ok("止める所が無ければ送らない", false, null); } catch (Exception e) { Ok("止める所が無ければ送らない", e.Message == "SDK の画面を止める所が見つからない", null); }
        Console.WriteLine(failed ? "FAILED" : "all ok"); return failed ? 1 : 0;
    }
}
