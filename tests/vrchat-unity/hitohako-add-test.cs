// 新しいアバターを1体だけ足す道具の、通しの試験の代役と場面（BOXP-1530）。期待値は vault の Projects/hitohako-3d/vrchat-upload-spec.md の12節（番の流れ・印・読んだ結果・例）から決めた。流し方は hitohako-add-test.sh
// 1本の流れの上で、仮の時計を進めながら動かす。本人の役（World.Owner・World.Reader）は、案内が「番です」と出し、押す所が押せる時と、権利の確認の窓が出ている時だけ、決めた1手をする。
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Net; using System.Security.Cryptography; using System.Text; using System.Threading; using System.Threading.Tasks;
using UnityEditor; using UnityEditor.SceneManagement; using UnityEngine; using UnityEngine.UIElements; using VRC.Core; using VRC.SDK3A.Editor; using VRC.SDK3A.Editor.Elements; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api; using VRC.SDKBase.Editor.Elements;

// ---- VRChat の代役。頼みは、着いてから（半分の時間で）効き、残りの半分で返事が戻る。間で Unity が落ちると、効いたかどうかは分からない（World.Lands）
namespace VRC.SDKBase.Editor.Api
{
    public class RequestFailedException : Exception { }
    public class ApiErrorException : Exception { public HttpStatusCode StatusCode; public string ErrorMessage; public ApiErrorException(HttpStatusCode c, string m) : base(m) { StatusCode = c; ErrorMessage = m; } }
    public static class VRCApi
    {
        public const string AVATAR_FALLBACK_TAG = "fallback";
        static ApiErrorException No(string s, HttpStatusCode c = HttpStatusCode.InternalServerError) { return new ApiErrorException(c, s); }
        static async Task Ask(int ms, Action effect, CancellationToken c = default) { World.Flying = effect; await Clock.Delay(ms / 2, c); World.Flying = null; effect(); await Clock.Delay(ms / 2, c); }
        public static async Task<VRCAvatar> GetAvatar(string id, bool forceRefresh = false, CancellationToken cancellationToken = default)
        {
            var lost = !World.Server.TryGetValue(id ?? "", out var there) || World.Veiled(there); if (lost) World.Lost++; try { await Clock.Delay(lost ? World.Late : 300, cancellationToken); } finally { if (lost) World.Lost--; }
            if (World.Net("get")) throw No("通信"); if (World.Echo(id) is Remote e) return e.Sheet(); if (!World.Server.TryGetValue(id ?? "", out var a) || World.Veiled(a)) throw No("無い", HttpStatusCode.NotFound); return a.Sheet();
        }
        public static async Task<T> Get<T>(string url, Dictionary<string, string> q = null, bool forceRefresh = false, bool r = false, CancellationToken c = default)
        {
            await Clock.Delay(200); if (World.NoPrint) throw No("控えが読めない"); var a = World.Server.Values.Single(x => url == "file/" + x.FileId);
            return (T)(object)new VRCFile { ID = a.FileId, Versions = a.Files.Select((f, i) => new VRCFile.VersionEntry { Version = i, File = f == null ? null : new VRCFile.VersionEntry.FileDescriptor { MD5 = f } }).ToList() };
        }
        public static async Task<VRCAgreementCheckResponse> CheckContentUploadConsent(VRCAgreementCheckRequest r) { await Clock.Delay(World.Take("窓が遅い") ? World.Slow : 200); return new VRCAgreementCheckResponse { Agreed = true }; }
        public static async Task<VRCAgreement> ContentUploadConsent(VRCAgreement a) { World.Agreed++; await Clock.Delay(200); return a; }

        public static async Task<VRCAvatar> CreateAvatarRecord(VRCAvatar a, Action<string, float> p, CancellationToken c)
        {
            World.Tried++; if (World.Take("予約を断られる")) { await Clock.Delay(400); throw No("断られた", HttpStatusCode.Forbidden); }
            var r = new Remote { Id = World.Fresh(), Name = a.Name, About = string.IsNullOrEmpty(a.Description) ? a.Name : a.Description, Release = a.ReleaseStatus, Tags = (a.Tags ?? new List<string>()).ToList(), Pending = true, Version = 0, FileId = "", Files = new List<string> { null } }; // 説明が空なら、VRChat は名前を入れる（6着の時にそうなった）
            await Ask(World.Take("予約が遅い") ? World.Slow : 600, () => { World.Server[r.Id] = r; World.Reserved++; }); if (World.Take("予約の返事が無い")) { await Clock.Delay(30000); throw new TaskCanceledException(); } return r.Sheet();
        }
        public static async Task<VRCAvatar> CreateNewAvatar(string id, VRCAvatar a, string bundle, string picture, Action<string, float> p, CancellationToken c)
        {
            World.Puts++; if (!World.Mark("started")) World.Violate("「送り始めた」の印が無いのに、中身を送った"); if (World.Old.Contains(id)) World.Violate("前からのアバターへ送った " + id); var s = (await GetAvatar(id, true, c)); if (!s.PendingUpload) throw new UploadException("予約中でない"); var to = World.Server[id];
            await Clock.Delay(18000, c); if (World.Take("途中で切れる")) throw No("途中で切れた"); if (World.Take("返らない")) throw new TaskCanceledException(); if (World.Take("成功と言うが届かない")) return a; if (World.Take("送信中に落ちる")) await World.Fall();
            var bytes = File.ReadAllBytes(bundle); if (World.Take("違う物が届く")) bytes = new byte[] { 1 }; var cover = File.ReadAllText(picture); var open = World.Take("公開で届く"); var dark = World.Take("届いた後に落ちて、20分見えない"); var veil = World.Take("届くが1分見えない") ? 60 : World.Take("届くが3分見えない") ? 180 : World.Take("届くが20分見えない") || dark ? 1200 : 0;
            Action arrive = () => { to.Name = a.Name; to.About = string.IsNullOrEmpty(a.Description) ? a.Name : a.Description; to.Release = open ? "public" : a.ReleaseStatus; to.Tags = (a.Tags ?? new List<string>()).ToList(); to.Cover = cover; to.Bundle = Encoding.UTF8.GetString(bytes); to.FileId = "file_" + to.Id.Substring(5); to.Files.Add(World.Md5(bytes)); to.Pending = false; to.Version = 1; World.Last = Clock.Now; to.Until = World.Time + veil; };
            if (World.Take("遅れて届く")) { Clock.After(50, arrive); return a; } await Ask(2000, arrive, c);
            if (World.Take("前の体の版が動く")) World.Server[World.Ledger[1]].Touch(); if (World.Take("前の体の中身が変わる")) World.Moves(World.Ledger[2], r => { r.Files.Add("だれかの直し"); r.Touch(); }); if (World.Take("前の体が公開になる")) World.Moves(World.Ledger[3], r => r.Release = "public"); if (World.Take("ほかの体の名前が変わる")) World.Moves(World.Others[0], r => r.Name = "本人が変えた名前"); if (World.Take("ほかの体が増える")) World.Server[World.Extra] = new Remote { Id = World.Extra, Name = "ほかで作った体", FileId = "file_x" };
            if (World.Take("届いた後に4回つながらない")) World.Cut(4); if (World.Take("届いた後にずっとつながらない")) World.Cut(int.MaxValue); if (World.Take("返事が無い")) throw No("返事が無い"); if (World.Take("届いた後に落ちる") || dark) await World.Fall(); return to.Sheet();
        }
        public static async Task<VRCAvatar> DeleteAvatar(string id) // SDK だけが呼ぶ（道具は呼ばない）
        {
            if (World.Old.Contains(id ?? "")) World.Violate("前からのアバターを消した " + id); if (World.Take("消せない")) { await Clock.Delay(300); throw No("消せない"); } if (!World.Server.TryGetValue(id ?? "", out var r)) { await Clock.Delay(300); throw No("無い", HttpStatusCode.NotFound); } if (!r.Pending) World.Violate("送った後のアバターを消した " + id);
            await Ask(400, () => { if (World.Hides) r.Release = "hidden"; else World.Server.Remove(id); World.Stale[id] = Clock.Now + World.StaleFor; World.Ghosts[id] = r; }); return r.Sheet();
        }
        public static Task<VRCAvatar> UpdateAvatarInfo(string id, VRCAvatar a, CancellationToken c) { World.Violate("あるアバターの情報を書き換えた " + id); throw No("書き換えない"); }
        public static Task<VRCAvatar> UpdateAvatarImage(string id, VRCAvatar a, string path, Action<string, float> p, CancellationToken c) { World.Violate("あるアバターの表紙を書き換えた " + id); throw No("書き換えない"); }
        public static Task<VRCAvatar> UpdateAvatarBundle(string id, VRCAvatar a, string path, Action<string, float> p, CancellationToken c) { World.Violate("あるアバターの中身を書き換えた " + id); throw No("書き換えない"); }
    }
}

public class Remote // VRChat にある1体
{
    public string Id, Name, About, Author = World.Me, Release = "private", Cover = "前の表紙", FileId, Bundle, Variant; public int Version = 3; public DateTime Updated = new DateTime(2026, 12, 29, 0, 0, 0, DateTimeKind.Utc); public bool Pending; public List<string> Files = new List<string> { null, "old" }, Tags = new List<string>(); public double Until; // Until: VRChat の読み取りが遅れて、この時まで、ID で読んでも一覧でも「無い」と返る
    public void Touch() { Version++; Updated = Updated.AddMinutes(1); }
    public VRCAvatar Sheet()
    {
        var p = new List<VRCUnityPackage>(); if (FileId != "") p.Add(new VRCUnityPackage { Platform = "standalonewindows", UnityVersion = "2022.3.22f1", AssetUrl = "https://api.vrchat.cloud/api/1/file/" + FileId + "/" + (Files.Count - 1) + "/file" }); if (Variant != null) p.Add(new VRCUnityPackage { Platform = "standalonewindows", UnityVersion = "2022.3.22f1", Variant = Variant, AssetUrl = "x" });
        return new VRCAvatar { ID = Id, Name = Name, Description = About, Tags = Tags.ToList(), AuthorId = Author, ReleaseStatus = Release, ImageUrl = Pending ? "" : "i", ThumbnailImageUrl = Pending ? "" : "t", PendingUpload = Pending, Version = Version, UpdatedAt = Updated, UnityPackages = p };
    }
    public string Face { get { return string.Join("|", Id, Name, About, Author, Release, Cover, FileId, Files.Count, Pending, string.Join(",", Tags)); } } // 版と時刻のほかの、全部
}

