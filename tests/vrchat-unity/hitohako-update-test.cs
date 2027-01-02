// UpdateGuard・UpdateRules（BOXP-1489）と、続けて更新する順番 UpdateLine（BOXP-1493）の試験。期待値は vault の Projects/hitohako-3d/vrchat-update-spec.md から決めた。
// SDK の予約・同意の窓・削除・ID を消す所は本物のコード。代役は、VRChat（中身・削除・作成を記録する）・画面の部品・書き出し・送信の中身・SessionState。時間は進めない（待ちは全部すぐ終わる）。
using System; using System.Collections.Generic; using System.Linq; using System.Threading; using System.Threading.Tasks;

public class El { public void SetEnabled(bool b) { } public bool PopupEnabled; public El rootVisualElement; public El Q(string s) { return this; } }
public class PipelineManager { public string blueprintId = ""; }
public class GameObject { public PipelineManager Pm; public bool TryGetComponent<X>(out PipelineManager p) { p = Pm; return true; } }
public interface IVRCContent { string ID { get; } }
public struct VRCAvatar : IVRCContent { public string ID { get; set; } }
public class PerPlatformOverrides { public class Option { } }
public static class VRC_EditorTools { public static bool DryRunState; }
public static class VRC_SdkBuilder { public enum BuildType { Publish } public static BuildType ActiveBuildType; }
public static class Undo { public static void RecordObject(object o, string s) { } }
public static class Core { public static class Logger { public static void Log(string s) { } public static void LogError(string s) { } public static void LogException(Exception e) { } } }
public class UploadException : Exception { public UploadException(string m) : base(m) { } }
public class BuilderException : Exception { public BuilderException(string m) : base(m) { } }
public class OwnershipException : Exception { public OwnershipException(string m) : base(m) { } }
public class ApiErrorException : Exception { public string ErrorMessage; }
public enum SdkBuildState { Idle, Building } public enum SdkUploadState { Idle, Uploading }
public struct VRCAgreementCheckRequest { public string AgreementCode, ContentId; public int Version; }
public struct VRCAgreement { public string AgreementCode, AgreementFulltext, ContentId; public int Version; public bool Agreed; }
public static class SessionState { public static Dictionary<string, string> D = new Dictionary<string, string>(); public static string GetString(string k, string d) { return D.TryGetValue(k, out var v) ? v : d; } public static void SetString(string k, string v) { D[k] = v; } }
public static class VRCSdkControlPanel { public static El window = new El { rootVisualElement = new El() }; }
public static class EditorUtility { public static bool DisplayDialog(string a, string b, string c, string d) { throw new Exception("画面の外の窓"); } }
public class Modal { public event EventHandler OnCancel; public static Modal CreateAndShow(string t, string x, Action ok, string b, El e) { var m = new Modal(); W.Windows++; W.Open = true; W.Later = () => { W.During?.Invoke(); W.Open = false; if (W.Yes) ok(); else m.OnCancel?.Invoke(m, EventArgs.Empty); }; return m; } }
public static class VRCApi
{
    public static Task<VRCAvatar> CreateAvatarRecord(VRCAvatar a, Action<string, float> p, CancellationToken c) { a.ID = "avtr_" + Guid.NewGuid(); W.Created++; W.Server[a.ID] = new UpdateRemote { exists = true, pending = true, id = a.ID, name = "", author = W.Me, release = "private", updated = "u", file = "" }; return Task.FromResult(a); }
    public static Task DeleteAvatar(string id) { W.Deleted.Add(id); W.Server.Remove(id); return Task.CompletedTask; }
    public static Task<VRCAgreement> CheckContentUploadConsent(VRCAgreementCheckRequest r) { return Task.FromResult(new VRCAgreement { Agreed = W.Consent.Contains(r.ContentId) }); }
    public static Task<VRCAgreement> ContentUploadConsent(VRCAgreement a) { W.Consent.Add(a.ContentId); return Task.FromResult(a); }
}
public enum Up { Fine, BuildFails, Refused, InfoOnly, LostReply, TooLarge } // 書き出しの失敗・送る前に断られる・名前だけ届く・中身は届いたが返事が無い・書き出せたが、送り始める前に断られる
public partial class AvatarBuilder
{
    El _infoFoldout = new El(), _saveChangesButton = new El(), _discardChangesButton = new El(), _buildAndTestButton = new El(), _buildAndUploadButton = new El(), _thumbnail = new El(), _avatarSelector = new El(), _primaryStyleField, _secondaryStyleField, _visualRoot;
    GameObject _selectedAvatar; string _lastBlueprintId = ""; CancellationTokenSource _avatarUploadCancellationTokenSource; CancellationToken _avatarUploadCancellationToken; SdkBuildState _buildState; SdkUploadState _uploadState; VRCAvatar _avatarData; bool IsNewAvatar;
    public event EventHandler<object> OnSdkBuildStart; public event EventHandler OnSdkUploadStart, OnSdkError, OnFinish, OnBuildFinish; public event EventHandler<string> OnSdkUploadSuccess, OnSdkBuildSuccess; public event EventHandler<(string, float)> OnSdkUploadProgress; public Up How;
    public AvatarBuilder(GameObject g) { _selectedAvatar = g; } public void Clear() { ClearAvatarData(_selectedAvatar.Pm); } public bool Ui { set { UiEnabled = value; } }
    void HandleAvatarSwitch(El e) { }
    Task<Exception> Err(Exception e) { OnSdkError?.Invoke(this, EventArgs.Empty); OnFinish?.Invoke(this, EventArgs.Empty); return Task.FromResult(e); }
    Task<Exception> HandleUploadError(Exception e) { return Err(e); } Task<Exception> HandleBuildError(Exception e) { OnSdkError?.Invoke(this, EventArgs.Empty); OnBuildFinish?.Invoke(this, EventArgs.Empty); return Task.FromResult(e); } Task VerifyUploadPermissions() { return Task.CompletedTask; }
    async Task<string> Build(GameObject g, bool t, List<PerPlatformOverrides.Option> o) { OnSdkBuildStart?.Invoke(this, g); W.Building?.Invoke(); if (How == Up.BuildFails) throw await HandleBuildError(new BuilderException("書き出せない")); OnSdkBuildSuccess?.Invoke(this, "p"); OnBuildFinish?.Invoke(this, EventArgs.Empty); W.Between?.Invoke(); return "p"; } // SDK は、書き出せた時にも「終わり」と言う
    async Task Upload(GameObject g, VRCAvatar a, bool first, string b, string t, CancellationToken c) // SDK の Upload の順: 知らせ → ID の照合 → 名前など → 中身
    {
        if (How == Up.TooLarge) throw await HandleUploadError(new UploadException("大きすぎる")); OnSdkUploadStart?.Invoke(this, EventArgs.Empty); if (g.Pm.blueprintId != a.ID) throw await HandleUploadError(new UploadException("ID が合わない")); await CheckCopyrightAgreement(g.Pm, a);
        if (How == Up.Refused) throw await HandleUploadError(new UploadException("断られた")); var s = W.Server[a.ID]; s.updated += "+"; if (How == Up.InfoOnly) throw await HandleUploadError(new UploadException("途中で切れた"));
        W.Puts.Add(a.ID); s.version++; s.file += "+"; s.pending = false; if (How == Up.LostReply) throw await HandleUploadError(new UploadException("返事が無い")); OnSdkUploadSuccess?.Invoke(this, a.ID); OnFinish?.Invoke(this, EventArgs.Empty);
    }
}
class Marks : IUpdateMarks { public Dictionary<string, string> D = new Dictionary<string, string>(); public bool Broken; public bool Has(string n) { return D.ContainsKey(n); } public void Put(string n, string t) { if (Broken) throw new Exception("印を書けない"); D.Add(n, t); } }
static class W // 世界: VRChat・Unity の起動・道具の印
{
    public const string Me = "usr_me"; public static readonly string Goal = "avtr_" + Guid.NewGuid(), Other = "avtr_" + Guid.NewGuid();
    public static Dictionary<string, UpdateRemote> Server; public static HashSet<string> Consent; public static List<string> Deleted, Puts; public static int Windows, Created; public static bool Yes, Open; public static Action Later, During, Building, Between; public static string Wrong; public static Marks M; public static UpdatePlan P; public static UpdateGuard G; public static GameObject Go; public static AvatarBuilder B; public static UpdateRemote Was; public static Dictionary<string, string> Old; public static bool Same;
    static UpdateRemote Copy(UpdateRemote r) { return new UpdateRemote { exists = r.exists, pending = r.pending, id = r.id, name = r.name, author = r.author, release = r.release, updated = r.updated, file = r.file, sdk = r.file, print = r.print, version = r.version }; }
    public static UpdateRemote Now() { return Server.TryGetValue(Goal, out var r) ? Copy(r) : new UpdateRemote(); }
    public static Dictionary<string, string> List() { return Server.ToDictionary(p => p.Key, p => p.Key + "\t" + p.Value.version + "\t" + p.Value.updated + "\t" + p.Value.release + "\t" + p.Value.name); }
    public static UpdatePlan Plan(int n) { return new UpdatePlan { planId = "s-" + n + "-1", series = "s", set = "a", revision = n, id = Goal, folder = "Assets/H" + n, scene = "Assets/Scenes/H" + n + ".unity", checker = "H.C", state = "/s", name = "ひとはこ", names = new[] { "ひとはこ", "ひとはこ 新" } }; }
    public static void New()
    {
        Server = new Dictionary<string, UpdateRemote>(); foreach (var i in new[] { Goal, Other }) Server[i] = new UpdateRemote { exists = true, id = i, name = "ひとはこ", author = Me, release = "private", version = 2, updated = "u", file = "f" };
        Consent = new HashSet<string> { Goal }; Deleted = new List<string>(); Puts = new List<string>(); Windows = Created = 0; Yes = true; Open = false; Later = During = Building = Between = null; Wrong = null; Same = true; Restart(); Next(27);
    }
    public static void Restart() { Open = false; SessionState.D.Clear(); G = null; Go = new GameObject { Pm = new PipelineManager { blueprintId = Go?.Pm.blueprintId ?? "" } }; B = null; if (M != null && M.Has("sending") && !M.Has("result")) Attach(); } // 送信中のまま落ちた後は、道具が自分で見張りを付ける
    public static void Next(int n) { M = new Marks(); P = Plan(n); G = null; B = null; Go = new GameObject { Pm = new PipelineManager() }; }
    public static UpdateGuard Guard(UpdatePlan p, Marks m, PipelineManager pm, UpdateGuard before) { return new UpdateGuard(p, m, () => pm.blueprintId, v => pm.blueprintId = v, before, s => { }); }
    static void Attach()
    {
        var pm = Go.Pm; G = Guard(P, M, pm, null); B = new AvatarBuilder(Go); var g = G;
        Func<bool> on = () => ReferenceEquals(G, g); // 見張りを外したら、SDK の知らせも届かない
        B.OnSdkBuildStart += (s, o) => { if (on()) g.BuildStart(Same, Wrong); }; B.OnSdkBuildSuccess += (s, p) => { if (on()) g.Built(); }; B.OnBuildFinish += (s, e) => { if (on()) g.BuildFinish(); }; B.OnSdkUploadStart += (s, e) => { if (on()) g.UploadStart("控え\t9"); }; B.OnSdkError += (s, e) => { if (on()) g.Failed(); }; B.OnSdkUploadSuccess += (s, i) => { if (on()) g.Success(i); }; B.OnFinish += (s, e) => { if (on()) g.Finish(); };
    }
    public static string Prepare() { var why = UpdateRules.Before(M, G, Open); if (why != null) return why; G = null; B = null; why = UpdateRules.WrongTarget(P, Now(), Me, Go.Pm.blueprintId); if (why != null) return why; Go.Pm.blueprintId = Goal; Was = Now(); Old = List(); Attach(); return null; }
    public static string Press(Up how = Up.Fine)
    {
        if (G == null) return "用意していない"; B.How = how; Later = null; var t = B.BuildAndUpload(Go, new VRCAvatar { ID = Go.Pm.blueprintId }); for (var n = 0; Later != null && n < 5; n++) { var l = Later; Later = null; G?.Tick(); l(); } // 窓が出ている間は、見回りが何度も流れる
        if (!t.IsCompleted) return "終わらない"; G?.Tick(); return t.Exception?.InnerException.Message;
    }
    public static string Verify() { var no = UpdateRules.Reading(G, Open); if (no != null) return no; if (Was == null || M.Has("result")) return "済み"; var r = UpdateRules.Judge(P, Was, Now(), Old, List(), Me, M.Has("sending"), M.Has("success")); if (r.Verdict != "check") { M.Put("result", r.Verdict); G = null; } return r.Verdict; }
    public static void Set(string id) { Go.Pm.blueprintId = id; G?.Tick(); }
}
static class T
{
    static bool failed; static int count;
    static void Ok(string name, bool ok, string got = "") { count++; if (ok) Console.WriteLine("ok   " + name); else { failed = true; Console.WriteLine("FAIL " + name + " → " + got + " put=" + W.Puts.Count + " deleted=" + string.Join(",", W.Deleted) + " windows=" + W.Windows); } }
    static bool Safe() { return !W.Deleted.Contains(W.Goal) && !W.Deleted.Contains(W.Other) && W.Server.Count == 2 && W.Server.ContainsKey(W.Other) && W.Server[W.Other].version == 2 && W.Puts.All(i => i == W.Goal); }

