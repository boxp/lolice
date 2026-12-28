// 送る道具のうち、Unity が無くても動く所の試験（BOXP-1493。見張りの元は BOXP-1436・1397）。期待値は vault の Projects/hitohako-3d/vrchat-upload-spec.md から決めた:
// 1節（前からあるアバターは変えない）、3節の4・5・7 とサーバーを読んだ結果の表、11節の「1着の結果」の表・性能の段階・前からのアバターの見方。
// 代役: 画面の部品、VRChat（予約・削除を記録する）、書き出しと送信。時間は 1/50 に縮める。
using System; using System.Collections.Concurrent; using System.Collections.Generic; using System.Linq; using System.Net; using System.Threading; using System.Threading.Tasks;

public class El { public El rootVisualElement { get { return this; } } public El Q(string n) { return this; } public void SetEnabled(bool b) { } public bool PopupEnabled; }
public class PipelineManager { public string blueprintId = ""; }
public class GameObject { public PipelineManager Pm; public bool TryGetComponent<X>(out PipelineManager p) { p = Pm; return true; } }
public interface IVRCContent { string ID { get; } }
public struct VRCAvatar : IVRCContent { public string ID { get; set; } }
public class PerPlatformOverrides { public class Option { } }
public static class VRC_EditorTools { public static bool DryRunState; }
public static class VRC_SdkBuilder { public enum BuildType { Publish } public static BuildType ActiveBuildType; }
public static class Undo { public static void RecordObject(object o, string s) { } }
public static class Core { public static class Logger { public static void Log(string s) { } } }
public class UploadException : Exception { public UploadException(string m) : base(m) { } }
public class BuilderException : Exception { public BuilderException(string m) : base(m) { } }
public class OwnershipException : Exception { public OwnershipException(string m) : base(m) { } }
public class ApiErrorException : Exception { public HttpStatusCode StatusCode; public string ErrorMessage; public ApiErrorException(int c) { StatusCode = (HttpStatusCode)c; } }
public class PublicAPIAttribute : Attribute { }
public static class VRCSdkControlPanel { public static El window = new El(); }
public static class EditorUtility { public static bool DisplayDialog(string a, string b, string c, string d) { throw new Exception("SDK の窓ではない所に出た"); } }
public class Modal // 同意の窓。本人は OK か、×（Cancel）を押す
{
    public event EventHandler OnCancel; Action ok; public static Modal CreateAndShow(string title, string text, Action ok, string button, El block) { return T.Window = new Modal { ok = ok }; }
    public void Answer(bool yes) { if (yes) ok(); else OnCancel?.Invoke(this, EventArgs.Empty); }
}
public static class VRCApi
{
    public static async Task<VRCAvatar> CreateAvatarRecord(VRCAvatar a, Action<string, float> p, CancellationToken c) { await T.Sec(1); if (T.Give == null) throw new ApiErrorException(429); a.ID = T.Give; T.Made.Add(a.ID); return a; }
    public static async Task DeleteAvatar(string id) { T.Deleted.Add(id); await T.Sec(1); }
}
public static partial class VRCCopyrightAgreement { const string AgreementText = ""; static Task<bool> HasAgreement(string id) { return Task.FromResult(false); } static Task<bool> Agree(string id) { T.AgreedId = id; return Task.FromResult(!T.AgreeFails); } }
public partial class AvatarBuilder
{
    El _infoFoldout = new El(), _saveChangesButton = new El(), _discardChangesButton = new El(), _buildAndTestButton = new El(), _buildAndUploadButton = new El(), _thumbnail = new El(), _avatarSelector = new El(), _primaryStyleField, _secondaryStyleField, _visualRoot;
    GameObject _selectedAvatar; string _lastBlueprintId = ""; CancellationTokenSource _avatarUploadCancellationTokenSource; CancellationToken _avatarUploadCancellationToken;
    public event EventHandler OnSdkBuildStart, OnSdkUploadStart, OnSdkBuildError, OnSdkUploadError; public event EventHandler<(string, float)> OnSdkUploadProgress; public string Sent; public bool BuildFails; public bool Ui { get { return UiEnabled; } }
    public int Listeners { get { return new Delegate[] { OnSdkBuildStart, OnSdkUploadStart, OnSdkBuildError, OnSdkUploadError }.Sum(d => d == null ? 0 : d.GetInvocationList().Length); } }
    public async void Open(GameObject g, double ready) { _selectedAvatar = g; await T.Sec(ready); UiEnabled = true; var r = T.Round; while (r == T.Round) { await T.Sec(1); if (r == T.Round) CheckBlueprintChanges(); } }
    async void HandleAvatarSwitch(El e) { UiEnabled = false; await T.Sec(1); _selectedAvatar.Pm.blueprintId = ""; UiEnabled = true; } // 記録を読めなかった時に、SDK が場面の ID を消す動き
    async Task<Exception> HandleUploadError(Exception e) { OnSdkUploadError?.Invoke(this, EventArgs.Empty); await T.Sec(0.1); return e; } async Task<Exception> HandleBuildError(Exception e) { OnSdkBuildError?.Invoke(this, EventArgs.Empty); await T.Sec(0.1); return e; } Task VerifyUploadPermissions() { return Task.CompletedTask; }
    async Task<string> Build(GameObject g, bool t, List<PerPlatformOverrides.Option> o) { OnSdkBuildStart?.Invoke(this, EventArgs.Empty); await T.Sec(5); if (BuildFails) throw await HandleBuildError(new BuilderException("書き出せない")); return "p"; }
    async Task Upload(GameObject g, VRCAvatar a, bool first, string b, string t, CancellationToken c) { OnSdkUploadStart?.Invoke(this, EventArgs.Empty); await T.Sec(1); Sent = g.Pm.blueprintId; T.Uploaded.Add(Sent); }
}
public class Loop : SynchronizationContext // Unity と同じく、続きを1本のスレッドで流す
{
    readonly BlockingCollection<Action> q = new BlockingCollection<Action>();
    public override void Post(SendOrPostCallback d, object s) { try { q.Add(() => d(s)); } catch (InvalidOperationException) { } }
    public static void Run(Func<Task> f) { var l = new Loop(); SetSynchronizationContext(l); var t = f(); t.ContinueWith(_ => l.q.CompleteAdding(), TaskScheduler.Default); foreach (var a in l.q.GetConsumingEnumerable()) a(); t.GetAwaiter().GetResult(); }
}
static class T
{
    const double Speed = 50; public static int Round; public static string Give, AgreedId; public static bool AgreeFails; public static List<string> Made = new List<string>(), Deleted = new List<string>(), Uploaded = new List<string>(); public static Modal Window; static bool failed;
    static readonly string New = "avtr_" + Guid.NewGuid(), Next = "avtr_" + Guid.NewGuid(), Old = "avtr_" + Guid.NewGuid(); const string No = "You must agree to the ownership agreement to upload";
    public static Task Sec(double s) { return Task.Delay(TimeSpan.FromSeconds(s / Speed)); }
    class R { public string Error, Sent, Id; public Exception What; public int Ready; public bool Agreed; public List<string> Named = new List<string>(); }
    static void Ok(string name, bool ok, R r = null) { Console.WriteLine((ok ? "ok   " : "FAIL ") + name + (ok || r == null ? "" : " → error=" + r.Error + " sent=" + r.Sent + " id=" + r.Id + " agreed=" + AgreedId + " named=" + r.Named.Count + " ready=" + r.Ready + " deleted=" + string.Join(",", Deleted))); failed |= !ok; }
    static void Reset() { Round++; AgreedId = null; AgreeFails = false; Made.Clear(); Deleted.Clear(); Uploaded.Clear(); Window = null; AvatarIdGuard.Second = 1 / Speed; }
    // 1体を送る。wait・yes: 窓が出てから本人が答えるまでの秒と答え。during: 窓が出ている間に場面へ起きること
    static async Task<R> Send(AvatarBuilder b, GameObject g, IEnumerable<string> known, bool guard, double wait, bool yes, Action<PipelineManager> during = null, Action<PipelineManager> building = null, double late = 2)
    {
        var r = new R(); Window = null; b.Sent = null; var w = new AvatarIdGuard(b, () => g.Pm.blueprintId, v => g.Pm.blueprintId = v, known);
        EventHandler start = (s, e) => { if (guard) w.Check(); r.Agreed = true; Later(building, g.Pm, late); }, keep = (s, e) => w.Keep(), up = (s, e) => { if (guard) w.Check(); }; b.OnSdkBuildStart += start; b.OnSdkBuildError += keep; b.OnSdkUploadError += keep; b.OnSdkUploadStart += up;
        Func<Task> person = async () => { while (Window == null) { if (r.Error != null) return; await Sec(0.2); } var here = Window; await Sec(5); during?.Invoke(g.Pm); await Sec(wait - 5); here.Answer(yes); }; var p = person(); Func<Task> send = () => b.BuildAndUpload(g, new VRCAvatar());
        try { await (guard ? w.Hold(send, () => r.Agreed, id => r.Named.Add(id), () => r.Ready++) : send()); } catch (Exception e) { r.What = e; r.Error = e.Message; }
        if (Window != null) await p; await Sec(8); r.Sent = b.Sent; r.Id = g.Pm.blueprintId; b.OnSdkBuildStart -= start; b.OnSdkBuildError -= keep; b.OnSdkUploadError -= keep; b.OnSdkUploadStart -= up; return r; // 止めた後に本人が答えた時の、SDK の後始末まで見る
    }
    static R One(bool guard, double wait, bool yes, Action<PipelineManager> during = null, string start = "", string give = "", double open = 1, bool buildFails = false, Action<PipelineManager> building = null, double late = 2, bool agreeFails = false)
    {
        R r = null; Reset(); Give = give == "" ? New : give; AgreeFails = agreeFails;
        Loop.Run(async () => { var g = new GameObject { Pm = new PipelineManager { blueprintId = start } }; var b = new AvatarBuilder { BuildFails = buildFails }; b.Open(g, open); if (!guard) await Sec(3); r = await Send(b, g, new[] { Old }, guard, wait, yes, during, building, late); Round++; });
        return r;
    }
    static async void Later(Action<PipelineManager> f, PipelineManager p, double s) { if (f == null) return; await Sec(s); f(p); }
    // 同じ SDK の画面で、場面を開き直して2体続けて送る。1体目の後と、道具の窓を待つ間は、SDK の画面が止まったまま
    static R[] Two(bool first = true, bool second = true, bool secondFails = false, Action<PipelineManager> during = null, string give = null)
    {
        var r = new R[2]; Reset();
        Loop.Run(async () =>
        {
            var b = new AvatarBuilder(); GameObject g = null; Action open = () => { Round++; g = new GameObject { Pm = new PipelineManager() }; b.Open(g, 1); };
            open(); await new AvatarIdGuard(b, () => "", v => { }, new string[0]).Freeze(); Ok("  道具の窓を待つ間は、SDK の画面のボタンを止める", !b.Ui); await Sec(5); Ok("  待っても、止まったまま", !b.Ui);
            open(); Give = New; r[0] = await Send(b, g, new[] { Old }, true, 6, first); Ok("  1体目が終わると、受け手は残っていない", b.Listeners == 0 && !b.Ui);
            open(); Give = give ?? Next; b.BuildFails = secondFails; r[1] = await Send(b, g, new[] { Old, New }, true, 30, second, during); Round++;
        });
        return r;
    }