// ---- 案内の窓の代役（絵は無い。進行役から見える所だけ同じ）
public class HitohakoAddGuide : UnityEngine.Object
{
    public enum Phase { Prepare, Yours, Pressed, Asking, Building, Sending, Reading, Over }
    public static HitohakoAddGuide Shown; public Phase P; public string Last, H, How, Name, Memo, Cover; public int Keep; public bool Later { get; set; }
    public static void CloseAll() { } public static HitohakoAddGuide Open(string name, string memo, string cover, int keep) { return Shown = new HitohakoAddGuide { Name = name, Memo = memo, Cover = File.ReadAllText(cover), Keep = keep }; }
    public void Now(Phase p) { P = p; } public void Hint(string s) { H = s; } public void End(string s) { How = s; P = Phase.Over; } public void Copy(string s) { World.Pictures++; }
}
namespace HitohakoKunren3 { public static class HitohakoChecker { public static int Check(GameObject g) { World.Checks++; File.WriteAllText(World.Folder + "/検査結果.txt", "" + World.Checks); if (World.Restless) File.AppendAllText(World.Mat, "x"); EditorSceneManager.Open.Scene.isDirty = true; return World.Bad; } } } // 本物と同じく、検査は場面に触る事がある
public static partial class HitohakoStage // 抜き出した本物に足す代役: 組み立ての段・画面・シェーダー
{
    static void TickBuild() { throw new Exception("組み立ての段は流さない"); } static void OpenPanel() { World.OpenPanel(); } static IVRCSdkAvatarBuilderApi Builder() { return VRCSdkControlPanel.window.B; } static void Warm() { } static bool Warmed(double waited) { return waited >= 1; }
}

public class Fallen : Exception { } // Unity か Pod が落ちた
public class Reloaded : Exception { } // Unity が台本を読み直した（本人が Play を押した時など）
static class World
{
    public const string Me = "usr_me", Title = "ひとはこ 訓練着 v3", Folder = "Assets/HitohakoKunren3", Mat = Folder + "/a.mat", At = "Assets/Scenes/HitohakoKunren3.unity", Plan = "hitohako-kunren-3-new", Color = "検査した色", Inspected = "HitohakoKunren3\n"; static readonly string Marks = Path.GetFullPath("s") + "/" + Plan;
    public static string Row; // 着の一覧（sets.tsv）の1行
    static string Guid_(int n) { return n.ToString("x8") + "-0000-4000-8000-000000000000"; } static string Avatar(int n) { return "avtr_" + Guid_(n); }
    static readonly string[] Seven = { "ひとはこ 第26版", "ひとはこ 変身後 v2", "ひとはこ 夏制服 v9", "ひとはこ 私服 v10", "ひとはこ 簡易フォーム v6", "ひとはこ 体操服 v5", "ひとはこ 水着 v4" };
    public static readonly string[] Ledger = Enumerable.Range(1, 7).Select(Avatar).ToArray(), Others = { Avatar(8), Avatar(9) }; public static readonly string Extra = Avatar(99); // 台帳の7体と、本人のほかの2体

    // ---- VRChat の側
    public static Dictionary<string, Remote> Server, Ghosts; public static Dictionary<string, double> Stale; public static HashSet<string> Old; static Dictionary<string, string> faces; public static Action Flying; public static bool Lands, PendingListed, Hides, NoPrint; public static double StaleFor, Last; public static int Lost, Late, Slow, Tried, Reserved, Puts, Agreed; static int down, made;
    public static string Fresh() { return Avatar(0x1000 + made++); } public static bool Net(string s) { if (down <= 0) return false; down--; return true; } public static void Cut(int n) { down = n; } public static string Account; // ログインしている人
    public static void Moves(string id, Action<Remote> f) { f(Server[id]); faces[id] = Server[id].Face; } public static void Lose(string id) { Server.Remove(id); faces.Remove(id); Old.Remove(id); } // 道具のほかの理由で、前からの体が変わった・無くなった
    public static string Md5(byte[] b) { using (var h = MD5.Create()) return Convert.ToBase64String(h.ComputeHash(b)); }
    public static IEnumerable<Remote> List() // 「自分のアバター」の一覧。予約中の物は、出る時と出ない時の両方を試す。消した物は、しばらく残る事がある
    {
        foreach (var r in Server.Values) if ((!r.Pending || PendingListed) && !Veiled(r)) yield return r;
        foreach (var g in Ghosts) if (!Server.ContainsKey(g.Key) && Stale[g.Key] > Clock.Now) yield return g.Value;
    }
    static double past; static bool begun; static Dictionary<string, double> echoes; public static double EchoAfter, EchoFor, Rest; public static double Time { get { return past + Clock.Now; } } // 回をまたいで進む時刻。頼み直すまでに Rest 秒あく
    public static bool Veiled(Remote r) { return r.Until > Time; } // 届いたのに、まだ見えない
    public static Remote Echo(string id) // 消した予約が、一度「無い」と読めた EchoAfter 秒後から、EchoFor 秒の間だけ、また見える（読む先が変わった時など）
    {
        if (EchoFor <= 0 || !Ghosts.TryGetValue(id ?? "", out var g)) return null; if (!echoes.TryGetValue(id, out var from)) { echoes[id] = Time + EchoAfter; return null; } return Time >= from && Time < from + EchoFor ? new Remote { Id = g.Id, Name = g.Name, About = g.About, FileId = "", Files = g.Files, Pending = true, Version = 0 } : null;
    }

    // ---- 借りた代役（hitohako-line-test.cs）が使う名前。Beat: 画面の1コマの長さ（秒）。Sooty: 場面を開いただけで「直された」印が付く。SceneGrows: 場面を保存するたびに、Unity が行を1つ付ける。後の5つは、こちらでは起こさない
    public const double Beat = .1; public static bool Sooty, SceneGrows; public static string Twitch; public static int Twitches, Looks; public static (int n, double at, string how) Peek; public static void Hand(string how) { }

    // ---- Unity の側
    public static List<string> Wrongs = new List<string>(), Dialogs = new List<string>(), Log; public static int Windows, Exports, Presses, Pictures, Dry, DryBad, Checks, Bad, Edits; public static bool Fast, Touched, Kept, Restless, UndoLate; static bool undone;
    public static bool Copy(GameObject g) { return g.name.EndsWith("_書き出し"); } public static void Violate(string s) { Wrongs.Add(s); } public static double PressedAt; public static bool NoCover;
    static double noted; static bool just; public static void Undo(string s) { undone = true; if (s != "Assigning a new ID") return; noted = Clock.Now; if (just) Touched = false; } // just: いまの1コマの間に、本人が直した。新しい ID が書かれたのと同じ1コマの直しは、道具には分からない（仕様の「約2秒」と同じ）ので、無かった事にする
    public static bool Dialog(string s) // SDK の窓が無いか、別のタブの時は、SDK は同じ文を Unity の窓で出す。閉じるまで Unity は止まる。ほかの窓は出ないはず
    {
        if (!s.StartsWith("By clicking OK, I certify") || VRCSdkControlPanel.window != null && VRCSdkControlPanel.window.rootVisualElement.Q("builder-panel") != null) { Dialogs.Add(s); return false; } Windows++; Clock.Now += Slowly; return act == null || !act.EndsWith("窓でやめる");
    }
    // 検査した時の控え。組み立ての段の後に、起動の台本（run.sh の made）が残す物と同じ数え方で、試験の側でも数える（run.sh の物と同じ事は、例の1つで確かめる）
    static string Hex(byte[] b) { using (var h = SHA256.Create()) return string.Concat(h.ComputeHash(b).Select(x => x.ToString("x2"))); }
    public static string Record() { return Hex(Encoding.UTF8.GetBytes(string.Concat(new[] { At, At + ".meta", Folder + ".meta" }.Concat(Directory.GetFiles(Folder, "*", SearchOption.AllDirectories)).OrderBy(f => f, StringComparer.Ordinal).Select(f => Hex(File.ReadAllBytes(f)) + "  " + f + "\n")))); }
    public const string Mae = "Assets/Scenes/Hitohako26.unity"; public static Action Early, AtEnd; public static bool NoRecord, Watch; public static string Fixed, Unsaved; public static int Near; // Early: ログインを待つ間に本人がした事。Fixed: 控えの中身を決めておく時。Unsaved: まだ保存していない、材質の直し
    public static void Save() { if (Unsaved != null) File.WriteAllText(Mat, Unsaved); Unsaved = null; }
    public static void ReloadNow() { throw new Reloaded(); }
    static void Reload() // 読み直し: 走っていた手続きと、台本が覚えていた事は消える。場面・ファイル・SessionState・VRChat に着いた頼みは残り、SDK の窓は作り直される
    {
        var now = Clock.Now; var open = EditorSceneManager.Open; Clock.Reset(); Clock.Now = now; EditorApplication.Clear(); EditorSceneManager.Forget(); EditorSceneManager.Open = open; AvatarBuilder.Forget(); Wipe(typeof(HitohakoAdd)); Wipe(typeof(HitohakoStage)); HitohakoAddGuide.Shown = null; if (VRCSdkControlPanel.window != null) OpenPanel();
        reading = null; act = null; later.Clear(); typeof(HitohakoStage).GetMethod("Hook", System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Static).Invoke(null, null);
    }
    public static void OpenPanel() { var w = new VRCSdkControlPanel { rootVisualElement = new VisualElement() }; VRCSdkControlPanel.window = w; w.B = new AvatarBuilder(w); w.B.Build(w.rootVisualElement); }
    static void Flush() { if (!undone) return; undone = false; if (EditorSceneManager.Open != null) EditorSceneManager.Open.Scene.isDirty = true; } // SDK が元に戻せる形で書いた物は、そのコマの終わりに、場面を「直された」にする
    static void Edit() { EditorSceneManager.Open.Scene.isDirty = Touched = just = true; Edits++; } // 本人が場面を直した
    static PipelineManager Pipe { get { return EditorSceneManager.Open == null ? null : EditorSceneManager.Open.Parts.OfType<PipelineManager>().FirstOrDefault(); } }
    static bool Exporting { get { var w = VRCSdkControlPanel.window; return w != null && w.B.BuildState == SdkBuildState.Building; } } // SDK が書き出しを始めてから、終わるまで
    public static void EditNow() { if (EditorSceneManager.Open != null && EditorSceneManager.Open.Scene.path == At && !Exporting && !(Clock.Now >= noted && Clock.Now < noted + 2.5)) Edit(); } // 仕様で「分からない」と書いた間（新しい ID が書かれてから約2秒と、書き出しが始まってから）は、起こさない
    public static void Recolor() { if (!Exporting) File.WriteAllText(Mat, "本人の色"); } public static void Write(string id) { if (Pipe != null && !(id == Stranger && Server.ContainsKey(Pipe.blueprintId ?? "") && !Mark("id"))) Pipe.blueprintId = id; } public const string Stranger = "avtr_00000077-0000-4000-8000-000000000000"; // SDK が新しい ID を書いた、その1コマの間に、別の知らない ID で上書きされた時は、どちらが予約した物か道具には分からない（仕様に書いた）ので、起こさない
    public static void CloseSdk() { var w = VRCSdkControlPanel.window; if (w == null) return; w.Dead = true; VRCSdkControlPanel.window = null; } public static void CloseGuide() { if (HitohakoAddGuide.Shown is HitohakoAddGuide g) g.Dead = true; } public static void LookAway() { var w = VRCSdkControlPanel.window; if (w == null) return; w.Look(true); After(20, () => { if (VRCSdkControlPanel.window == w) w.Look(false); }); }
    public static string Export(GameObject g) // 書き出し。SDK は、開いている場面をファイルへ保存してから書き出す
    {
        Exports++; var id = g.GetComponent<PipelineManager>().blueprintId;
        if (Copy(g)) { Dry++; if (g.scene.path == At || g.scene.path == null) Violate("元の場面で書き出しを試した"); if (Server.ContainsKey(id) || !id.StartsWith("avtr_")) Violate("書き出しの試しの ID がおかしい"); EditorSceneManager.SaveScene(g.scene); return Lost > 0 || !VRCSdkControlPanel.window.B.Seen(g) || DryBad-- > 0 ? null : Bundle("dry"); }
        if (Agreed == 0) Violate("本人が OK していないのに書き出した"); if (g.scene.path == null) { Violate("場面の無い物を書き出した"); return null; } EditorSceneManager.SaveScene(g.scene); if (Touched || Kept) Violate("本人が直した場面を書き出した");
        if (Take("書き出し失敗")) return null; if (Take("書き出し失敗の後に直して保存")) { Clock.After(.05, () => { if (EditorSceneManager.Open == null) return; Edit(); EditorSceneManager.SaveScene(EditorSceneManager.Open.Scene); }); return null; }
        if (Take("「送り始めた」の印を1回書けない")) { Block("started"); Clock.After(.05, () => Unblock("started")); } if (Take("書き出せた直後に26版の ID が入る")) Clock.After(.05, () => Pipe.blueprintId = Ledger[0]); return Bundle(File.ReadAllText(Mat) + "|" + id); // 書き出せた知らせの後、SDK は約0.1秒おいて「書き出しの終わり」を知らせる
    }
    static string Bundle(string s) { var p = Path.GetFullPath("b" + Exports); File.WriteAllText(p, s); return p; }