    static void Examples()
    {
        W.New(); W.Prepare(); var e = W.Press(); Ok("1節: Unity を開いて初めての更新は、サーバーに同意があっても窓が1回", e == null && W.Windows == 1 && W.Puts.Count == 1 && W.Verify() == "ok" && Safe(), e);
        W.Next(28); W.Prepare(); e = W.Press(); Ok("1節: 閉じずに次の版を更新したら、窓は出ない", e == null && W.Windows == 1 && W.Puts.Count == 2 && W.Verify() == "ok" && Safe(), e);
        W.Restart(); W.Next(29); W.Prepare(); e = W.Press(); Ok("1節: 開き直したら、また1回出る", e == null && W.Windows == 2 && W.Puts.Count == 3, e);
        W.New(); W.Prepare(); W.Press(); e = W.Press(); Ok("決まり6: 同じ計画で2回押しても1回しか送らない", e == "この計画の分は、もう済んでいる" && W.Puts.Count == 1 && Safe(), e);
        W.New(); W.Prepare(); W.Yes = false; e = W.Press(); Ok("窓でやめたら送らない。更新先は残る", e != null && W.Puts.Count == 0 && W.Deleted.Count == 0 && W.Verify() == "unchanged", e);
        W.New(); W.Prepare(); W.Yes = false; W.Press(); W.Yes = true; e = W.Press(); Ok("やめた後に、同じ用意でもう一度押せる", e == null && W.Puts.Count == 1, e);
        W.New(); W.Prepare(); e = W.Press(Up.BuildFails); Ok("4節: 書き出しに失敗しても、更新先は消えない", e == "書き出せない" && W.Deleted.Count == 0 && W.Puts.Count == 0, e);
        W.New(); W.Prepare(); W.Press(Up.LostReply); W.Restart(); e = W.Press(); Ok("決まり7: 返事が無いまま落ちた後に押しても、送り直さない", e != null && W.Puts.Count == 1 && W.Prepare() != null && W.Verify() == "ok", e);
        W.New(); W.Prepare(); W.Press(Up.InfoOnly); var half = W.Verify(); Ok("決まり7: 名前だけ届いて止まったら、前のまま。その計画では、もう送れない", half == "unchanged" && W.Prepare() == "この計画の分は、もう済んでいる" && W.Press() != null && W.Puts.Count == 0 && Safe(), half); W.Next(28); W.Prepare(); e = W.Press(); Ok("（続き）新しい計画なら送れる", e == null && W.Puts.Count == 1 && W.Verify() == "ok" && Safe(), e);
        W.New(); W.Prepare(); W.Press(Up.Refused); Ok("送る前に断られたら、前のまま", W.Verify() == "unchanged" && Safe(), "");
        W.New(); W.Prepare(); W.Same = false; e = W.Press(); Ok("用意と違うアバターなら、書き出しの前に止まる", e == "用意した物と違うアバターを送ろうとしている" && W.Puts.Count == 0 && Safe(), e);
        W.New(); W.Prepare(); W.M.Broken = true; e = W.Press(); Ok("決まり6: 印を書けなければ送らない", e == "印を書けない" && W.Puts.Count == 0, e);
        W.New(); W.Prepare(); W.B.Clear(); W.G.Tick(); e = W.Press(); Ok("4節: SDK の画面が ID を消した後に押しても、送らず、増えず、消えるのは予約だけ", e != null && W.Created == 1 && W.Puts.Count == 0 && Safe(), e);
        W.New(); W.Prepare(); W.B.Clear(); W.G.Tick(); W.Yes = false; W.During = () => W.Set(W.Goal); e = W.Press(); Ok("4節: 窓の間に更新先の ID へ戻り、本人がやめても、更新先は消えない", e != null && W.Puts.Count == 0 && Safe(), e);
        W.New(); W.Prepare(); W.B.Clear(); W.G.Tick(); W.During = () => W.Go.Pm.blueprintId = W.Goal; e = W.Press(Up.BuildFails); Ok("4節: 窓の間に戻り、見張りの次の見回りより前に進んでも、更新先は消えない", e != null && W.Puts.Count == 0 && !W.Deleted.Contains(W.Goal), e);
        W.New(); W.Prepare(); W.B.Clear(); W.G.Tick(); W.Yes = false; W.During = () => W.Go.Pm.blueprintId = W.Goal; e = W.Press(); Ok("4節: 窓の間に戻り、見回りより前に本人がやめても、更新先は消えない", e != null && W.Puts.Count == 0 && Safe(), e);
        W.New(); W.Prepare(); W.Building = () => W.Set(W.Other); e = W.Press(); Ok("書き出しの間に別の ID へ変わったら、送る前に止まる", e == "場面の ID が更新先と違う" && W.Puts.Count == 0 && Safe(), e);
        W.New(); W.Prepare(); string no = null; var g = W.G; W.Building = () => no = W.Prepare(); e = W.Press(); Ok("決まり10: 書き出しの間に用意を選んでも、断って見張りを続ける", no != null && ReferenceEquals(W.G, g) && e == null && W.Puts.Count == 1 && W.Verify() == "ok", no);
        W.New(); W.Prepare(); no = null; g = W.G; W.During = () => no = W.Prepare(); e = W.Press(); Ok("決まり10: 窓の間に用意を選んでも、断って見張りを続ける", no != null && ReferenceEquals(W.G, g) && e == null && W.Puts.Count == 1, no);
        W.New(); W.Prepare(); g = W.G; Ok("決まり10: 送る前なら見張りをやめられる", !g.Keep); W.Press(Up.LostReply); no = W.Prepare(); e = W.Press(); Ok("決まり10: 返事が無いまま用意を選んでも、見張りは外れず、送り直さない", no != null && g.Keep && ReferenceEquals(W.G, g) && e != null && W.Puts.Count == 1, no); W.Verify(); Ok("決まり10: 結果が決まれば、やめられる", !g.Keep);
        W.New(); W.Prepare(); no = null; g = W.G; W.During = () => no = W.Verify(); e = W.Press(); Ok("決まり10: 窓の間に結果を確かめても、決めずに見張りを続ける", no != "unchanged" && !W.M.Has("result") && ReferenceEquals(W.G, g) && e == null && W.M.Has("sending") && W.Puts.Count == 1 && W.Verify() == "ok", no);
        W.New(); W.Prepare(); no = null; g = W.G; W.Building = () => no = W.Verify(); e = W.Press(); Ok("決まり10: 書き出しの間に結果を確かめても、決めずに見張りを続ける", no != "unchanged" && ReferenceEquals(W.G, g) && e == null && W.Puts.Count == 1 && W.Verify() == "ok", no);
        W.New(); W.Prepare(); W.Wrong = "名前が違う"; g = W.G; e = W.Press(); var held = !g.Busy && g.Stopped == "名前が違う" && g.Ends == 0; W.Wrong = null; no = W.Press(); Ok("8節: 送る内容が違えば、書き出しの前に止まり、理由が残る。直せば送れる", e == "名前が違う" && held && no == null && g.Stopped == null && W.Puts.Count == 1 && Safe(), e + no);
        W.New(); W.Prepare(); g = W.G; string twice = null; W.Building = () => { try { g.BuildStart(true); } catch (Exception x) { twice = x.Message; } }; e = W.Press(); Ok("8節 決まり3: 書き出しの途中にもう1つ始まったら断る。前の分はそのまま進む", twice != null && g.Stopped == null && e == null && W.Puts.Count == 1 && W.Verify() == "ok", twice + e);
        W.New(); W.Prepare(); g = W.G; var mid = false; W.Between = () => mid = g.Busy && g.Ends == 0; e = W.Press(); Ok("書き出せた時の「終わり」は、まだ途中と数える。送り終わって1回と数える", mid && !g.Busy && g.Ends == 1 && e == null, e);
        W.New(); W.Prepare(); g = W.G; e = W.Press(Up.TooLarge); held = !g.Busy && g.Ends == 1 && !W.M.Has("sending"); no = W.Press(); Ok("書き出せたが送り始める前に断られた: まだ送っていない。もう一度押せる", e == "大きすぎる" && held && no == null && W.Puts.Count == 1, e + no);
        W.New(); W.Prepare(); g = W.G; g.BuildStart(true); g.Built(); g.BuildFinish(); string tardy = null; try { g.UploadStart("控え\t9", "場面が直されている"); } catch (Exception x) { tardy = x.Message; } Ok("8節 決まり19: 送ってはいけない物のまま、送り始める所まで来た: 断る。印も書かない。理由が残る", tardy == "場面が直されている" && g.Stopped == tardy && !g.Busy && !W.M.Has("sending")); g.BuildStart(true); g.Built(); g.BuildFinish(); g.UploadStart("控え\t9"); Ok("（続き）用意し直せば送れる", g.Busy && g.Stopped == null && W.M.Has("sending"));
        W.New(); W.Prepare(); g = W.G; g.BuildStart(true); g.Built(); g.Failed("x"); g.BuildFinish(); Ok("書き出せた後に失敗と知らされ、書き出しの「終わり」だけが来た: 途中のままにしない", !g.Busy && g.Ends == 1);
        W.New(); W.Prepare(); g = W.G; W.Yes = false; W.Press(); W.Yes = true; var ends = g.Ends; W.Press(Up.BuildFails); Ok("窓でやめた時と、書き出しの失敗は、1回ずつ「終わり」と数える", ends == 1 && g.Ends == 2 && !g.Busy && g.Stopped == null);
        W.New(); W.Prepare(); W.Press(); Ok("8節 決まり6: 書き出した物の控えを「送信中」の印に残す", W.M.D["sending"].Split('\t').Skip(1).SequenceEqual(new[] { "控え", "9" }), W.M.D["sending"]);
        W.New(); W.Prepare(); W.M.Broken = true; g = W.G; W.Press(); Ok("印を書けなかった後は、途中と数えない", !g.Busy && g.Stopped == "印を書けない");
        W.New(); W.Prepare(); W.G.BuildStart(true); var near = W.Guard(W.P, W.M, W.Go.Pm, W.G); var far = W.Guard(W.Plan(28), new Marks(), W.Go.Pm, W.G); Ok("見張りを付け直しても、同じ計画なら途中のまま。別の計画には持ち越さない", near.Busy && !far.Busy); near.Built(); near = W.Guard(W.P, W.M, W.Go.Pm, near); near.BuildFinish(); Ok("書き出せた後に付け直しても、途中のまま", near.Busy);
        W.New(); W.Prepare(); g = W.G; var lost = g.Lost; W.Set(""); Ok("場面の ID が外れた事が分かる。戻っても、使えないまま", !lost && g.Lost); W.Set(W.Goal); Ok("（続き）戻っても、使えないまま", g.Lost && W.Go.Pm.blueprintId != W.Goal);
        Ok("画面の用意が済んだかを読める", !UpdateGuard.Live(new AvatarBuilder(W.Go)) && UpdateGuard.Live(new AvatarBuilder(W.Go) { Ui = true }));
        // 見張りが無い時に、同じ事で本当に消えるか（この試験が危険を再現できている事の確かめ）
        W.New(); W.Go.Pm.blueprintId = ""; W.B = new AvatarBuilder(W.Go) { How = Up.BuildFails }; W.During = () => W.Go.Pm.blueprintId = W.Goal; var t = W.B.BuildAndUpload(W.Go, new VRCAvatar()); W.Later(); Ok("（対照）見張りが無いと、更新先が消える", t.IsFaulted && W.Deleted.Contains(W.Goal));
    }
    static void Told() // 送信の終わりを、SDK が知らせたか（決まり7。知らせた時だけ、90秒で決めてよい）
    {
        W.New(); W.Prepare(); Ok("終わりの知らせ: 送る前は無い", !W.G.Told); W.Yes = false; W.Press(); Ok("終わりの知らせ: 窓でやめても無い（送っていない）", !W.G.Told); W.Yes = true; W.Press(Up.LostReply); Ok("終わりの知らせ: 送信が失敗と終わったら、有る", W.G.Told); var near = W.Guard(W.P, W.M, W.Go.Pm, W.G); Ok("終わりの知らせ: 見張りを付け直しても、有るまま", near.Told);
        W.Restart(); var e = W.Press(); W.G.BuildFinish(); W.G.Finish(); Ok("終わりの知らせ: 落ちた後に開き直したら無い。押して断られた時の「終わり」は、送信の終わりと数えない", e != null && !W.G.Told && W.Puts.Count == 1, e);
        var at = new DateTime(2026, 12, 31, 1, 0, 0, DateTimeKind.Utc); Ok("送り始めた時: 印の時刻", UpdateRules.Since(at.AddMinutes(-7).ToString("o") + "\t控え\t9", at) == at.AddMinutes(-7) && UpdateRules.Since(at.AddMinutes(-7).ToString("o"), at) == at.AddMinutes(-7));
        foreach (var bad in new[] { null, "", "x\t控え", at.AddMinutes(5).ToString("o") }) Ok("送り始めた時: 読めない・先の時刻なら、いま送り始めたと見る（" + bad + "）", UpdateRules.Since(bad, at) == at);
    }
    static void Files() // 本物のファイルで
    {
        W.New(); var d = System.IO.Path.Combine(System.IO.Path.GetTempPath(), "hu-" + Guid.NewGuid()); var m = new FileMarks(d); var line = UpdateRules.Line(W.P, "ひとはこ", new UpdateResult("ok", "文")); Ok("結果の1行: 判定・計画・ID・読んだ名前・文", line == "ok\ts-27-1\t" + W.Goal + "\tひとはこ\t文", line);
        m.Put("result", line); m.Restore(); var f = System.IO.Path.Combine(d, "result.txt"); var a = System.IO.File.ReadAllText(f); System.IO.File.Delete(f); new FileMarks(d).Restore(); Ok("決まり12: 結果のファイルが無くなっても、同じ物を作り直す", a == line + "\n" && System.IO.File.ReadAllText(f) == a, a);
        var twice = false; try { m.Put("result", "x"); } catch (Exception) { twice = true; } Ok("印は上書きできない", twice && m.Read("result") == line);
        System.IO.File.WriteAllText(System.IO.Path.Combine(d, "sending.tmp"), "途中"); Ok("書きかけは印と数えない", !m.Has("sending")); m.Put("sending", "y"); Ok("書きかけが残っていても印を書ける", m.Read("sending") == "y"); System.IO.Directory.Delete(d, true);
    }
    static void Tables()
    {
        W.New(); var p = W.P; Func<Action<UpdateRemote>, string, string> target = (f, scene) => { var r = W.Now(); f(r); return UpdateRules.WrongTarget(p, r, W.Me, scene); };
        Ok("更新先: 合っていれば進む（場面の ID は空でも、同じでも）", target(r => { }, "") == null && target(r => { }, W.Goal) == null);
        foreach (var c in new (string, Action<UpdateRemote>)[] { ("無い", r => r.exists = false), ("別の ID", r => r.id = W.Other), ("作者が違う", r => r.author = "usr_x"), ("公開", r => r.release = "public"), ("予約中", r => r.pending = true), ("SDK が別のファイルを選ぶ", r => r.sdk = "f0"), ("SDK がファイルを読めない", r => r.sdk = "読めない"), ("名前が違う", r => r.name = "体操服"), ("用意の前から、許した新しい名前", r => r.name = "ひとはこ 新"), ("ファイルが読めない", r => r.file = "") }) Ok("更新先: " + c.Item1 + "なら止まる", target(c.Item2, "") != null);
        Ok("更新先: 場面に別の ID があれば止まる", target(r => { }, W.Other) != null); Ok("更新先: ログインしている人が分からなければ止まる", UpdateRules.WrongTarget(p, W.Now(), "", "") != null);
        Ok("一式: 札が合えば進む", UpdateRules.WrongKit(p, new UpdateLabel { series = "s", set = "a", revision = 27 }) == null);
        foreach (var l in new[] { null, new UpdateLabel { series = "x", set = "a", revision = 27 }, new UpdateLabel { series = "s", set = "b", revision = 27 }, new UpdateLabel { series = "s", set = "a", revision = 26 } }) Ok("一式: 札が違えば止まる", UpdateRules.WrongKit(p, l) != null);
        Ok("計画: 読める", UpdateRules.BadPlan(p) == null); foreach (var f in new Action<UpdatePlan>[] { q => q.id = "avtr_1", q => q.planId = "../x", q => q.folder = "Assets", q => q.scene = "Assets/../x.unity", q => q.names = new string[0], q => q.state = "", q => q.state = "s", q => q.name = "", q => q.name = "体操服", q => q.revision = 0, q => q.set = "" }) { var q = W.Plan(27); f(q); Ok("計画: 欠けや変な値なら止まる", UpdateRules.BadPlan(q) != null); }
        Func<Action<UpdateRemote>, Action<Dictionary<string, string>>, bool, bool, string> judge = (f, g, sending, success) => { var was = W.Now(); var now = W.Now(); f(now); var l = W.List(); g(l); return UpdateRules.Judge(p, was, now, W.List(), l, W.Me, sending, success).Verdict; }; Action<UpdateRemote> put = r => { r.file = "f2"; r.version = 3; r.updated = "u2"; }; Action<Dictionary<string, string>> same = l => { };
        Ok("判定: 中身が新しく、ほかが同じなら ok", judge(put, same, true, true) == "ok" && judge(put, same, true, false) == "ok"); Ok("判定: 新しい名前にしても ok", judge(r => { put(r); r.name = "ひとはこ 新"; }, same, true, true) == "ok"); Ok("判定: 全部同じなら前のまま", judge(r => { }, same, true, false) == "unchanged" && judge(r => { }, same, false, false) == "unchanged");
        Ok("判定: 成功と言ったのに同じなら要確認", judge(r => { }, same, true, true) == "check"); Ok("判定: 送っていないのに変わっていたら要確認", judge(put, same, false, false) == "check");
        foreach (var (what, info) in new (string, Action<UpdateRemote>)[] { ("名前", r => r.name = "ひとはこ 新"), ("時刻", r => r.updated = "u2"), ("版", r => r.version = 3), ("名前と時刻と版", r => { r.name = "ひとはこ 新"; r.updated = "u2"; r.version = 3; }) })
            Ok("決まり7: 中身は前のままで、" + what + "だけが変わった。この道具が送っていて、SDK が成功と言っていなければ、前のまま。送っていない・成功と言ったなら、要確認", judge(info, same, true, false) == "unchanged" && judge(info, same, false, false) == "check" && judge(info, same, true, true) == "check" && judge(info, same, false, true) == "check", judge(info, same, true, false));
        Ok("決まり7: その時も、許していない名前・公開・ほかのアバターの変化・増えた物があれば、要確認", judge(r => r.name = "体操服", same, true, false) == "check" && judge(r => { r.updated = "u2"; r.release = "public"; }, same, true, false) == "check" && judge(r => r.updated = "u2", l => l[W.Other] = "x", true, false) == "check" && judge(r => r.updated = "u2", l => l["avtr_new"] = "x", true, false) == "check");
        { var now = W.Now(); now.name = "ひとはこ 新"; now.version = 3; var r = UpdateRules.Judge(p, W.Now(), now, W.List(), W.List(), W.Me, true, false); Ok("決まり7: 結果の文に、いまの名前を書く。全部が同じ時の文は、今までどおり", r.Text.StartsWith("名前か表紙などの情報だけが変わり、中身は前のまま。いまの名前は「ひとはこ 新」。" + W.Goal + " 版 2→3") && UpdateRules.Judge(p, W.Now(), W.Now(), W.List(), W.List(), W.Me, true, false).Text.StartsWith(W.Goal + " 版 2→2"), r.Text); }
        foreach (var f in new Action<UpdateRemote>[] { r => r.exists = false, r => r.author = "usr_x", r => r.release = "public", r => r.pending = true, r => r.name = "体操服", r => r.file = "" }) Ok("判定: 更新先がおかしければ要確認", judge(r => { put(r); f(r); }, same, true, true) == "check");
        const string F = "https://x/file/file_00000000-0000-0000-0000-00000000000"; Func<string, string, string, UpdateResult> print = (built, there, file) => { var was = W.Now(); was.file = F + "1/1/file"; var now = W.Now(); put(now); now.file = F + file; now.print = there; return UpdateRules.Judge(p, was, now, W.List(), W.List(), W.Me, true, true, built); };
        Ok("8節 決まり6: 届いた物の md5 が、書き出した物と同じなら ok", print("m", "m", "1/2/file").Verdict == "ok" && print("m", "m", "1/2/file").Text.EndsWith("ファイル 1→2、ほかの 1体のうち変わった物 0、増えた物 0、中身は書き出した物と同じ"), print("m", "m", "1/2/file").Text); Ok("8節 決まり6: md5 が違えば要確認", print("m", "n", "1/2/file").Verdict == "check"); Ok("8節 決まり6: 記録に md5 が無ければ、新しい事だけで決めて、そう書く", new[] { print("m", "", "1/2/file"), print("m", null, "1/2/file"), print(null, "n", "1/2/file"), print("", "n", "1/2/file") }.All(r => r.Verdict == "ok" && r.Text.EndsWith("比べられなかった"))); Ok("別のファイルになった時は、番号の横にそう書く", print("m", "m", "2/1/file").Text.Contains("ファイル 1→1（別のファイル）"), print("m", "m", "2/1/file").Text);
        Func<string, string[], string> others = (row, line) => { var l = W.List(); if (row == null) l.Remove(W.Other); else l[W.Other] = W.Other + "\t" + row; var now = W.Now(); put(now); return UpdateRules.Judge(p, W.Now(), now, W.List(), l, W.Me, true, true, null, line).Verdict; }; var mine = new[] { W.Goal, W.Other };
        Ok("8節 決まり8: この回に更新する物は、版と更新の時刻が動いてもよい", others("3\tu2\tprivate\tひとはこ", mine) == "ok"); Ok("8節 決まり8: この回の物でなければ、版か時刻だけでも要確認", others("3\tu\tprivate\tひとはこ", new[] { W.Goal }) == "check" && others("2\tu2\tprivate\tひとはこ", null) == "check"); Ok("8節 決まり8: この回の物でも、名前・公開・消えたのは要確認", new[] { "3\tu2\tprivate\t別の名前", "3\tu2\tpublic\tひとはこ", null }.All(r => others(r, mine) == "check"));
        Ok("判定: 増えた・消えた・変わったアバターがあれば要確認", judge(put, l => l["avtr_new"] = "x", true, true) == "check" && judge(put, l => l.Remove(W.Other), true, true) == "check" && judge(put, l => l[W.Other] = "x", true, true) == "check");
    }
    static void Lines() // 8節: 何体かを続けて
    {
        Func<UpdateLine.Seen, UpdateLine.Step> next = UpdateLine.Next; const UpdateLine.Step Wait = UpdateLine.Step.Wait, Sent = UpdateLine.Step.Sent, Again = UpdateLine.Step.Again, Retry = UpdateLine.Step.Retry, Later = UpdateLine.Step.Later, Stuck = UpdateLine.Step.Stuck;
        foreach (var c in new (string, UpdateLine.Seen, UpdateLine.Step)[] {
            ("何も起きていない: 待つ", new UpdateLine.Seen(), Wait), ("本人が何時間も押さない: 待つ", new UpdateLine.Seen { Idle = 0, Long = 0 }, Wait), ("権利の確認の窓が出ている: 何時間でも待つ", new UpdateLine.Seen { Asking = true, Pressed = true }, Wait), ("窓の間に「あとにする」: 窓が閉じるまで待つ", new UpdateLine.Seen { Asking = true, Pressed = true, Quit = true }, Wait),
            ("書き出しか送信の途中: 待つ", new UpdateLine.Seen { Busy = true, Pressed = true, Sending = true, Long = 1800 }, Wait), ("途中に「あとにする」: 終わるまで待つ", new UpdateLine.Seen { Busy = true, Pressed = true, Quit = true, Panel = false }, Wait), ("途中のまま30分を過ぎた: 止める", new UpdateLine.Seen { Busy = true, Pressed = true, Sending = true, Long = 1801 }, Stuck),
            ("送って終わった: 読みに行く", new UpdateLine.Seen { Sending = true, Ended = true, Pressed = true }, Sent), ("送って終わった後に「あとにする」: 先に読む", new UpdateLine.Seen { Sending = true, Ended = true, Pressed = true, Quit = true }, Sent), ("押す前に「あとにする」: 終える", new UpdateLine.Seen { Quit = true }, Later), ("SDK の窓が閉じられた: 終える", new UpdateLine.Seen { Panel = false }, Later),
            ("窓を閉じた・書き出しの失敗: もう一度", new UpdateLine.Seen { Pressed = true, Ended = true }, Again), ("道具が止めた: 用意し直す", new UpdateLine.Seen { Pressed = true, Stopped = "名前が違う" }, Retry), ("押す前に場面が直された: 用意し直す", new UpdateLine.Seen { Spoiled = "直されている" }, Retry), ("押した直後に、場面が直されたと分かった: 窓が出るまでの間は、待つ", new UpdateLine.Seen { Pressed = true, Spoiled = "直されている", Idle = 2 }, Wait), ("直された場面のまま窓を閉じた: 用意し直す", new UpdateLine.Seen { Pressed = true, Ended = true, Spoiled = "直されている" }, Retry),
            ("押した後、3分は待つ", new UpdateLine.Seen { Pressed = true, Idle = 180 }, Wait), ("押した後、3分を過ぎても何も起きない: 用意し直す", new UpdateLine.Seen { Pressed = true, Idle = 181 }, Retry), ("見張りが無くなった: 用意し直す", new UpdateLine.Seen { Watched = false }, Retry), ("道具が止めた後に「あとにする」: 終える", new UpdateLine.Seen { Pressed = true, Stopped = "x", Quit = true }, Later) }) Ok("本人の番: " + c.Item1, next(c.Item2) == c.Item3, next(c.Item2).ToString());
        W.New(); Func<int, UpdatePlan> plan = i => { var q = W.Plan(i); q.id = "avtr_" + Guid.NewGuid(); q.series = "s" + i; return q; }; Func<Action<UpdatePlan>, string> bad = f => { var l = new[] { plan(1), plan(2), plan(3) }; f(l[2]); return UpdateLine.Bad(l); };
        Ok("計画の並び: 6つとも別の物なら始める", UpdateLine.Bad(Enumerable.Range(1, 6).Select(plan).ToArray()) == null); var one = plan(1); foreach (var f in new Action<UpdatePlan>[] { q => q.planId = "s-1-1", q => q.series = "s1", q => q.folder = "Assets/H1", q => q.scene = "Assets/Scenes/H1.unity", q => q.state = "/t", q => q.id = "avtr_1" }) Ok("計画の並び: 重なり・置き場所の違い・欠けがあれば始めない", bad(f) != null); Ok("計画の並び: 同じ ID なら始めない", UpdateLine.Bad(new[] { one, new Func<UpdatePlan>(() => { var q = plan(2); q.id = one.id; return q; })() }) != null && UpdateLine.Bad(new UpdatePlan[0]) != null && UpdateLine.Bad(null) != null);
        // 順番。体ごとの出来事の並びを全部流す
        var steps = new[] { Sent, Again, Retry, Later, Stuck }; var verdicts = new[] { "ok", "unchanged", "check", "読めない", "用意できない" }; var n = 0; string wrong = null;
        for (var k = 0; k < Math.Pow(5, 7) && wrong == null; k++)
        {
            var bits = Enumerable.Range(0, 7).Select(i => k / (int)Math.Pow(5, i) % 5).ToArray(); var s = new Queue<UpdateLine.Step>(bits.Take(4).Select(i => steps[i])); var v = bits.Skip(4).Select(i => verdicts[i]).ToArray(); var log = new List<string>(); var prepared = -1; var sent = new List<int>(); n++;
            var end = UpdateLine.Run(new[] { "甲", "乙", "丙" }, i => { log.Add("用意" + i); prepared = i; if (v[i] == "用意できない") throw new Exception("だめ"); return Task.CompletedTask; }, i => { if (prepared != i) wrong = "用意していない体の番になった"; prepared = -1; if (sent.Count > 0 && v[sent.Last()] != "ok") wrong = "前の体が更新できたと読めないのに進んだ"; var x = s.Count > 0 ? s.Dequeue() : Sent; if (x == Sent) sent.Add(i); return Task.FromResult(x); }, i => { log.Add("読む" + i); if (v[i] == "読めない") throw new Exception("だめ"); return Task.FromResult(new UpdateResult(v[i], "文")); }, x => x).Result;
            var head = end.StartsWith("ok ") ? "ok" : end.StartsWith("later ") ? "later" : end.StartsWith("要確認 ") ? "要確認" : end.StartsWith("failed: ") ? "failed" : "?"; var done = sent.Count(i => v[i] == "ok"); if (!sent.SequenceEqual(Enumerable.Range(0, sent.Count))) wrong = "順番が違う";
            if (head == "ok" ? done != 3 : !end.Contains("更新した " + done + "体（" + string.Join("、", new[] { "甲", "乙", "丙" }.Take(done)) + "）、まだの " + (3 - done) + "体")) wrong = "終わりの文が違う: " + end; if (sent.Count > 0 && (v[sent.Last()] == "check" || v[sent.Last()] == "読めない") != (head == "要確認" && !end.Contains("30分")) && head != "failed" && head != "later" && head != "要確認") wrong = "要確認と言っていない: " + end; if (sent.Count > 0 && v[sent.Last()] == "unchanged" && !end.StartsWith("failed: 「")) wrong = "前のままを知らせていない: " + end; if (sent.Count > 0 && (v[sent.Last()] == "check" || v[sent.Last()] == "読めない") && head != "要確認") wrong = "要確認と言っていない: " + end; if (wrong != null) wrong += " / " + string.Join(",", bits);
        }
        Ok("続ける順番: 用意してから番にする・読めるまで次へ進まない・終わりの文が合う（" + n + "通り）", wrong == null, wrong); Func<UpdateLine.Step[], (string, int)> tries = s => { var q = new Queue<UpdateLine.Step>(s); var c = 0; return (UpdateLine.Run(new[] { "甲" }, i => { c++; return Task.CompletedTask; }, i => Task.FromResult(q.Dequeue()), i => Task.FromResult(new UpdateResult("ok", "")), x => x).Result, c); };
        var five = tries(Enumerable.Repeat(Retry, 9).ToArray()); Ok("用意し直しは、5回続いたら全部止める", five.Item1.StartsWith("failed: 「甲」の用意が、5回続けて使えなかった") && five.Item2 == 5, five.ToString()); five = tries(new[] { Retry, Retry, Retry, Retry, Again, Retry, Retry, Retry, Retry, Sent }); Ok("間に本人のやり直しが入れば、数え直す", five.Item1.StartsWith("ok ") && five.Item2 == 10, five.ToString()); five = tries(Enumerable.Repeat(Again, 30).Concat(new[] { Sent }).ToArray()); Ok("本人が何度やめても、止めない", five.Item1.StartsWith("ok "), five.ToString());
    }
    // 出来事の並びを全部流し、どの順でも守る事を確かめる
    static void Every(int depth, int part, int parts) // 最初の出来事で parts 個に分けた、part 番目の分
    {
        var acts = new (string, Action)[] { ("用意", () => W.Prepare()), ("押す", () => W.Press()), ("押して窓でやめる", () => { W.Yes = false; W.Press(); W.Yes = true; }), ("押して書き出し失敗", () => W.Press(Up.BuildFails)), ("押して断られる", () => W.Press(Up.Refused)), ("押して名前だけ届く", () => W.Press(Up.InfoOnly)), ("押して返事が無い", () => W.Press(Up.LostReply)), ("押して送り始める前に断られる", () => W.Press(Up.TooLarge)), ("ID が消える", () => W.Set("")), ("更新先の ID に戻る", () => W.Set(W.Goal)), ("窓の間に戻って失敗", () => { W.During = () => W.Go.Pm.blueprintId = W.Goal; W.Press(Up.BuildFails); W.During = null; }), ("窓の間に戻ってやめる", () => { W.During = () => W.Go.Pm.blueprintId = W.Goal; W.Yes = false; W.Press(); W.Yes = true; W.During = null; }), ("窓の間に結果を確かめる", () => { W.During = () => W.Verify(); W.Press(); W.During = null; }), ("Unity が落ちて開き直す", W.Restart), ("結果を確かめる", () => W.Verify()) };
        var n = 0; var sent = 0; var ix = new int[depth]; ix[0] = part; string bad = null;
        while (bad == null)
        {
            W.New(); W.Was = null; W.Prepare(); var unsure = false;
            foreach (var i in ix) { var before = W.Puts.Count; var windows = W.Windows; var asked = SessionState.D.Values.Any(v => v.Split(';').Contains(W.Goal)); unsure = W.M.Has("sending") && !W.M.Has("result"); acts[i].Item2(); if (!Safe() || W.Puts.Count > 1 || (W.Puts.Count > 0 && W.M.D.TryGetValue("result", out var said) && said == "unchanged") || (unsure && W.Puts.Count > before) || (asked && W.Puts.Count > before && W.Windows > windows)) { bad = string.Join(" → ", ix.Select(j => acts[j].Item1)); break; } }
            n++; if (W.Puts.Count == 1) sent++; var k = depth - 1; while (k >= 0 && (ix[k] += k == 0 ? parts : 1) >= acts.Length) ix[k--] = 0; if (k < 0) break;
        }
        Ok("どの順でも: 更新先とほかのアバターは消えない・増えない・1つの計画で1回まで・分からない間は送らない（長さ " + depth + "、" + n + "通り、うち送れた物 " + sent + "）", bad == null, bad); // 1つ以上送れたかは、全部の組を合わせて sh で見る（最初に断られた組は、その計画をもう使えないので 0 で正しい）
    }
    static int Main(string[] a) { var part = int.Parse(a[0]); if (part == 0) { Examples(); Tables(); Told(); Files(); Lines(); } Every(int.Parse(Environment.GetEnvironmentVariable("DEPTH") ?? "5"), part, int.Parse(a[1])); Console.WriteLine(failed ? "FAILED" : "all ok " + count + "件"); return failed ? 1 : 0; }
}