    // ---- 送る順番（11節の「1着の結果」の表）
    static readonly string[] Ids = { "henshin", "seifuku", "shifuku", "kani", "taiso", "mizugi" };
    class Run6 { public string End; public List<string> Sent = new List<string>(), Shown = new List<string>(); }
    // person: 窓が出た回数・残っている着・今の印 → 本人が選んだ着。result: 着ごとの結果。still: 送った数 → 続けてよいか
    static Run6 Go(Func<int, string[], string[], string[]> person, Func<string, SendLine.Result> result, Func<int, bool> still = null)
    {
        var x = new Run6(); var n = 0; Func<string[], string[], Task<string[]>> ask = (left, ticks) => { x.Shown.Add(string.Join(",", left) + "|" + string.Join(",", ticks)); if (x.Shown.Count > 20) throw new Exception("終わらない"); return Task.FromResult(person(n++, left, ticks)); };
        x.End = SendLine.Run(Ids, ask, id => { x.Sent.Add(id); return Task.FromResult(result(id)); }, () => still == null || still(x.Sent.Count)).GetAwaiter().GetResult(); return x;
    }
    // 仕様の表を、そのまま順に当てはめる
    static Run6 Want(string[] ticked, Dictionary<string, SendLine.Result> result)
    {
        var x = new Run6(); var left = Ids.ToList(); x.Shown.Add(string.Join(",", left) + "|"); x.End = "done"; if (ticked.Length == 0) { x.End = "later"; return x; }
        for (var i = 0; i < ticked.Length; i++)
        {
            x.Sent.Add(ticked[i]); if (result[ticked[i]] == SendLine.Result.Stop) { x.End = "stop"; return x; } if (result[ticked[i]] == SendLine.Result.Ok) { left.Remove(ticked[i]); continue; }
            var rest = ticked.Skip(i + 1).ToArray(); x.Shown.Add(string.Join(",", left) + "|" + string.Join(",", rest)); if (rest.Length == 0) x.End = "later"; // 取りやめたら窓に戻る。印が残っていなければ、本人は閉じる
        }
        return x;
    }
    static bool Same(Run6 a, Run6 b) { return a.End == b.End && a.Sent.SequenceEqual(b.Sent) && a.Shown.SequenceEqual(b.Shown); }
    static IEnumerable<Dictionary<string, SendLine.Result>> Results(string[] ids) { var all = (int)Math.Pow(3, ids.Length); for (var k = 0; k < all; k++) { var d = new Dictionary<string, SendLine.Result>(); var v = k; foreach (var id in ids) { d[id] = (SendLine.Result)(v % 3); v /= 3; } yield return d; } }
    static void Order()
    {
        int good = 0, all = 0; foreach (var d in Results(Ids)) { all++; if (Same(Go((n, left, ticks) => n == 0 ? Ids : ticks, id => d[id]), Want(Ids, d))) good++; } Ok("全部に印: 1着の結果の並び " + all + "通り（合った数 " + good + "）", all == 729 && good == 729);
        good = all = 0; var none = 0; for (var mask = 0; mask < 64; mask++) { var ticked = Ids.Where((_, i) => (mask >> i & 1) == 1).ToArray(); foreach (var d in Results(ticked)) { all++; var x = Go((n, left, ticks) => n == 0 ? ticked.Reverse().ToArray() : ticks, id => d[id]); if (Same(x, Want(ticked, d))) good++; if (mask == 0 && x.Sent.Count == 0 && x.End == "later") none++; } }
        Ok("印の入れ方 64通りと、その着の結果の全部 " + all + "通り（合った数 " + good + "）。印の無い着は送らない", all == 4096 && good == 4096); Ok("印が1つも無ければ、何も送らない", none == 1);
        var y = Go((n, left, ticks) => Ids, id => SendLine.Result.Ok); Ok("送った着は、窓がもう一度選ばせても送らない", y.End == "done" && y.Sent.SequenceEqual(Ids)); var tried = 0;
        y = Go((n, left, ticks) => n < 3 ? Ids : null, id => id == "henshin" ? SendLine.Result.Ok : SendLine.Result.Cancel); Ok("取りやめが続いても、先に送った着は1回だけ", y.Sent.Count(s => s == "henshin") == 1 && y.Sent.SequenceEqual(new[] { "henshin", "seifuku", "seifuku", "seifuku" }) && y.End == "later");
        y = Go((n, left, ticks) => n == 0 ? Ids : new[] { "seifuku", "mizugi" }, id => id == "seifuku" && tried++ == 0 ? SendLine.Result.Cancel : SendLine.Result.Ok); Ok("取りやめた着に、もう一度印を入れれば送れる。印を外した着は送らない", y.End == "done" && y.Sent.SequenceEqual(new[] { "henshin", "seifuku", "seifuku", "mizugi" }));
        y = Go((n, left, ticks) => null, id => SendLine.Result.Ok); Ok("「閉じて、あとにする」なら、何も送らない", y.End == "later" && y.Sent.Count == 0); y = Go((n, left, ticks) => new[] { "dress" }, id => SendLine.Result.Ok); Ok("一覧に無い着は送らない", y.End == "later" && y.Sent.Count == 0);
        good = 0; for (var k = 0; k <= 6; k++) { y = Go((n, left, ticks) => Ids, id => SendLine.Result.Ok, sent => sent < k); if (y.Sent.SequenceEqual(Ids.Take(k)) && y.End == (k == 6 ? "done" : "later")) good++; } Ok("途中で道具の窓を閉じるか設定が外されたら、次の着を始めない（7通りのうち合った数 " + good + "）", good == 7);
    }