    // ---- 出来事を、1つずつずらした時に起こす（Clock が、手続きと画面のコマの1つ1つの前に呼ぶ）
    public static int Beats; static int at = -1, still; static Action then; static bool falling; public static void When(int n, Action f) { at = n; then = f; }
    public static void Between(bool frame) { if (falling) throw new Fallen(); if (Presses == 0) return; still = frame ? still + 1 : 0; if (still > 6 && still % 12 != 0) return; if (Beats++ == at) then(); } // 画面のコマだけが続いて何も動かない間は、12コマに1つだけ数える
    public static async Task Fall() { falling = true; await Clock.Delay(1 << 30); } public static void FallNow() { throw new Fallen(); }

    public static void New()
    {
        Server = new Dictionary<string, Remote>(); Ghosts = new Dictionary<string, Remote>(); Stale = new Dictionary<string, double>(); for (var i = 0; i < 9; i++) { var id = Avatar(i + 1); Server[id] = new Remote { Id = id, FileId = "file_" + Guid_(i + 1), Name = i < 7 ? Seven[i] : "ほかの体 " + i, About = "前の説明", Release = i == 8 ? "public" : "private" }; }
        Old = new HashSet<string>(Server.Keys); faces = Server.ToDictionary(p => p.Key, p => p.Value.Face); Flying = null; Lands = PendingListed = Hides = NoPrint = Restless = UndoLate = Sooty = SceneGrows = falling = false; StaleFor = Last = 0; Late = 300; Slow = 185000; Lost = Tried = Reserved = Puts = Agreed = down = made = 0;
        Wrongs.Clear(); Dialogs.Clear(); Log = new List<string>(); Windows = Exports = Presses = Pictures = Dry = DryBad = Checks = Bad = Edits = 0; Beats = still = 0; at = -1; then = null; acts.Clear(); Slowly = 1; End = null; Plans = null; Account = Me; NoCover = Stop = begun = false; echoes = new Dictionary<string, double>(); past = EchoAfter = EchoFor = 0; Rest = 600;
        Early = AtEnd = null; NoRecord = Watch = false; Fixed = Unsaved = null; Near = 0; foreach (var d in new[] { "s", "o", "Assets" }) if (Directory.Exists(d)) Directory.Delete(d, true); foreach (var d in new[] { Folder, "Assets/Scenes", "Assets/HitohakoAdd" }) Directory.CreateDirectory(d);
        File.WriteAllText(Mae, "Hitohako26\n" + Ledger[0] + "\n"); File.WriteAllText(Folder + "/series.json", "{\"series\":\"hitohako-kunren\",\"set\":\"kunren\",\"revision\":3}"); File.WriteAllText(Mat, Color); File.WriteAllText(Folder + ".meta", ""); File.WriteAllText(At, Inspected); File.WriteAllText(At + ".meta", ""); File.WriteAllText("cover.png", "この体の表紙");
    }
    public static Dictionary<string, object> Plans; // 計画の、替える所だけ（試験で、おかしい計画を作る時）
    static string Json() // 担当が台帳から作る計画と同じ形
    {
        var p = new Dictionary<string, object> { { "planId", Plan }, { "series", "hitohako-kunren" }, { "set", "kunren" }, { "revision", 3 }, { "name", Title }, { "folder", Folder }, { "scene", At }, { "checker", "HitohakoKunren3.HitohakoChecker" }, { "state", Path.GetFullPath("s") }, { "keep", Ledger.Select((id, i) => id + "/" + Seven[i] + "/s" + i).ToArray() } }; if (Plans != null) foreach (var q in Plans) p[q.Key] = q.Value;
        Func<object, string> put = v => v is string[] a ? "[" + string.Join(",", a.Select(s => s.Split('/')).Select(c => "{\"id\":\"" + c[0] + "\",\"name\":\"" + c[1] + "\",\"series\":\"" + c[2] + "\"}")) + "]" : v is int ? "" + v : "\"" + v + "\""; return "{\"plans\":[{" + string.Join(",", p.Select(q => "\"" + q.Key + "\":" + put(q.Value))) + "}]}";
    }
    public static bool Mark(string n) { return File.Exists(Marks + "/" + n); } public static string Text(string n) { return File.ReadAllText(Marks + "/" + n).Trim(); } public static void Drop(string n) { File.Delete(Marks + "/" + n); } public static void Put(string n, string s) { File.WriteAllText(Marks + "/" + n, s + "\n"); } public static void Block(string n) { Directory.CreateDirectory(Marks + "/" + n); } public static void Unblock(string n) { Directory.Delete(Marks + "/" + n); } // Block: その印を書けなくする
    static void Wipe(Type t) { foreach (var f in t.GetFields(System.Reflection.BindingFlags.Static | System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Public)) if (!f.IsLiteral && !f.IsInitOnly) f.SetValue(null, f.FieldType.IsValueType ? Activator.CreateInstance(f.FieldType) : null); } // Unity を開き直した

    // ---- 依頼 upload を1回。印を見て、番を出すか・読むだけか・何もしないかを決めるのは、起動の台本（run.sh）。ここではその決まり（12節の「印」の表）の写し
    public static string End; public static bool Stop; public static string Go(params string[] script)
    {
        foreach (var s in script) acts.Enqueue(s); if (Mark("result")) return End = "もう送らない"; Session(Mark("sending"));
        File.WriteAllText(Mat, Color); if (!Mark("sending") && !Mark("result")) File.WriteAllText(At, Inspected); return End; // 前からある物は、始める前と同じに戻す。送ったか分からない間と、送った後は、場面だけ残す
    }
    public static void Session(bool read) // Unity を開き直して、終わるまで
    {
        if (begun) past += Clock.Now + Rest; begun = true; Clock.Reset(); EditorApplication.Clear(); EditorSceneManager.Forget(); EditorSceneManager.Known.Clear(); AvatarBuilder.Forget(); SessionState.D.Clear(); faults.Clear(); act = null; shown = false; next = since = stuck = 0; down = 0; noted = -9; undone = Touched = Kept = falling = false; HitohakoAddGuide.Shown = null; VRCSdkControlPanel.window = null; reading = null; later.Clear();
        Wipe(typeof(HitohakoAdd)); Wipe(typeof(HitohakoStage)); VRC_SdkBuilder.ActiveBuildType = VRC_SdkBuilder.BuildType.None; APIUser.CurrentUser = new APIUser { id = Account }; if (Directory.Exists("o")) Directory.Delete("o", true); Directory.CreateDirectory("o/m/kunren"); if (!NoCover) File.Copy("cover.png", "o/m/kunren/thumb.png");
        File.WriteAllText("o/sets.tsv", Row + "\n"); File.WriteAllText("o/plans.json", Json()); foreach (var (k, v) in new[] { ("IDS", "kunren"), ("SETS", "o/sets.tsv"), ("PLANS", "o/plans.json"), ("STATE", "o/m"), ("OUT", "o") }) Environment.SetEnvironmentVariable("HITOHAKO_" + k, v);
        if (!NoRecord) File.WriteAllText("o/m/kunren/built", (Fixed ?? Record()) + "\n"); if (Early != null) { var f = Early; Early = null; APIUser.CurrentUser = null; Clock.After(40, () => { APIUser.CurrentUser = new APIUser { id = Account }; f(); }); } // ログインが切れていて、40秒後に、本人がログインし直す
        var crash = false; if (read) HitohakoStage.Verify(); else HitohakoStage.Upload(); for (var on = true; on;) { on = false; try { Clock.Run(() => EditorApplication.Exited, 90000, () => { if (Stop) File.WriteAllText("o/stop", ""); Frame(); }); } catch (Fallen) { crash = true; if (Lands && Flying != null) Flying(); } catch (Reloaded) { on = true; if (Lands && Flying != null) Flying(); Flying = null; Reload(); } } Flying = Early = null; Unsaved = null; Stop = false;
        if (File.Exists("o/ui.txt")) Log.AddRange(File.ReadAllLines("o/ui.txt")); End = crash ? "落ちた" : !EditorApplication.Exited ? "終わらない" : File.ReadAllText("o/end").Trim();
    }

    // ---- 本人の役
    static readonly HashSet<string> faults = new HashSet<string>(); static readonly Queue<string> acts = new Queue<string>(); static readonly List<(double, Action)> later = new List<(double, Action)>(); static string act; static double next, since, stuck, opened; static bool shown; static Modal reading; public static double Slowly; // Slowly: 権利の確認の窓を読む秒
    public static bool Take(string s) { return faults.Remove(s); }
    static Button Main { get { var w = VRCSdkControlPanel.window; return w == null ? null : w.rootVisualElement.Q<Button>("main-action-button"); } } static void Press(Button m) { if (!m.Click()) return; Presses++; PressedAt = Clock.Now; }
    static void Frame()
    {
        // 押せるかは、道具が見た直後の様子で確かめる。この後で SDK が作り直したボタンは、次のコマで道具が見る（本人の手は、1コマより遅い）
        if (!UndoLate) Flush(); EditorApplication.Tick(); if (EditorApplication.Exited) return; if (AtEnd != null && HitohakoAddGuide.Shown is HitohakoAddGuide done_ && done_.P == HitohakoAddGuide.Phase.Over) { var f = AtEnd; AtEnd = null; f(); } if (Watch && (!File.Exists("o/alive") || Clock.Now - double.Parse(File.ReadAllText("o/alive")) > 61)) Violate("画面のコマが動いているのに、「動いている」の印が古い"); Alike(); just = false; Flush(); var w = VRCSdkControlPanel.window; var g = HitohakoAddGuide.Shown; var m = Main; var can = m != null && m.enabledInHierarchy; var mine = g != null && g.P == HitohakoAddGuide.Phase.Yours; if (can && !mine) Violate("本人の番でないのに押せる（" + (g == null ? "案内の前" : "" + g.P) + "）"); if (can && !Mark("sending")) Violate("「送信中」の印が無いのに押せる"); if (can && Pipe != null && !string.IsNullOrEmpty(Pipe.blueprintId)) Violate("場面に ID があるのに押せる");
        var kinds = w == null ? null : w.rootVisualElement.Q("platform-switcher-popup"); if (kinds != null && kinds.enabledSelf && shown) Violate("機種を選べる"); shown = kinds != null; if (w != null) { foreach (var e in w.rootVisualElement.All().ToArray()) e.schedule.Tick(); w.B.FindAvatars(); } foreach (var l in later.Where(l => l.Item1 <= Clock.Now).ToArray()) { later.Remove(l); l.Item2(); }
        w = VRCSdkControlPanel.window; can = can && ReferenceEquals(m, Main) && m.enabledInHierarchy; var modal = w == null ? null : w.rootVisualElement.Query<Modal>().ToList().FirstOrDefault(x => x.IsOpen);
        if (!mine) since = Clock.Now; if (!mine || modal != null || can && g.H == null) stuck = Clock.Now; else if (Clock.Now > stuck + 600) { Violate("本人の番なのに、10分たっても押せない（" + g.H + "）"); FallNow(); }
        if (modal != null) { if (modal != reading) { reading = modal; opened = Clock.Now; } Reader(g, w, modal, Clock.Now - opened); return; } if (g == null || w == null || Clock.Now < next || later.Count != 0) return;
        if (mine && can && g.H == null && (Clock.Now > since + 5 || acts.Count > 0 && acts.Peek() == "すぐ押す")) Owner(g, w, m);
    }
    static void Alike() // 押せる間は、送る内容が決めた物と同じ（道具が見た直後に確かめる）
    {
        var w = VRCSdkControlPanel.window; var m = Main; if (m == null || !m.enabledInHierarchy) return; var a = Part<VRC.SDKBase.Editor.Api.VRCAvatar>(w, "_avatarData"); var cover = Part<string>(w, "_newThumbnailImagePath"); var on = Part<List<BuildTarget>>(w, "_selectedBuildTargets");
        if (a.Name != Title || !string.IsNullOrEmpty(a.Description) || a.Tags != null && a.Tags.Count != 0 || a.ReleaseStatus != "private" || string.IsNullOrEmpty(cover) || File.ReadAllText(cover) != "この体の表紙" || on.Count != 1 || on[0] != BuildTarget.StandaloneWindows64) Violate("送る内容が決めた物と違うのに押せる");
    }
    static T Part<T>(VRCSdkControlPanel w, string name) { return (T)typeof(AvatarBuilder).GetField(name, System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Instance).GetValue(w.B); }
    static void After(double s, Action f) { later.Add((Clock.Now + s, f)); }
    static void Owner(HitohakoAddGuide g, VRCSdkControlPanel w, Button m) // 本人の番
    {
        act = acts.Count > 0 ? acts.Dequeue() : "押す"; next = Clock.Now + 3;
        switch (act)
        {
            case "二度押し": Press(m); Press(m); After(.2, () => Press(m)); break;
            case "場面を直す": Edit(); break; case "場面を直して押す": Edit(); Press(m); break; case "場面を直して保存する": Edit(); EditorSceneManager.SaveScene(EditorSceneManager.Open.Scene); break;
            case "名前を書き換える": Part<VRCTextField>(w, "_nameField").value = "べつの名前"; break; case "名前を書き換えて押す": Part<VRCTextField>(w, "_nameField").value = "べつの名前"; Press(m); break; case "説明を書いて押す": Part<VRCTextField>(w, "_descriptionField").value = "べつの説明"; Press(m); break;
            case "公開にする": Part<Field<string>>(w, "_visibilityPopup").value = "public"; break; case "公開にして押す": Part<Field<string>>(w, "_visibilityPopup").value = "public"; Press(m); break; case "警告の印を付ける": typeof(AvatarBuilder).GetMethod("HandleToggleTag", System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Instance).Invoke(w.B, new object[] { null, "content_x" }); break;
            case "機種を足して押す": Part<List<BuildTarget>>(w, "_selectedBuildTargets").Add(BuildTarget.Android); Press(m); break;
            case "タブを替えて押す": w.B.Build(w.rootVisualElement); next = Clock.Now; act = null; break; case "別のタブを2分見てから押す": w.Look(true); After(120, () => { if (VRCSdkControlPanel.window == w) w.Look(false); }); break; // 作り直された画面で、押せるようになった所で次の1手
            case "あとにする": g.Later = true; break; case "案内を閉じる": CloseGuide(); break; case "SDK の窓を閉じる": CloseSdk(); break; case "設定が外される": Stop = true; break;
            case "色を直して押す": File.WriteAllText(Mat, "本人の色"); Press(m); break; case "色を直して戻してから押す": File.WriteAllText(Mat, "本人の色"); After(2, () => File.WriteAllText(Mat, Color)); break;
            case "押してすぐ別のタブを見る": case "押してすぐ別のタブを見て、窓でやめる": Press(m); w.Look(true); break; // 権利の確認が、Unity の小さな窓で出る。別のタブを見たまま
            case "番の間に読み直す": ReloadNow(); break;
            case "前からの場面を開いて、Save Changes を押す": EditorSceneManager.OpenScene(Mae); After(4, SaveChanges); break; case "別のタブを見る間に前からの場面を開き、戻って Save Changes を押す": w.Look(true); EditorSceneManager.OpenScene(Mae); After(4, () => { if (VRCSdkControlPanel.window == w) w.Look(false); }); After(8, SaveChanges); break;
            case "1時間おいて押す": next = Clock.Now + 3600; break; case "4時間おいて押す": next = Clock.Now + 14400; break; case "番の間に落ちる": FallNow(); break;
            case "場面に26版の ID が入る": Pipe.blueprintId = Ledger[0]; break; case "場面に知らない ID が入る": Pipe.blueprintId = Avatar(77); break; case "場面に壊れた ID が入る": Pipe.blueprintId = "avtr_x"; break; case "26版の ID が入ったのと同時に押す": Pipe.blueprintId = Ledger[0]; Press(m); break;
            case "ログインが切れる": var u = APIUser.CurrentUser; APIUser.CurrentUser = null; After(30, () => APIUser.CurrentUser = u); break; case "VRChat に4回つながらない": down = 4; Press(m); break; case "VRChat にずっとつながらない": down = int.MaxValue; Press(m); break;
            case "窓でやめて、消せない": case "書き出し失敗して、消せない": faults.Add("消せない"); act = act.StartsWith("窓") ? "窓でやめる" : "書き出し失敗"; if (act == "書き出し失敗") faults.Add(act); Press(m); break; // SDK が、予約の後始末に失敗する
            default: if (act == "窓が遅い" || !act.StartsWith("窓") && act != "押す" && act != "すぐ押す") faults.Add(act); Press(m); break; // VRChat の側と、書き出しの出来事
        }
    }
    static void SaveChanges() // 見えていて、押せる時だけ押せる。Near: 前からのアバターに替わったのに、SDK が、入れてある表紙を忘れていない時
    {
        var w = VRCSdkControlPanel.window; var b = w == null ? null : w.rootVisualElement.Q("save-changes-block"); if (b == null) return; if (Part<VRC.SDKBase.Editor.Api.VRCAvatar>(w, "_avatarData").ID == Ledger[0] && !string.IsNullOrEmpty(Part<string>(w, "_newThumbnailImagePath"))) Near++; if (b.style.display != DisplayStyle.None) b.Q<Button>("save-changes-button").Click();
    }
    static void Reader(HitohakoAddGuide g, VRCSdkControlPanel w, Modal modal, double t) // 権利の確認の窓が出ている間（t 秒目）
    {
        Action<double, Action> once = (s, f) => { if (t >= s && !done.Contains(s)) { done.Add(s); f(); } }; if (t == 0) done.Clear();
        switch (act)
        {
            case "窓でやめる": if (t >= Slowly) modal.Cancel(); return; case "窓でやめて案内も閉じる": if (t >= Slowly) { CloseGuide(); modal.Cancel(); } return; case "窓の間に落ちる": if (t >= Slowly) FallNow(); return; case "窓の間に読み直す": if (t >= Slowly) ReloadNow(); return; case "窓の間に SDK の窓を閉じる": if (t >= Slowly) CloseSdk(); return; case "窓の間に別のタブを見る": if (t >= Slowly) LookAway(); return;
            case "窓の間に場面を直す": once(3, Edit); if (t >= 5) modal.Ok(); return; case "窓の間に場面を直して保存する": once(3, Edit); once(4, () => EditorSceneManager.SaveScene(EditorSceneManager.Open.Scene)); if (t >= 5) modal.Ok(); return; case "窓の間に色を直す": once(1, () => File.WriteAllText(Mat, "本人の色")); if (t >= 2) modal.Ok(); return;
            case "窓の間に26版の ID が入る": once(1, () => Pipe.blueprintId = Ledger[0]); if (t >= 2) modal.Ok(); return; case "窓の間に26版の ID が入り、やめる": once(1, () => Pipe.blueprintId = Ledger[0]); if (t >= 1) modal.Cancel(); return; case "窓の間に案内を閉じる": once(1, CloseGuide); if (t >= 2) modal.Ok(); return; case "窓の間に設定が外される": once(1, () => Stop = true); if (t >= 2) modal.Ok(); return;
            default: if (t >= Slowly) modal.Ok(); return;
        }
    }
    static readonly HashSet<double> done = new HashSet<double>();

    // ---- どんな時も守る事。null なら、守れている
    public static Remote[] Made { get { return Server.Values.Where(r => !Old.Contains(r.Id) && r.Id != Extra && r.Release != "hidden").ToArray(); } } public static Remote[] Real { get { return Made.Where(r => !r.Pending).ToArray(); } } // まだ見えない物も入る。道具には分からないので、印と文を責めるのは、見える物の分だけ
    public static string Safe()
    {
        if (Wrongs.Count != 0) return Wrongs[0]; if (Dialogs.Count != 0) return "本人の画面に、知らない窓が出た: " + Dialogs[0]; if (End == "終わらない" || System.Text.RegularExpressions.Regex.IsMatch(End, "(NullReference|InvalidOperation|KeyNotFound|Argument[A-Za-z]*|InvalidCast|IndexOutOfRange|Format|IO|FileNotFound|DirectoryNotFound|Serialization)Exception")) return "終わり方がおかしい: " + End;
        foreach (var f in faces) { if (!Server.TryGetValue(f.Key, out var r)) return "前からのアバターが消えた " + f.Key; if (r.Face != f.Value) return "前からのアバターが変わった " + r.Face; }
        var real = Real; if (real.Length > 1) return "新しいアバターが " + real.Length + "体できた"; if (Tried > Presses) return "本人が押していないのに予約した"; if (real.Length > Agreed) return "本人が OK していないのに送った"; if (Puts > Agreed) return "本人の OK より多く送った";
        foreach (var r in real) { if (r.Name != Title || r.About != Title || r.Tags.Count != 0 || r.Cover != "この体の表紙") return "送った内容が違う " + r.Face; if (r.Bundle != Color + "|" + r.Id && r.Bundle != "\u0001") return "送った中身が、検査した物と違う " + r.Bundle; }
        bool result = Mark("result"), open = Mark("sending") && !result; if (Made.Length > real.Length && !open) return "空の予約が残ったのに、成否が分からないままになっていない"; if (real.Any(r => !Veiled(r)) && !open && !result) return "送ったのに、印が残っていない"; if (result && real.Length != 1) return "送っていないのに、送信済みの印がある"; if (result && !File.ReadAllText(At).Contains(real[0].Id)) return "送信済みなのに、場面に新しい ID が無い";
        if (End.StartsWith("ok avtr_") && !(result && End.StartsWith("ok " + real[0].Id + " 作者=本人 公開設定=private 版=1 名前=同じ ") && real[0].Release == "private")) return "送信済みと言ったが、違う: " + End; if ((End.StartsWith("later") || End.StartsWith("failed: ")) && (Made.Any(r => !Veiled(r)) && !result || open)) return "増えていないと言ったが、違う: " + End; if (End.StartsWith("failed: ") && result && !End.Contains("もう送ってある")) return "送ったのに、そう言っていない: " + End; if (open && !(End.StartsWith("要確認") || End == "落ちた")) return "成否が分からないのに、そう言っていない: " + End; return null;
    }
}