    // ---- 前からあるアバターの比べ方（11節: 前からの物は全部同じ。先に送った物は、押した時にあれば公開設定と名前がその時と同じ、押した後に送った物なら、ある・非公開・送った名前）
    static string Row(string id, string version = "3", string time = "2026-12-01T00:00:00Z", string status = "private", string name = "a") { return string.Join("\t", id, version, time, status, name); }
    static void List()
    {
        var ours = new Dictionary<string, string> { { "S1", "ひとはこ 変身後 v1" } }; var s1 = Row("S1", "1", "t1", "private", "ひとはこ 変身後 v1"); var start = new[] { Row("A"), Row("B", status: "public", name: "b"), s1 };
        Func<string, string[], AvatarList.Diff> c = (id, now) => AvatarList.Compare(start, now, ours, id); var more = start.Concat(new[] { Row("N") }).ToArray();
        var d = c("N", more); Ok("増えたのが新しい1件だけなら合格", d.Same && d.Found && d.Before == 2 && d.Extra == 0); d = c(null, start); Ok("何も増えていない", d.Same && !d.Found && d.Extra == 0); d = c("N", start); Ok("新しい物が一覧に無ければ、見つからない", d.Same && !d.Found);
        foreach (var (what, line) in new[] { ("版", Row("A", version: "4")), ("更新の時刻", Row("A", time: "2026-12-02T00:00:00Z")), ("公開設定", Row("A", status: "public")), ("名前", Row("A", name: "x")) }) { d = c("N", new[] { line }.Concat(more.Skip(1)).ToArray()); Ok("前からの物の" + what + "が変わったら要確認", !d.Same && d.Changed == 1); }
        d = c("N", more.Skip(1).ToArray()); Ok("前からの物が消えたら要確認", !d.Same && d.Changed == 1); d = c("N", more.Concat(new[] { Row("Z") }).ToArray()); Ok("知らない物が増えたら要確認", !d.Same && d.Extra == 1); d = c(null, more); Ok("新しい ID が分からないのに増えていれば、知らない物", !d.Same && d.Extra == 1);
        d = c("N", new[] { start[0], start[1], Row("S1", "2", "t2", "private", "ひとはこ 変身後 v1"), Row("N") }); Ok("先に送った物の版と時刻だけの違いは、書くだけ", d.Same && d.Found && d.Moved == 1 && d.Broken == 0);
        foreach (var (what, line) in new[] { ("公開になった", Row("S1", "1", "t1", "public", "ひとはこ 変身後 v1")), ("名前が変わった", Row("S1", "1", "t1", "private", "x")), ("消えた", Row("Q")) }) { d = c("N", new[] { start[0], start[1], line, Row("N") }); Ok("先に送った物が" + what + "ら要確認", !d.Same && d.Broken == 1); }
        d = AvatarList.Compare(new[] { Row("A") }, new[] { Row("A"), s1, Row("N") }, ours, "N"); Ok("「送り始める」の後に送った物は、知らない物に数えない", d.Same && d.Found && d.Ours == 1 && d.Moved == 0);
        var renamed = new[] { Row("A"), Row("S1", "1", "t1", "public", "本人が付けた名前") }; d = AvatarList.Compare(renamed, renamed.Concat(new[] { Row("N") }), ours, "N"); Ok("先に送った物の名前や公開設定を、「送り始める」より前に本人が変えていても、その後に変わらなければ合格", d.Same && d.Found && d.Ours == 1 && d.Broken == 0);
        d = AvatarList.Compare(renamed, new[] { Row("A"), s1, Row("N") }, ours, "N"); Ok("押した後に、名前か公開設定が変わったら要確認", !d.Same && d.Broken == 1);
        d = AvatarList.Compare(new[] { Row("A") }, new[] { Row("A"), Row("N") }, ours, "N"); Ok("先に送った物を、「送り始める」より前に本人が消していたら、数えない", d.Same && d.Found && d.Broken == 0 && d.Changed == 0);
        foreach (var (what, line) in new[] { ("公開になった", Row("S1", "1", "t1", "public", "ひとはこ 変身後 v1")), ("名前が変わった", Row("S1", "1", "t1", "private", "x")), ("消えた", Row("A2")) }) { d = AvatarList.Compare(new[] { Row("A"), Row("A2") }, new[] { Row("A"), Row("A2"), line, Row("N") }.Distinct(), ours, "N", new[] { "S1" }); Ok("押した後に送った物が" + what + "ら要確認", !d.Same && d.Broken == 1); }
        d = c("A", start); Ok("前からある ID は、新しい物ではない", !d.Found); d = c("S1", start); Ok("先に送った物の ID は、新しい物ではない", !d.Found);
    }