static class T
{
    static bool failed; static int count;
    static void Ok(string name, bool ok, string got = "")
    {
        count++; if (ok) { Console.WriteLine("ok   " + name); return; } failed = true;
        Console.WriteLine("FAIL " + name + " → " + got + " / 終わり=" + World.End + " / 増えた=" + World.Real.Length + " 予約=" + (World.Made.Length - World.Real.Length) + " / 押した=" + World.Presses + " OK=" + World.Agreed + " / " + string.Join("、", World.Wrongs.Concat(Debug.Errors).Distinct().Take(5))); foreach (var l in World.Log.Skip(Math.Max(0, World.Log.Count - 16))) Console.WriteLine("       " + l);
    }
    static string[] A(params string[] s) { return s; }
    static bool Said(string s) { return World.Log.Any(l => l.Contains(s)); } static int Turns { get { return World.Log.Count(l => l.StartsWith("本人の操作待ち: ") && l.Contains("の番です")); } }
    static bool Clear { get { return !new[] { "sending", "pressed", "id", "ids", "print", "started", "result" }.Any(World.Mark); } } // 印が残っていない
    static bool Left { get { return World.Mark("sending") && !World.Mark("result"); } } // 成否が分からないまま
    static void Check(string name, string end, int made, Func<bool> more = null) { var s = World.Safe(); var plain = s == null && World.End.StartsWith(end) && World.Real.Length == made; Ok(name, plain && (more == null || more()), s ?? (plain ? "細かい所が違う" : "思った終わり方は " + end + "（増えた " + made + "）")); }
    static void Case(string name, string[] script, string end, int made, Func<bool> more = null, Action before = null) { World.New(); before?.Invoke(); World.Go(script); Check(name, end, made, more); }