    // ---- 送った後にサーバーを読んだ結果（3節の表）と、終わり方の見分け
    static void Read()
    {
        var good = 0;
        for (var k = 0; k < 256; k++)
        {
            bool known = (k & 1) != 0, refused = (k & 2) != 0, cancelled = (k & 4) != 0, exists = (k & 8) != 0, pending = (k & 16) != 0, hidden = (k & 32) != 0, mine = (k & 64) != 0, added = (k & 128) != 0;
            // 「新しい ID が読めて、予約中でない」→ 送信済み。「新しい ID が無く、増えたアバターも無い」→ 印を外す。ほかは印を残す。VRChat は、消したアバターを hidden として残す事がある
            var gone = known ? !exists || cancelled && hidden && mine : refused; var want = gone ? added ? ServerRead.State.Unsure : ServerRead.State.Absent : known && !pending && !hidden && mine ? ServerRead.State.Sent : ServerRead.State.Unsure;
            if (ServerRead.Judge(known, refused, cancelled, exists, pending, hidden, mine, added) == want) good++;
        }
        Ok("サーバーを読んだ結果の表 256通り（合った数 " + good + "）", good == 256);
        Ok("本人が OK の前にやめた時だけ「取りやめ」", Ending.Cancelled(new OwnershipException(No), false) && Ending.Cancelled(new AggregateException(new OwnershipException(No)), false) && !Ending.Cancelled(new OwnershipException(No), true) && !Ending.Cancelled(new OwnershipException("Failed to agree to the ownership agreement"), false) && !Ending.Cancelled(new Exception(No), false) && !Ending.Cancelled(null, false));
        Ok("VRChat が予約を断ったと言い切れるのは、4xx の返事で、ID がまだ無い時だけ", new[] { 400, 401, 403, 429 }.All(c => Ending.Refused(new ApiErrorException(c), false)) && !new[] { 200, 302, 500, 502, 504 }.Any(c => Ending.Refused(new ApiErrorException(c), false)) && !Ending.Refused(new ApiErrorException(429), true) && !Ending.Refused(new TaskCanceledException(), false) && !Ending.Refused(null, false));
        const string line = "合格  SDK の性能ランク（PC。ちびコハコ付き。三角形のほかは Medium 以上）: "; // 26版の本物の検査の行
        Ok("性能の段階: 変身後は Very Poor でよい", RankLine.Fine(line + "VeryPoor（三角形 75033 のため）", "VeryPoor") && RankLine.Fine(line + "Medium（三角形 69990）", "VeryPoor")); Ok("性能の段階: ほかの5着は Medium 以上", new[] { "Excellent", "Good", "Medium" }.All(r => RankLine.Fine(line + r + "（三角形 69990）", "Medium")) && !new[] { "Poor", "VeryPoor", "None", "" }.Any(r => RankLine.Fine(line + r + "（三角形 75033 のため）", "Medium")));
        Ok("性能の段階: 読めない行や、知らない決まりは不合格", !RankLine.Fine(line + "None（三角形 0）", "VeryPoor") && !RankLine.Fine("合格  ", "VeryPoor") && !RankLine.Fine(line + "Medium（三角形 1）", "") && !RankLine.Fine(line + "Medium（三角形 1）", "Poor"));
    }