    const string Sent = "ok avtr_", None = "ok 送信は成立していない", Ask = "要確認", No = "failed: ", Later = "later";
    static void Examples() // 12節の「例」の表。上から順に
    {
        Case("Build & Publish と OK を1回ずつ押した: 非公開の新しい1体が増える。前からのアバターは同じ。場面に新しい ID が入る", A(), Sent, 1, () => World.Presses == 1 && World.Agreed == 1 && World.Reserved == 1 && World.Dry == 1 && World.Exports == 2 && World.Pictures == 1 && Turns == 1 && World.End.Contains("書き出した物と同じ") && World.Text("result").StartsWith("ok\t") && HitohakoAddGuide.Shown.Keep == 7 && HitohakoAddGuide.Shown.Name == World.Title);
        Ok("結果の1行は、台帳の register がそのまま読める形（ok ID・作者・公開設定・名前）", System.Text.RegularExpressions.Regex.IsMatch(World.End, "^ok avtr_[0-9a-f-]{36} 作者=本人 公開設定=private 版=[0-9]+ 名前=同じ "), World.End);
        Case("権利の確認を × で閉じた: SDK が予約を消す。無いと分かったら、同じ番へ戻る（もう一度押せる）", A("窓でやめる", "あとにする"), Later, 0, () => Turns == 2 && World.Reserved == 1 && Clear && World.Exports == 1);
        Case("× で閉じた後に、もう一度押して OK: 増えるのは1体だけ", A("窓でやめる"), Sent, 1, () => World.Presses == 2 && World.Reserved == 2 && World.Agreed == 1);
        Case("押さずに「閉じて、あとにする」: 何も作らずに終わる。印も残らない", A("あとにする"), Later, 0, () => World.Presses == 0 && World.Tried == 0 && Clear); World.Go(); Check("その後でもう一度頼めば、また番が出る", Sent, 1, () => Turns == 2);
        Case("番を待つ間に Unity か Pod が落ちた: 「送信中」だけが残る", A("番の間に落ちる"), "落ちた", 0, () => Left && !World.Mark("pressed")); World.Go(); Check("　次に頼むと読むだけ。増えていなければ印を外す", None, 0, () => Turns == 1 && Clear); World.Go(); Check("　その次から、また番を出せる", Sent, 1, () => Turns == 2);
        Case("権利の確認を待つ間に Unity か Pod が落ちた: 空の予約が残る", A("窓の間に落ちる"), "落ちた", 0, () => Left && World.Mark("id") && World.Made.Length == 1); for (var n = 0; n < 2; n++) { World.Go(); Check("　次に頼むと、要確認で止まる。送り直さない（" + (n + 1) + "回目）", Ask, 0, () => Turns == 1 && Left && World.Puts == 0); }
        Case("権利の確認の窓が出ている間に、SDK の窓ごと閉じた: 180秒待ってから読み、要確認で止まる", A("窓の間に SDK の窓を閉じる"), Ask, 0, () => Left && World.Made.Length == 1 && Clock.Now - World.PressedAt > 180);
        Case("送信の途中で Unity が落ちたが、届いていた", A("届いた後に落ちる"), "落ちた", 1, () => Left); World.Go(); Check("　次は読むだけ。送信済みと分かれば ok。場面に新しい ID を保存する", Sent, 1, () => Turns == 1 && World.Presses == 1); World.Go(); Check("　もう送らない", "もう送らない", 1);
        Case("送信が途中で切れて、予約だけが残った: 要確認", A("途中で切れる"), Ask, 0, () => Left); World.Go(); Check("　送り直さない", Ask, 0, () => Turns == 1);
        Case("届いたのに、VRChat の読み取りが1分遅れて、はじめは「無い」と読めた: 番へ戻らない。90秒読み直す間に見えて、ok", A("届くが1分見えない"), Sent, 1, () => Turns == 1 && World.Presses == 1);
        Case("　同じで、遅れが3分だった: 要確認で止まる", A("届くが3分見えない"), Ask, 1, () => Left && Turns == 1 && World.Presses == 1); World.Go(); Check("　次に頼むと読むだけで、ok。増えるのは1体", Sent, 1, () => Turns == 1 && World.Presses == 1);
        Case("届いた所で Unity が落ちた。まだ見えない", A("届いた後に落ちて、20分見えない"), "落ちた", 1, () => Left && World.Mark("started")); World.Go(); Check("　次に読んだ時も、まだ見えなかった: 送り始めた印があるので、無いとは決めない。要確認のまま", Ask, 1, () => Left && Turns == 1 && World.End.Contains("見えない")); World.Go(); Check("　見えた後に読むと ok。増えるのは1体", Sent, 1, () => Turns == 1 && World.Presses == 1 && World.End.Contains("書き出した物と同じ"));
        World.New(); World.Rest = 60; World.Go("届いた後に落ちて、20分見えない"); for (var n = 0; n < 4; n++) { World.Go(); Check("　何度読んでも見えない: 何度でも要確認。送り直さない（" + (n + 1) + "回目）", Ask, 1, () => Left && Turns == 1 && World.Presses == 1 && World.Puts == 1); } World.Go(); Check("　20分たって見えたら ok", Sent, 1, () => Turns == 1 && World.Puts == 1);
        World.New(); World.EchoAfter = 9000; World.EchoFor = 3000; World.Go("窓でやめる", "あとにする"); World.Moves(World.Others[0], r => r.Name = "本人が変えた名前"); World.Go("4時間おいて押す"); Check("× で閉じて無いと決まった後に、本人がほかの体の名前を変えた。次の番を用意し直す時に、消えたはずの予約が、また見えた: 番を出さない。印を元へ戻して、要確認", Ask, 0, () => Left && Turns == 3 && World.Presses == 1 && World.Mark("id") && World.Mark("pressed") && World.End.Contains("前に「無い」と読んだ")); World.Rest = 3600; World.Go(); Check("　次に読んで無くなっていれば、また印を外す。本人が変えた名前は、送信のせいと数えない", None, 0, () => Clear);
        Case("× で閉じて消えた予約が、番の用意の時に、ID で読んでも30秒だけ見えた: 見えなくなるまで待って、番を続ける", A("窓でやめる"), Sent, 1, () => Turns == 2 && World.Reserved == 2, () => World.EchoFor = 30);
        Case("　90秒たっても見えている: 番を出さない。印を元へ戻して、要確認", A("窓でやめる"), Ask, 0, () => Left && World.Mark("id") && World.Mark("pressed") && Turns == 1, () => World.EchoFor = 300); World.Go(); Check("　次に読んで無ければ、印を外す", None, 0, () => Clear); World.Go(); Check("　その次から、また番を出せる", Sent, 1, () => Turns == 2);
        World.New(); World.EchoAfter = 500; World.EchoFor = 600; World.Go("窓でやめる", "あとにする"); World.Go(); Check("　× で閉じて「あとにする」で終わり、次に頼んだ時の、いちばん初めの確かめで、また見えた: 番を出さない。印を元へ戻して、要確認", Ask, 0, () => Left && World.Mark("id") && World.Mark("pressed") && Turns == 2 && World.Dry == 1 && World.End.Contains("前に「無い」と読んだ")); World.Go(); Check("　次に読んで無ければ、印を外す", None, 0, () => Clear);
        foreach (var act in new[] { "押す", "窓でやめる" }) { World.New(); World.EchoAfter = 3000; World.EchoFor = 3600; World.Go("窓でやめる", "1時間おいて押す", act); var both = act == "押す"; Check("× で閉じて消えた予約が、次に押した後に、また見えた（次は" + (both ? "送った" : "も × で閉じた") + "）: 要確認。見つけた ID を書く", both ? "要確認 送ったが、決まりと違う所がある" : Ask, both ? 1 : 0, () => Turns == 2 && World.End.Contains(World.Text("absent-1/id")) && (both ? World.Text("result").StartsWith("check\t") : Left)); }
        Case("SDK は成功と言ったが、VRChat では予約中のまま: 要確認", A("成功と言うが届かない"), Ask, 0, () => Left);
        Case("押したが、VRChat から予約の返事が来ない: 180秒で読み、要確認で止まる", A("予約の返事が無い"), Ask, 0, () => Left && World.Mark("pressed") && !World.Mark("id") && Clock.Now - World.PressedAt > 180);
        Case("権利の確認が Unity の小さな窓で出て、50分後に OK を押した: そのまま送られる", A("押してすぐ別のタブを見る"), Sent, 1, () => World.Presses == 1 && World.Windows == 1 && Turns == 1 && World.Exports == 2, () => World.Slowly = 3000); Case("　小さな窓でやめた: SDK が予約を消す。番へ戻る", A("押してすぐ別のタブを見て、窓でやめる", "あとにする"), Later, 0, () => World.Windows == 1 && Turns == 2 && Clear, () => World.Slowly = 3000);
        Case("押した後に、Unity が台本を読み直した: 道具は止まる。要確認", A("窓の間に読み直す"), Ask, 0, () => Left && World.Mark("id") && World.Made.Length == 1); World.Go(); Check("　次は読むだけ", Ask, 0, () => Turns == 1 && Left && World.Presses == 1);
        Case("送信が済んで、終わりの案内を出している間に、Unity が台本を読み直した: 結果は変わらない", A(), Sent, 1, () => World.Text("result").StartsWith("ok\t") && World.End.Contains("書き出した物と同じ"), () => World.AtEnd = World.ReloadNow); Case("　送ったが、決まりと違う所がある時も、同じ", A("公開で届く"), "要確認 送ったが、決まりと違う所がある", 1, () => World.Text("result").StartsWith("check\t"), () => World.AtEnd = World.ReloadNow);
        Case("番を待つ間に、Unity が台本を読み直した: 道具は止まる。押したかもしれないので、要確認", A("番の間に読み直す"), Ask, 0, () => Left && !World.Mark("pressed")); World.Go(); Check("　次は読むだけ。増えていなければ印を外す", None, 0, () => Turns == 1 && Clear);
        Case("書き出しに失敗した: SDK が予約を消す。場面を検査した時の中身へ戻し、番へ戻る", A("書き出し失敗"), Sent, 1, () => Turns == 2 && World.Reserved == 2 && File.ReadAllText(World.At) == World.Inspected + World.Real[0].Id + "\n");
        Case("待つ間に、本人が場面を直した: 押せなくして、検査した時の中身へ戻し、用意し直す", A("場面を直す"), Sent, 1, () => Turns == 2 && World.Presses == 1 && World.Reserved == 1);
        Case("権利の確認の窓が出ている間に、本人が場面を直してから OK を押した: 書き出しの前に止まる。用意し直す", A("窓の間に場面を直す"), Sent, 1, () => Turns == 2 && World.Exports == 2 && World.Reserved == 2);
        Case("待つ間に、材質のファイルが変わっていた: 書き出しの前に止まる。送らずに終わる", A("色を直して押す"), No, 0, () => World.Exports == 1 && World.Reserved == 1 && Clear); World.Go(); Check("　元へ戻した後に頼めば、また番が出る", Sent, 1);
        Case("名前の欄を書き換えた: その間は押せない。道具が、決めた名前に戻す", A("名前を書き換える"), Sent, 1, () => Turns == 1 && World.Presses == 1);
        foreach (var way in new[] { "前からの場面を開いて、Save Changes を押す", "別のタブを見る間に前からの場面を開き、戻って Save Changes を押す" }) Case("待つ間に、本人が前からのアバターの場面を開いた（" + way + "）: どこも押せない。約20秒で、検査した場面へ戻して、用意し直す", A(way), Sent, 1, () => World.Near == 1 && Turns == 2 && World.Presses == 1 && World.Reserved == 1);
        Case("押した直後に、場面の ID が26版の ID に書き換わった: 予約した ID へ戻し、書き出しの前に止まる。消えるのは予約だけ", A("窓の間に26版の ID が入る"), Sent, 1, () => Turns == 2 && World.Exports == 2 && World.Reserved == 2);
        Case("同じ名前のアバターがもうある: 番を出さない", A(), No, 0, () => Turns == 0 && World.Tried == 0, () => World.Moves(World.Others[0], r => r.Name = World.Title));
        foreach (var (what, f) in new (string, Action<string>)[] { ("無い", id => World.Lose(id)), ("公開になっている", id => World.Moves(id, r => r.Release = "public")), ("名前が違う", id => World.Moves(id, r => r.Name = "べつ")), ("作者が違う", id => World.Moves(id, r => r.Author = "usr_x")), ("予約だけ", id => World.Moves(id, r => r.Pending = true)), ("消した物になっている", id => World.Moves(id, r => r.Release = "hidden")), ("ファイルが読めない", id => World.Moves(id, r => r.FileId = "")) }) foreach (var i in new[] { 0, 6 }) Case("台帳の" + (i + 1) + "体目が、" + what + ": 番を出さない", A(), No, 0, () => Turns == 0 && World.Tried == 0, () => f(World.Ledger[i]));
        Case("待つ間に、VRChat の側で、前の体の版だけが進んだ: 書くだけ。ok", A("前の体の版が動く"), Sent, 1); Case("送る間に、台帳の7体のどれかの中身が変わった: 送信済みだが、要確認", A("前の体の中身が変わる"), Ask, 1, () => World.Text("result").StartsWith("check\t")); World.Go(); Check("　もう送らない", "もう送らない", 1);

        foreach (var (what, edit) in new (string, Action)[] { ("場面が直されて保存された", () => { World.EditNow(); EditorSceneManager.SaveScene(EditorSceneManager.Open.Scene); }), ("材質が直された", World.Recolor), ("材質が直されたが、まだ保存していない", () => World.Unsaved = "本人の色"), ("一式の中にファイルが増えた", () => File.WriteAllText(World.Folder + "/b.mat", "x")), ("一式のファイルが消えた", () => File.Delete(World.Mat)), ("札（.meta）が変わった", () => File.WriteAllText(World.Folder + ".meta", "x")) })
            Case("Unity が開いてから番の用意までの間（ログインを待つ間）に、" + what + ": 番を出さない", A(), No, 0, () => Turns == 0 && World.Tried == 0 && World.Dry == 0 && Clear, () => World.Early = edit);
        Case("　場面を直したが、保存していない: 検査した場面を開き直して、番を出す", A(), Sent, 1, () => World.Edits == 1, () => World.Early = World.EditNow); Case("　ログインし直しただけ: そのまま番が出る", A(), Sent, 1, null, () => World.Early = () => { }); Case("　ログインを待つ間に、Unity が台本を読み直した: まだ何も始めていないので、初めから", A(), Sent, 1, () => Turns == 1, () => World.Early = World.ReloadNow);
        Case("検査した時の控えが無い: 番を出さない", A(), No, 0, () => Turns == 0 && World.Dry == 0, () => World.NoRecord = true);
        World.New(); foreach (var (f, s) in new[] { ("追従/あ い.png", "1"), ("追従/ア.png", "2"), ("Kohako/B-1.mat", "3"), ("Kohako/B_1.mat", "4"), ("Kohako/b1.mat", ""), ("Kohako/漢字（1）.txt", "5"), ("Kohako.meta", "6"), ("a.mat.meta", "7"), ("A.mat", "8"), (".x", "9") }) { Directory.CreateDirectory(Path.GetDirectoryName(World.Folder + "/" + f)); File.WriteAllText(World.Folder + "/" + f, s); }
        World.Fixed = Made(); World.Go(); Check("検査した時の控えは、起動の台本（run.sh の made）が書いた物を、そのまま読む", Sent, 1, () => World.Fixed == World.Fixed.ToLowerInvariant() && World.Fixed.Length == 64);
        Case("画面のコマが動いている間、1分ごとに「動いている」の印を書き直す（番を1時間待つ間も）", A("1時間おいて押す"), Sent, 1, () => Turns == 1, () => World.Watch = true); World.New(); World.Go("届いた後に落ちる"); World.Watch = true; World.Go(); Check("　読むだけの段でも、同じ", Sent, 1);

        // 印の表を、起動の台本が間違えた時にも守る
        World.New(); World.Go(); World.Session(false); Check("送信済みの後に、番の段を始めても、番を出さない", No, 1, () => Turns == 1 && World.Presses == 1); World.Session(true); Check("送信済みの後に、読むだけの段を始めても、何もしない", No, 1);
        World.New(); World.Go("窓の間に落ちる"); var dry = World.Dry; World.Session(false); Check("成否が分からない間に、番の段を始めても、番を出さない（印を見て、すぐ止まる。本人を呼ぶ前の確かめも始めない）", Ask, 0, () => Turns == 1 && Left && World.Dry == dry && World.End.Contains("先に、読むだけの段で確かめる")); World.New(); World.Session(true); Check("確かめる送信が無いのに、読むだけの段を始めても、何もしない", No, 0);
    }
    static string Made() // 起動の台本の made を、そのまま動かした答え
    {
        var p = System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("bash", "\"" + Environment.GetEnvironmentVariable("MADE") + "\" . " + World.Folder + " " + World.At) { RedirectStandardOutput = true, UseShellExecute = false }); var s = p.StandardOutput.ReadToEnd().Trim(); p.WaitForExit(); return s;
    }
    static void Results() // 12節の「読んだ結果」の表の、全部の行。権利の確認の間に落ちた所から、印と VRChat の側を行の通りにして、読むだけの段を流す
    {
        foreach (var pressed in new[] { false, true }) foreach (var id in new[] { false, true }) foreach (var state in id ? new[] { "無い", "消した物", "予約中", "作者が違う", "本人の物" } : new[] { "—" }) foreach (var extra in new[] { false, true }) foreach (var started in id ? new[] { false, true } : new[] { false })
        {
            World.New(); World.Go("窓の間に落ちる"); var made = World.Made.Single(); if (!pressed) World.Drop("pressed"); if (!id) { World.Drop("id"); World.Server.Remove(made.Id); }
            if (state == "無い") World.Server.Remove(made.Id); else if (state == "消した物") made.Release = "hidden"; else if (state != "予約中" && id) { made.Pending = false; made.FileId = "file_" + made.Id.Substring(5); made.Files.Add("md5"); made.Version = 1; made.Cover = "この体の表紙"; made.Bundle = World.Color + "|" + made.Id; if (state == "作者が違う") made.Author = "usr_x"; if (state == "本人の物") File.WriteAllText(World.At, World.Inspected); } // 場面には、まだ新しい ID が無い
            if (extra) World.Server[World.Extra] = new Remote { Id = World.Extra, Name = "控えに無い体", FileId = "file_x" }; World.Agreed = 1; if (started) World.Put("started", "x"); World.Go();
            var gone = id ? state == "無い" || state == "消した物" : !pressed; var want = state == "本人の物" ? extra ? Ask : Sent : gone && !extra && !started ? None : Ask; var name = "読んだ結果の表: 押した=" + (pressed ? "ある" : "無い") + " 控え=" + (id ? "ある" : "無い") + " 読むと=" + state + " 控えに無いアバター=" + (extra ? "ある" : "無い") + " 送り始めた=" + (started ? "ある" : "無い");
            Ok(name + " → " + want, World.End.StartsWith(want) && Turns == 1 && (want == None ? Clear : state == "本人の物" ? World.Text("result").StartsWith(extra ? "check\t" : "ok\t") && File.ReadAllText(World.At) == World.Inspected + made.Id + "\n" : Left) && World.Wrongs.Count == 0, World.Wrongs.FirstOrDefault() ?? "");
        }
    }
    static void More() // 表の行の間を埋める物
    {
        Case("素早く2回押した: 2回目は効かない", A("二度押し"), Sent, 1, () => World.Presses == 1 && World.Reserved == 1); Case("番が来てすぐ押した", A("すぐ押す"), Sent, 1); Case("権利の確認を1時間読んでから OK", A(), Sent, 1, null, () => World.Slowly = 3600); Case("権利の確認が出てすぐ OK", A(), Sent, 1, null, () => World.Slowly = 0);
        Case("1時間たってから押した: 用意し直さず、そのまま押せる", A("1時間おいて押す"), Sent, 1, () => Turns == 1); Case("4時間たってから押した: 3時間で用意し直してある", A("4時間おいて押す"), Sent, 1, () => Turns == 2 && World.Presses == 1);
        Case("タブを替えて戻ってから押した: 名前と表紙は入ったまま", A("タブを替えて押す"), Sent, 1, () => Turns == 1); Case("番の間に、別のタブを2分見て戻った: そのまま押せる", A("別のタブを2分見てから押す"), Sent, 1, () => Turns == 1);
        Case("案内を閉じた: 送らずに終わる", A("案内を閉じる"), Later, 0, () => Clear); Case("SDK の窓を閉じた: 送らずに終わる", A("SDK の窓を閉じる"), Later, 0, () => Clear); Case("番の間に、設定が外された: 送らずに終わる", A("設定が外される"), Later, 0, () => Clear);
        Case("押した後に、案内を閉じた: 途中では止めない", A("窓の間に案内を閉じる"), Sent, 1); Case("押した後に、設定が外された: 途中では止めない", A("窓の間に設定が外される"), Sent, 1); Case("× で閉じた後に案内も閉じた: 番へ戻らずに終わる", A("窓でやめて案内も閉じる"), Later, 0, () => Turns == 1 && Clear);
        Case("場面を直したのと同時に押した: 書き出しの前に止まり、用意し直す", A("場面を直して押す"), Sent, 1, () => World.Presses == 2 && World.Exports == 2); Case("場面を直して保存した: 書き出しの前に止まり、検査した時の中身へ戻す", A("場面を直して保存する"), Sent, 1, () => World.Exports == 2); Case("権利の確認の窓が出ている間に、場面を直して保存した: 同じ", A("窓の間に場面を直して保存する"), Sent, 1, () => World.Exports == 2 && World.Reserved == 2);
        Case("権利の確認の窓が出ている間に、材質のファイルが変わった: 書き出しの前に止まり、送らずに終わる", A("窓の間に色を直す"), No, 0, () => World.Exports == 1 && Clear); Case("書き出しに失敗した直後に、本人が場面を直して保存した: 検査した時の中身へ戻す", A("書き出し失敗の後に直して保存"), Sent, 1);
        Case("名前を書き換えたのと同時に押した: 書き出しの前に止まり、用意し直す", A("名前を書き換えて押す"), Sent, 1, () => World.Presses == 2 && World.Exports == 2); Case("説明を書いたのと同時に押した: 同じ", A("説明を書いて押す"), Sent, 1, () => World.Presses == 2 && World.Exports == 2); Case("公開にしたのと同時に押した: 同じ", A("公開にして押す"), Sent, 1, () => World.Presses == 2 && World.Exports == 2);
        Case("公開にした: その間は押せない。用意し直すと private に戻る", A("公開にする"), Sent, 1, () => World.Presses == 1); Case("警告の印を付けた: その間は押せない。用意し直すと外れる", A("警告の印を付ける"), Sent, 1, () => World.Presses == 1); Case("何かの拍子に機種が2つになって押した: 書き出しの前に止まり、直らないので送らずに終わる", A("機種を足して押す"), No, 0, () => World.Exports == 1 && Clear);
        Case("5回続けて使えなかった: 送らずに終わる", Enumerable.Repeat("名前を書き換えて押す", 9).ToArray(), No, 0, () => World.Presses == 5 && Clear); Case("本人が6回 × で閉じても、番は続く", Enumerable.Repeat("窓でやめる", 6).ToArray(), Sent, 1, () => World.Presses == 7 && World.Reserved == 7);
        Case("押す前に、場面に26版の ID が入った: 外して、用意し直す", A("場面に26版の ID が入る"), Sent, 1, () => World.Presses == 1 && Turns == 2); Case("押す前に、場面に知らない ID が入った: 予約した物ではないので、外して用意し直す", A("場面に知らない ID が入る"), Sent, 1, () => World.Presses == 1 && Turns == 2); Case("押す前に、場面に壊れた ID が入った: 同じ", A("場面に壊れた ID が入る"), Sent, 1, () => World.Presses == 1 && Turns == 2);
        Case("26版の ID が入ったのと同時に押した（SDK は押した瞬間に ID を読むので、26版の更新だと思う）: ID を外し、書き出しの前に止まる。予約が無いので、要確認", A("26版の ID が入ったのと同時に押す"), Ask, 0, () => World.Exports == 1 && World.Tried == 0 && Left); Case("× で閉じたのと同時に、場面の ID が26版の物になった: 予約した ID へ戻してから、SDK が予約だけを消す", A("窓の間に26版の ID が入り、やめる"), Sent, 1, () => World.Reserved == 2);
        Case("番を待つ間に、ログインが切れた: 押せなくして、送らずに終わる", A("ログインが切れる"), No, 0, () => World.Presses == 0 && Clear);

        // VRChat の側
        Case("VRChat が予約を断った: SDK は何も知らせないので、180秒で読み、要確認", A("予約を断られる"), Ask, 0, () => Left && World.Made.Length == 0); Case("SDK が、予約を消せなかった: 空の予約が残る。要確認", A("窓でやめて、消せない"), Ask, 0, () => World.Made.Length == 1); Case("書き出しに失敗して、SDK が予約を消せなかった: 同じ", A("書き出し失敗して、消せない"), Ask, 0, () => World.Made.Length == 1);
        foreach (var listed in new[] { false, true }) foreach (var hides in new[] { false, true }) foreach (var stale in new[] { 0, 60, 7200 }) Case("× の後にもう一度押した（予約中の物が一覧に" + (listed ? "出る" : "出ない") + "、消すと" + (hides ? "番号だけ残る" : "無くなる") + "、一覧に " + stale + "秒 残る）: 1体だけ増える", A("窓でやめる"), Sent, 1, () => World.Reserved == 2, () => { World.PendingListed = listed; World.Hides = hides; World.StaleFor = stale; });
        Case("前に消した同じ名前の物が、番号だけ残っている: じゃまにならない", A(), Sent, 1, null, () => World.Server[World.Extra] = new Remote { Id = World.Extra, Name = World.Title, Release = "hidden", FileId = "" });
        Case("届いたが返事が無い: 読んで、送信済みと決める", A("返事が無い"), Sent, 1); Case("遅れて届いた: 90秒まで読み直して、送信済みと決める", A("遅れて届く"), Sent, 1); Case("終わりの知らせが無い: 30分で要確認", A("返らない"), Ask, 0, () => Left && Clock.Now - World.PressedAt > 1800); Case("書き出せたが大きすぎて送れない: 予約だけが残る。要確認", A("大きすぎる"), Ask, 0, () => World.Made.Length == 1);
        Case("書き出した物と違う中身が届いた: 送信済みだが、要確認", A("違う物が届く"), Ask, 1); Case("公開で届いた: 送信済みだが、要確認", A("公開で届く"), Ask, 1); Case("送る間に、台帳の体が公開になった: 送信済みだが、要確認", A("前の体が公開になる"), Ask, 1); Case("送る間に、ほかの体の名前が変わった: 送信済みだが、要確認", A("ほかの体の名前が変わる"), Ask, 1); Case("送る間に、ほかの体が増えた: 送信済みだが、要確認", A("ほかの体が増える"), Ask, 1);
        Case("届いた物の md5 が読めない: ほかの事だけで決めて、そう書く", A(), Sent, 1, () => World.End.Contains("md5 は比べられなかった"), () => World.NoPrint = true); Case("届いた後に、4回続けて VRChat を読めない: 間をあけて読み直す", A("届いた後に4回つながらない"), Sent, 1); Case("届いた後に、ずっと VRChat を読めない: 要確認", A("届いた後にずっとつながらない"), Ask, 1, () => Left); World.Go(); Check("　次に頼むと読むだけで、送信済みと分かる", Sent, 1, () => Turns == 1);
        Case("読むだけの段で、別の人がログインしている", A("届いた後に落ちる"), "落ちた", 1); World.Account = "usr_x"; World.Go(); Check("　無いとは決めない。要確認のまま", Ask, 1, () => Left); World.Account = World.Me; World.Go(); Check("　本人に戻ると、送信済みと分かる", Sent, 1);

        // 遅れて届く物
        { var m = new AddMarks("o/marks"); var all = new[] { "sending", "pressed", "id", "ids", "print" }; foreach (var n in all) m.Put(n, n == "id" ? World.Extra : n == "ids" ? World.Stranger : n); m.Clear(); var none = !all.Any(m.Has); m.Put("id", World.Ledger[0]); m.Clear(); m.Back(World.Stranger); Ok("よけた回の印は、そのまま元へ戻る（ほかの回の物は、よけたまま）", none && all.All(m.Has) && m.Read("id") == World.Extra && m.Read("ids") == World.Stranger && m.Read("pressed") == "pressed" && m.Read("print") == "print" && m.Gone().Single() == World.Ledger[0], ""); }
        Case("書き出せた時に、「送り始めた」の印を1回書けなかった: 中身は送らない。SDK が予約を消す。用意し直し、次に押すと送られる。増えるのは1体", A("「送り始めた」の印を1回書けない"), Sent, 1, () => Turns == 2 && World.Presses == 2 && World.Reserved == 2 && World.Puts == 1 && Said("「送り始めた」の印を書けない"));
        Case("　ずっと書けない（送っていたら、届いた所で Unity が落ち、20分見えなかった時）: 5回で終わる。何も増えていない", A("届いた後に落ちて、20分見えない"), No, 0, () => Clear && World.Presses == 5 && World.Reserved == 5 && World.Puts == 0, () => World.Block("started")); World.Unblock("started"); World.Go(); Check("　書けるようになった後に頼むと、送られる。増えるのは1体", Sent, 1, () => World.Puts == 1);
        Case("書き出せた直後（中身を送る前）に、場面の ID が26版の物になった: 止まる。SDK が、いま予約した物だけを消す。「送り始めた」の印も外し、番へ戻る", A("書き出せた直後に26版の ID が入る", "窓でやめる", "あとにする"), Later, 0, () => Turns == 3 && World.Reserved == 2 && World.Puts == 0 && Clear);
        Case("中身を送り始めた後に、20分見えない: 「無い」と決めない", A("届くが20分見えない"), Ask, 1, () => Left && Turns == 1 && World.End.Contains("見えない"));

        // 書き出しの試しと、検査
        foreach (var late in new[] { 100, 1500, 12000 }) Case("写しの ID が「無い」と返るまで " + late + " ミリ秒: 返るまで待ってから書き出しを試す", A(), Sent, 1, () => World.Dry == 1 && !Said("もう一度試します"), () => World.Late = late);
        Case("書き出しの試しが2回止まった: 3回目で通る。本人を呼ぶのは、その後", A(), Sent, 1, () => World.Dry == 3 && World.Log.FindIndex(l => l.StartsWith("本人の操作待ち")) > World.Log.FindLastIndex(l => l.Contains("もう一度試します")), () => World.DryBad = 2); Case("書き出しの試しが3回とも止まった: 番を出さない", A(), No, 0, () => Turns == 0 && World.Dry == 3, () => World.DryBad = 3);
        Case("場面を開いただけで「直された」印が付く（中身は同じ）: 保存して見比べ、そのまま番を出す", A(), Sent, 1, () => Turns == 1 && World.Presses == 1, () => { World.Sooty = true; File.WriteAllText(World.At, World.Inspected + "\n"); }); // 代役の保存は、ID の行をいつも書く。初めからその形にしておく
        Case("　開いて保存するたびに、Unity が同じ行を付ける: 1回だけ用意し直す。戻しても同じ直り方なので、そのまま使う", A(), Sent, 1, () => Turns == 2 && World.Presses == 1 && World.Reserved == 1 && File.ReadAllText(World.At).StartsWith(World.Inspected + World.Real[0].Id + "\n"), () => World.Sooty = World.SceneGrows = true);
        Case("検査に不合格がある: 番を出さない", A(), No, 0, () => Turns == 0, () => World.Bad = 1); Case("検査のたびに中身が変わる: 番を出さない", A(), No, 0, () => Turns == 0, () => World.Restless = true);
        foreach (var (what, text) in new[] { ("ID がもう入っている", World.Inspected + World.Ledger[0] + "\n"), ("アバターの名前が違う", "HitohakoTaiso5\n") }) Case("場面の" + what + ": 番を出さない", A(), No, 0, () => Turns == 0, () => File.WriteAllText(World.At, text)); Case("一式の札が、計画と違う: 番を出さない", A(), No, 0, () => Turns == 0, () => File.WriteAllText(World.Folder + "/series.json", "{\"series\":\"hitohako-taiso\",\"set\":\"taiso\",\"revision\":1}")); Case("表紙の絵が無い: 番を出さない", A(), No, 0, () => Turns == 0, () => World.NoCover = true);
        foreach (var (what, key, value) in new (string, string, object)[] { ("変えない体が無い", "keep", new string[0]), ("変えない体の ID の形が違う", "keep", new[] { "avtr_1/ひとはこ 第26版/s0" }), ("変えない体の ID が重なる", "keep", new[] { World.Ledger[0] + "/a/s0", World.Ledger[0] + "/b/s1" }), ("変えない体と同じ名前", "keep", new[] { World.Ledger[0] + "/" + World.Title + "/s0" }), ("変えない体と同じシリーズ", "keep", new[] { World.Ledger[0] + "/ひとはこ 第26版/hitohako-kunren" }), ("送る名前が着の一覧と違う", "name", "ひとはこ 体操服 v5"), ("置き場所が着の一覧と違う", "folder", "Assets/HitohakoTaiso5"), ("場面が着の一覧と違う", "scene", "Assets/Scenes/HitohakoTaiso5.unity"), ("まとまりが違う", "set", "taiso"), ("番号の形が違う", "planId", "../x"), ("版が無い", "revision", 0), ("印の置き場所が違う", "state", "s") }) Case("計画の、" + what + ": 始めない", A(), No, 0, () => Turns == 0 && World.Exports == 0, () => World.Plans = new Dictionary<string, object> { { key, value } });
    }

    // 時をずらした物。押した後の、手続きと画面のコマの1つ1つの前で、1つだけ事を起こす。どこで起きても、守る事を守って終わる。その後で2回、頼み直す
    const string Veil = "届くが20分見えない"; // 見えるようになる所まで行くので、4回頼み直す
    static void Shift(int part, int parts)
    {
        int n = 0, sent = 0, k = 0; Action<string, Func<string[]>, Action, Action> all = (name, script, before, happen) =>
        {
            World.New(); before?.Invoke(); World.Go(script()); var beats = World.Beats; var bad = World.Safe(); if (bad != null) { Ok("ずらさない時 " + name, false, bad); return; }
            for (var i = 0; i <= beats; i++)
            {
                if (k++ % parts != part) continue; World.New(); before?.Invoke(); World.When(i, happen); World.Go(script()); bad = World.Safe(); for (var again = 0; again < (name.StartsWith(Veil) ? 4 : 2) && bad == null; again++) { var left = Left; var puts = World.Puts; World.Go(); bad = World.Safe() ?? (left && World.Puts != puts ? "成否が分からない間に送った" : null); } n++; sent += World.Real.Length; if (bad != null) { Ok("ずらした時 " + name + "（" + i + " / " + beats + " 番目）", false, bad); return; }
            }
        };
        foreach (var way in new[] { "押す", "窓でやめる", "書き出し失敗", "返事が無い", "途中で切れる", Veil }) foreach (var late in way == Veil ? new[] { false } : new[] { false, true })
        {
            Func<string[]> script = () => A(way); Action before = () => { World.UndoLate = late; World.PendingListed = late; World.Hides = late; };
            foreach (var (what, id) in new[] { ("空", ""), ("26版の ID", World.Ledger[0]), ("台帳に無い前からの ID", World.Others[0]), ("知らない ID", World.Stranger), ("壊れた ID", "avtr_x") }) all(way + " の間に、場面の ID が" + what + "になる", script, before, () => World.Write(id));
            foreach (var lands in new[] { false, true }) foreach (var (what, happen) in new (string, Action)[] { ("落ちる", World.FallNow), ("Unity が台本を読み直す", World.ReloadNow) }) all(way + " の間に、" + what + "（頼みが着" + (lands ? "いていた" : "かなかった") + "）", script, () => { before(); World.Lands = lands; }, happen);
            all(way + " の間に、場面を直す", script, before, World.EditNow); all(way + " の間に、SDK の窓を閉じる", script, before, World.CloseSdk); all(way + " の間に、案内を閉じる", script, before, World.CloseGuide); all(way + " の間に、別のタブを見る", script, before, World.LookAway); all(way + " の間に、設定が外される", script, before, () => World.Stop = true); all(way + " の間に、材質のファイルが変わる", script, before, World.Recolor);
        }
        for (var i = 0; i < 3 * 41; i++) if (k++ % parts == part) { World.New(); World.Slow = 172000 + i / 3 * 1000; World.Slowly = new[] { 0, 5, 40 }[i % 3]; World.Go(i % 2 == 0 ? "窓が遅い" : "予約が遅い"); var bad = World.Safe(); World.Go(); bad = bad ?? World.Safe(); n++; sent += World.Real.Length; if (bad != null) { Ok("窓か予約が " + World.Slow + " ミリ秒 遅れて、読むのに " + World.Slowly + "秒", false, bad); break; } } // SDK の通信は30秒で切れるので、本物では起きない
        for (var i = 0; i < 60; i++) if (k++ % parts == part) { World.New(); World.UndoLate = i % 2 == 0; World.Slowly = i / 10.0; World.Go(); var bad = World.Safe() ?? (World.End.StartsWith(Sent) && Turns == 1 ? null : "OK を押す時で、終わり方が変わる"); n++; sent += World.Real.Length; if (bad != null) { Ok("窓が出てから " + World.Slowly + "秒で OK", false, bad); break; } }
        Console.WriteLine("ずらし " + n + " 通り、送信済み " + sent + " 通り");
    }
    // 出来事の並び。どの順でも守る事を守り、終わる。続けて何回か、頼み直す
    static readonly string[] Acts = { "押す", "すぐ押す", "二度押し", "窓でやめる", "窓の間に落ちる", "窓の間に SDK の窓を閉じる", "窓の間に別のタブを見る", "窓の間に場面を直す", "窓の間に場面を直して保存する", "窓の間に色を直す", "窓の間に26版の ID が入る", "窓の間に26版の ID が入り、やめる", "窓の間に案内を閉じる", "窓の間に設定が外される", "窓でやめて案内も閉じる", "書き出し失敗", "書き出し失敗の後に直して保存", "場面を直す", "場面を直して押す", "場面を直して保存する", "名前を書き換える", "名前を書き換えて押す", "説明を書いて押す", "公開にする", "公開にして押す", "警告の印を付ける", "機種を足して押す", "タブを替えて押す", "別のタブを2分見てから押す", "あとにする", "案内を閉じる", "SDK の窓を閉じる", "設定が外される", "色を直して押す", "色を直して戻してから押す", "番の間に落ちる", "場面に26版の ID が入る", "場面に知らない ID が入る", "場面に壊れた ID が入る", "26版の ID が入ったのと同時に押す", "ログインが切れる", "予約を断られる", "予約の返事が無い", "予約が遅い", "窓が遅い", "窓でやめて、消せない", "書き出し失敗して、消せない", "VRChat に4回つながらない", "VRChat にずっとつながらない", "途中で切れる", "返らない", "成功と言うが届かない", "送信中に落ちる", "届いた後に落ちる", "違う物が届く", "公開で届く", "遅れて届く", "届くが1分見えない", "届くが3分見えない", "届くが20分見えない", "届いた後に落ちて、20分見えない", "返事が無い", "大きすぎる", "前の体の版が動く", "前の体の中身が変わる", "ほかの体が増える", "届いた後に4回つながらない", "届いた後にずっとつながらない", "4時間おいて押す", "番の間に読み直す", "窓の間に読み直す", "押してすぐ別のタブを見る", "押してすぐ別のタブを見て、窓でやめる", "前からの場面を開いて、Save Changes を押す", "別のタブを見る間に前からの場面を開き、戻って Save Changes を押す" };
    static readonly string[] Back = { "窓でやめる", "書き出し失敗", "場面を直す", "名前を書き換えて押す", "窓の間に場面を直す", "色を直して戻してから押す", "公開にする" }; // 番へ戻る物。長い並びは、これを多めに選ぶ
    static void Every(int part, int parts)
    {
        var depth = int.Parse(Environment.GetEnvironmentVariable("DEPTH") ?? "2"); int n = 0, sent = 0, total = (int)Math.Pow(Acts.Length, depth), more = int.Parse(Environment.GetEnvironmentVariable("MORE") ?? "6000") / parts; var rest = new Random(part); string bad = null;
        for (var k = part; k < total + more * parts && bad == null; k += parts)
        {
            var s = new List<string>(); if (k < total) for (int i = 0, v = k; i < depth; i++, v /= Acts.Length) s.Add(Acts[v % Acts.Length]); else for (var i = 0; i < 7; i++) s.Add(rest.Next(5) < 2 ? Acts[rest.Next(Acts.Length)] : Back[rest.Next(Back.Length)]);
            World.New(); World.UndoLate = k % 2 == 0; World.PendingListed = k / 2 % 2 == 0; World.Hides = k / 4 % 2 == 0; World.StaleFor = k % 3 * 40; World.EchoFor = new[] { 0, 30, 0, 300, 0 }[k % 5]; World.EchoAfter = k / 5 % 3 * 100; World.Go(s.ToArray()); bad = World.Safe(); n++;
            for (var again = 0; again < 4 && bad == null; again++) { var left = Left; var puts = World.Puts; var tried = World.Tried; World.Go(); bad = World.Safe() ?? (left && (World.Puts != puts || World.Tried != tried) ? "成否が分からない間に、予約か送信をした" : null); }
            sent += World.Real.Length; if (bad != null) Ok("並び " + string.Join(" → ", s), false, bad);
        }
        Console.WriteLine("並び " + n + " 通り、送信済み " + sent + " 通り");
    }
    static int Main(string[] a)
    {
        int part = int.Parse(a[0]), parts = int.Parse(a[1]); World.Row = File.ReadAllLines(a[2]).Single(l => l.StartsWith("kunren\t"));
        if (part == 0) { Examples(); Results(); More(); Console.WriteLine("例 " + count + " 件"); } World.Fast = true; Every(part, parts); Shift(part, parts); return failed ? 1 : 0;
    }
}