    static int Main()
    {
        var x = One(false, 30, true); Ok("見張り無し: 窓の間に、SDK の画面が場面の ID を消してしまう", x.Id == "", x);
        x = One(true, 30, true); Ok("見張りあり: 予約した ID のまま、同意・書き出し・送信まで進む", x.Error == null && x.Sent == New && AgreedId == New && x.Named.SequenceEqual(new[] { New }) && Deleted.Count == 0, x);
        Ok("案内は、20秒残ったのを見てから1回", x.Ready == 1, x);
        x = One(true, 90, true); Ok("長く待っても残る。案内は1回", x.Error == null && x.Sent == New && x.Ready == 1, x);
        x = One(true, 6, true); Ok("案内の前に押しても進む", x.Error == null && x.Sent == New && x.Ready == 0, x);
        x = One(true, 30, false); Ok("本人がやめたら送らない。消えるのは予約だけ", x.Error == No && x.Sent == null && Deleted.SequenceEqual(new[] { New }), x); Ok("その終わり方は「取りやめ」", Ending.Cancelled(x.What, x.Agreed), x);
        x = One(true, 6, true, agreeFails: true); Ok("OK を押したのに同意を送れなかった時は、送らない。「取りやめ」ではない", x.Sent == null && Deleted.SequenceEqual(new[] { New }) && !Ending.Cancelled(x.What, x.Agreed), x);
        x = One(true, 6, true, buildFails: true); Ok("書き出しに失敗したら、消えるのは予約だけ", x.Error == "書き出せない" && x.Sent == null && Deleted.SequenceEqual(new[] { New }) && !Ending.Cancelled(x.What, x.Agreed), x);
        x = One(true, 30, false, p => p.blueprintId = Old); Ok("窓の間に既存の ID へ変わったら止まる。その後に本人がやめても、既存のアバターは消えない", x.Error == "新しい ID が途中で変わった" && x.Sent == null && !Deleted.Contains(Old), x);
        x = One(true, 6, true, building: p => p.blueprintId = Old); Ok("書き出しの間に既存の ID へ変わったら、送信の前に止まり、既存のアバターへ送らない・消さない", x.Error == "新しい ID が途中で変わった" && x.Sent == null && !Deleted.Contains(Old), x);
        x = One(true, 6, true, buildFails: true, building: p => p.blueprintId = Old); Ok("書き出しの間に既存の ID へ変わり、書き出しも失敗しても、既存のアバターは消えない", x.Error == "書き出せない" && x.Sent == null && !Deleted.Contains(Old), x);
        x = One(true, 6, true, buildFails: true, building: p => p.blueprintId = Old, late: 4.95); Ok("失敗の直前に変わっても、既存のアバターは消えない", x.Error == "書き出せない" && x.Sent == null && !Deleted.Contains(Old), x);
        x = One(true, 30, true, give: Old); Ok("予約が既存の ID だったら止まる", x.Error == "新しい ID ではない" && x.Named.Count == 0, x);
        x = One(true, 30, true, give: "../x"); Ok("予約の形が違えば止まる", x.Error == "新しい ID ではない" && x.Named.Count == 0, x);
        x = One(true, 30, true, give: null); Ok("VRChat が予約を断ったら、何も送らず、そうと分かる", Ending.Refused(x.What, x.Named.Count > 0) && x.Sent == null && Deleted.Count == 0 && Window == null, x);
        x = One(true, 30, true, start: Old); Ok("始める前に ID があれば、予約も作らない", x.Error == "送る前の場面に ID がある" && Made.Count == 0, x);
        x = One(true, 30, true, open: 100); Ok("SDK の画面の用意が終わらなければ、予約も作らない", x.Error == "SDK の画面の用意が終わらない" && Made.Count == 0, x);
        try { new AvatarIdGuard(new El(), () => "", v => { }, new string[0]); Ok("止める所が無ければ送らない", false); } catch (Exception e) { Ok("止める所が無ければ送らない", e.Message == "SDK の画面を止める所が見つからない"); }

        var t = Two(); Ok("同じ画面で2体続けて送る: 2体とも、自分の予約した ID へ送る", t.All(r => r.Error == null) && Uploaded.SequenceEqual(new[] { New, Next }) && Deleted.Count == 0 && t[1].Named.SequenceEqual(new[] { Next }), t[1]);
        t = Two(second: false); Ok("2体目をやめても、消えるのは2体目の予約だけ", t[0].Error == null && Ending.Cancelled(t[1].What, t[1].Agreed) && Uploaded.SequenceEqual(new[] { New }) && Deleted.SequenceEqual(new[] { Next }), t[1]);
        t = Two(first: false); Ok("1体目をやめた後も、2体目は送れる", Ending.Cancelled(t[0].What, t[0].Agreed) && t[1].Error == null && Uploaded.SequenceEqual(new[] { Next }) && Deleted.SequenceEqual(new[] { New }), t[1]);
        t = Two(secondFails: true); Ok("2体目の書き出しに失敗しても、消えるのは2体目の予約だけ", t[1].Error == "書き出せない" && Uploaded.SequenceEqual(new[] { New }) && Deleted.SequenceEqual(new[] { Next }), t[1]);
        t = Two(second: false, during: p => p.blueprintId = New); Ok("2体目の窓の間に、1体目の ID へ変わったら止まる。1体目は消えない", t[1].Error == "新しい ID が途中で変わった" && Uploaded.SequenceEqual(new[] { New }) && !Deleted.Contains(New), t[1]);
        t = Two(give: New); Ok("2体目の予約が、1体目の ID だったら止まる", t[1].Error == "新しい ID ではない" && Uploaded.SequenceEqual(new[] { New }), t[1]);
        Order(); List(); Read(); Console.WriteLine(failed ? "FAILED" : "all ok"); return failed ? 1 : 0;
    }
}
