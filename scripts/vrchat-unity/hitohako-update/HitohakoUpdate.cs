// BOXP-1489: 本人が一度 OK した VRChat のアバターを、同じ ID のまま更新する時の「用意」と「見張り」と「結果の確かめ」。
// 仕様: Obsidian vault Projects/hitohako-3d/vrchat-update-spec.md。使い方は同じ場所の README.md。
// - この道具は送信を始めない。本人が公式 SDK の画面で Build & Publish を押す。権利の確認の窓にも触らない（同意の記録も読むだけ）。
// - 既存の ID を場面へ書くのは「用意」の時だけ。見張りの間は書き戻さない。SDK は、新しい予約で始めた送信に失敗すると、その時の「場面の ID」のアバターを消すため。
// - 書き出すのは決めた文だけ。作者の名前・メール・認証情報は書かない。
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Reflection; using System.Text; using System.Text.RegularExpressions; using System.Threading.Tasks;
using UnityEditor; using UnityEditor.SceneManagement; using UnityEngine; using UnityEngine.UIElements;
using VRC.Core; using VRC.SDK3A.Editor; using VRC.SDK3A.Editor.Elements; using VRC.SDK3.Avatars.Components; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api;

public static class HitohakoUpdate
{
    const string Menu = "ひとはこの更新/", PlanPath = "Assets/HitohakoUpdate/update.json", Armed = "hitohakoUpdate.armed", Consent = "VRCSdkControlPanel.CopyrightAgreement.ContentList";
    static UpdateGuard guard; static object watched; static UpdatePlan plan; static UpdatePlan waiting; static bool busy, looked; static double next;

    static string Dir { get { return Path.Combine(plan.state, plan.planId); } }
    static void Say(string s) { Directory.CreateDirectory(Dir); File.AppendAllText(Path.Combine(Dir, "progress.txt"), DateTime.UtcNow.ToString("o") + " " + s.Replace("\n", " ") + "\n"); Debug.Log("ひとはこの更新: " + s); }
    static void Tell(string s) { Say(s); EditorUtility.DisplayDialog("ひとはこの更新", s, "閉じる"); }
    static UpdatePlan Load() { var p = JsonUtility.FromJson<UpdatePlan>(File.ReadAllText(PlanPath)); var bad = UpdateRules.BadPlan(p); if (bad != null) throw new Exception(bad); return p; }
    static PipelineManager Only()
    {
        var all = Resources.FindObjectsOfTypeAll<PipelineManager>().Where(p => p.gameObject.scene.IsValid() && !EditorUtility.IsPersistent(p)).ToArray(); if (all.Length != 1) throw new Exception("場面のアバターが1つでない（" + all.Length + "）"); return all[0];
    }

    [MenuItem(Menu + "1. 用意して確かめる（送信はしません）", false, 1)] static void PrepareMenu() { Run(Prepare); }
    [MenuItem(Menu + "2. 結果を確かめる（読むだけ）", false, 2)] static void VerifyMenu() { Run(Verify); }
    [MenuItem(Menu + "3. 見張りをやめる", false, 3)] static void StopMenu()
    {
        if (guard != null && (guard.Keep || Asking())) { EditorUtility.DisplayDialog("ひとはこの更新", "送信の途中か、前の送信の結果が分からないので、見張りを続けます。", "閉じる"); return; }
        Disarm();
    }
    static async void Run(Func<Task> f)
    {
        if (busy) return; busy = true;
        try { plan = Load(); if (SessionState.GetString(Armed, plan.planId) != plan.planId) { if (guard != null && guard.Keep) throw new Exception("前の計画の送信が途中か、結果が分からないままです"); Disarm(); } await f(); } catch (Exception e) { var why = "止まりました: " + Clean(e.Message); if (plan != null) Tell(why); else EditorUtility.DisplayDialog("ひとはこの更新", why, "閉じる"); }
        finally { busy = false; }
    }
    static string Clean(string s) { return Regex.Replace(s ?? "", @"[\w.+-]+@[\w.-]+|authcookie\S*|https?://\S+|usr_\S+|[A-Za-z0-9+/=_]{40,}", "<…>").Replace("\n", " "); }

    static async Task Prepare()
    {
        var stop = UpdateRules.Before(new FileMarks(Dir), guard, Asking()); if (stop != null) throw new Exception(stop); // 断る時は、今の見張りを外さない
        Disarm();
        for (var i = 0; i < EditorSceneManager.sceneCount; i++) if (EditorSceneManager.GetSceneAt(i).isDirty) throw new Exception("保存していない場面があります。保存するか閉じてから、もう一度選んでください"); // 本人の編集を捨てない
        var label = JsonUtility.FromJson<UpdateLabel>(File.ReadAllText(plan.folder + "/series.json")); stop = UpdateRules.WrongKit(plan, label); if (stop != null) throw new Exception(stop);
        EditorSceneManager.OpenScene(plan.scene); var pipe = Only(); var go = pipe.gameObject;
        var skins = go.GetComponentsInChildren<SkinnedMeshRenderer>(true).Where(s => s.sharedMesh != null).ToArray(); if (skins.Length == 0 || !skins.Any(s => AssetDatabase.GetAssetPath(s.sharedMesh).StartsWith(plan.folder + "/", StringComparison.Ordinal))) throw new Exception("場面のアバターが、この版の一式から作られていない");
        var check = AppDomain.CurrentDomain.GetAssemblies().Select(a => a.GetType(plan.checker)).FirstOrDefault(t => t != null)?.GetMethod("Check", BindingFlags.Static | BindingFlags.Public, null, new[] { typeof(GameObject) }, null); if (check == null) throw new Exception("この版の検査の台本が見つからない: " + plan.checker);
        var bad = (int)check.Invoke(null, new object[] { go }); if (bad != 0) throw new Exception("この版の検査に不合格が " + bad + "件ある");
        if (!APIUser.IsLoggedIn || APIUser.CurrentUser == null) { Panel(); throw new Exception("VRChat のログインが切れています。VRChat SDK の画面でログインしてから、もう一度選んでください"); }
        if (!APIUser.CurrentUser.canPublishAvatars) throw new Exception("このアカウントはアバターを送れない");
        var mine = await Mine(); var now = await Remote(); stop = UpdateRules.WrongTarget(plan, now, APIUser.CurrentUser.id, pipe.blueprintId); if (stop != null) throw new Exception(stop);
        if (!mine.ContainsKey(plan.id)) throw new Exception("自分のアバターの一覧に、更新先が無い");
        // ここで初めて、場面へ更新先の ID を書く（組み立てた物は prefab の実体なので、記録しないと保存されない）
        if (pipe.blueprintId != plan.id) { pipe.blueprintId = plan.id; PrefabUtility.RecordPrefabInstancePropertyModifications(pipe); EditorUtility.SetDirty(pipe); EditorSceneManager.MarkSceneDirty(go.scene); if (!EditorSceneManager.SaveScene(go.scene) || !File.ReadAllText(plan.scene).Contains(plan.id)) throw new Exception("場面に更新先の ID を保存できない"); }
        File.WriteAllLines(Path.Combine(Dir, "before.list"), mine.Values); File.WriteAllText(Path.Combine(Dir, "before.json"), JsonUtility.ToJson(now));
        var panel = Panel(); var shown = go.GetComponent<VRCAvatarDescriptor>();
        for (var n = 0; ; n++) { if (n >= 60) throw new Exception("SDK の画面が、用意した場面に替わらない"); if (panel.rootVisualElement.Q<AvatarSelector>()?.SelectedAvatar == shown && Builder() != null && UpdateGuard.Live(Builder())) break; await Task.Delay(1000); }
        await Task.Delay(3000); if (pipe.blueprintId != plan.id) throw new Exception("SDK の画面が場面の ID を消した（更新先を読めていない）。Build & Publish は押さないでください");
        SessionState.SetString(Armed, plan.planId); Attach();
        var asked = (SessionState.GetString(Consent, "") ?? "").Split(';').Contains(plan.id);
        Tell("用意ができました。「" + now.name + "」（いまの版 " + now.version + "）を、" + plan.series + " の第" + plan.revision + "版で更新します。\n\nVRChat SDK の画面で、機種が Windows だけなのを見て、Build & Publish を押してください。\n" + (asked ? "この Unity では OK 済みなので、権利の確認の窓は出ない見込みです。" : "この Unity では初めてなので、権利の確認の窓が1回出ます。読んで、よければ OK を押してください。") + "\n終わったら「2. 結果を確かめる」を選んでください。");
    }

    static async Task Verify()
    {
        var marks = new FileMarks(Dir); var stop = UpdateRules.Reading(guard, Asking()); if (stop != null) throw new Exception(stop);
        if (marks.Has("result")) { marks.Restore(); Tell("もう確かめてあります: " + marks.Read("result").Replace("\t", " ")); return; }
        if (!File.Exists(Path.Combine(Dir, "before.json"))) throw new Exception("用意の記録が無い");
        if (!APIUser.IsLoggedIn || APIUser.CurrentUser == null) throw new Exception("VRChat のログインが切れています");
        var was = JsonUtility.FromJson<UpdateRemote>(File.ReadAllText(Path.Combine(Dir, "before.json"))); var old = File.ReadAllLines(Path.Combine(Dir, "before.list")).ToDictionary(l => l.Split('\t')[0]);
        var sent = marks.Has("sending"); var now = await Remote(); var r = UpdateRules.Judge(plan, was, now, old, await Mine(), APIUser.CurrentUser.id, sent, marks.Has("success"));
        if (r.Verdict == "unchanged" && sent) { Say("変わっていないように見えます。遅れて届く事があるので、90秒後にもう一度読みます"); await Task.Delay(90000); now = await Remote(); r = UpdateRules.Judge(plan, was, now, old, await Mine(), APIUser.CurrentUser.id, true, marks.Has("success")); }
        stop = UpdateRules.Reading(guard, Asking()) ?? (marks.Has("sending") != sent ? "読んでいる間に送信が始まりました。もう一度選んでください" : null); if (stop != null) throw new Exception(stop); // 読んでいる間に本人が押した分を、古い値で決めない
        var line = UpdateRules.Line(plan, now.name, r);
        if (r.Verdict == "ok" || r.Verdict == "unchanged") { marks.Put("result", line); marks.Restore(); Disarm(); waiting = null; } else marks.Write("result.txt", line); // 「要確認」は印を残す。次に選んでも読むだけで、送り直しは始められない
        Tell((r.Verdict == "ok" ? "更新できました。" : r.Verdict == "unchanged" ? "更新されていません（前のままです）。" : "要確認。もう一度送らないでください。") + r.Text);
    }

    // ---- 見張り
    [InitializeOnLoadMethod] static void Hook() { EditorApplication.update -= Tick; EditorApplication.update += Tick; }
    static void Tick()
    {
        var on = SessionState.GetString(Armed, ""); if (on == "") { Resume(); return; } if (EditorApplication.isCompiling || EditorApplication.isUpdating) return;
        try
        {
            if (guard != null) guard.Tick(); // 毎回見る（消えた ID が書き戻されるのを見逃さない）
            if (EditorApplication.timeSinceStartup < next) return; next = EditorApplication.timeSinceStartup + 1;
            if (plan == null) { plan = Load(); if (plan.planId != on) { Disarm(); return; } } // スクリプトの読み直しの後
            var b = Builder(); if (b != null && !ReferenceEquals(b, watched)) Attach(); // SDK の画面が作り直された
        }
        catch (Exception e) { Disarm(); Debug.LogError("ひとはこの更新: 見張りが止まりました。Build & Publish は押さないでください（" + Clean(e.Message) + "）"); }
    }
    // 送信の途中で Unity が落ちた後は、「用意」を選ばなくても見張りを付ける。結果を確かめるまで、押しても書き出しの前に止まる
    static void Resume()
    {
        if (busy || EditorApplication.isCompiling || EditorApplication.isUpdating || EditorApplication.timeSinceStartup < next) return; next = EditorApplication.timeSinceStartup + 1;
        try
        {
            if (!looked) { looked = true; if (File.Exists(PlanPath)) { var p = Load(); var m = new FileMarks(Path.Combine(p.state, p.planId)); if (m.Has("sending") && !m.Has("result")) waiting = p; } }
            if (waiting == null || EditorSceneManager.GetActiveScene().path != waiting.scene || Builder() == null) return;
            plan = waiting; Attach(); SessionState.SetString(Armed, plan.planId); Say("前の送信の結果が分からないので、見張りを付けました。「2. 結果を確かめる」を選んでください");
        }
        catch (Exception e) { waiting = null; Debug.LogError("ひとはこの更新: 前の送信の見張りを付けられません。Build & Publish は押さないでください（" + Clean(e.Message) + "）"); }
    }
    static void Attach()
    {
        var b = Builder(); if (b == null) throw new Exception("SDK の入口が取れない"); Unhook(); var pipe = Only(); var keep = pipe.gameObject;
        guard = new UpdateGuard(plan, new FileMarks(Dir), () => pipe == null ? "" : pipe.blueprintId, v => { if (pipe != null) pipe.blueprintId = v; }, guard, s => Say(s)); watched = b;
        b.OnSdkBuildStart += BuildStart; b.OnSdkBuildError += Failed; b.OnSdkUploadStart += UploadStart; b.OnSdkUploadError += Failed; b.OnSdkUploadSuccess += Success; b.OnSdkUploadFinish += Finish; b.OnSdkBuildFinish += BuildFinish; target = keep;
    }
    static GameObject target;
    static void BuildStart(object s, object go) { if (VRC_SdkBuilder.ActiveBuildType == VRC_SdkBuilder.BuildType.Publish) guard.BuildStart(ReferenceEquals(go, target) && target.scene.path == plan.scene); }
    static void UploadStart(object s, EventArgs e) { guard.UploadStart(); }
    static void Failed(object s, string why) { guard.Failed(); }
    static void Success(object s, string id) { guard.Success(id); }
    static void Finish(object s, string m) { guard.Finish(); }
    static void BuildFinish(object s, string m) { guard.BuildFinish(); }
    static void Unhook()
    {
        var b = watched as IVRCSdkAvatarBuilderApi; watched = null; if (b == null) return;
        b.OnSdkBuildStart -= BuildStart; b.OnSdkBuildError -= Failed; b.OnSdkUploadStart -= UploadStart; b.OnSdkUploadError -= Failed; b.OnSdkUploadSuccess -= Success; b.OnSdkUploadFinish -= Finish; b.OnSdkBuildFinish -= BuildFinish;
    }
    static void Disarm() { Unhook(); guard = null; SessionState.EraseString(Armed); }

    // ---- 読むだけ
    static EditorWindow Panel() { var w = EditorWindow.GetWindow(typeof(VRCSdkControlPanel), false, "VRChat SDK"); w.Show(); w.Focus(); return w; }
    static bool Asking() { var w = VRCSdkControlPanel.window; return w != null && w.rootVisualElement.Query<VRC.SDKBase.Editor.Elements.Modal>().ToList().Any(m => m.IsOpen); } // SDK の画面に窓が出ているか（読むだけ。押さない・閉じない）
    static IVRCSdkAvatarBuilderApi Builder() { return VRCSdkControlPanel.TryGetBuilder<IVRCSdkAvatarBuilderApi>(out var b) ? b : null; }
    static async Task<UpdateRemote> Remote()
    {
        VRCAvatar a; try { a = await VRCApi.GetAvatar(plan.id, true); } catch (ApiErrorException e) when (e.StatusCode == System.Net.HttpStatusCode.NotFound) { return new UpdateRemote(); }
        return new UpdateRemote { exists = true, id = a.ID, name = a.Name ?? "", author = a.AuthorId, release = a.ReleaseStatus, pending = a.PendingUpload, version = a.Version, updated = a.UpdatedAt.ToUniversalTime().ToString("o"), file = a.GetLatestAssetUrlForPlatform("standalonewindows") ?? "" };
    }
    static async Task<Dictionary<string, string>> Mine() // ID → 1行。全部の版・更新時刻・公開設定を比べるため
    {
        var found = new Dictionary<string, string>(); ApiCache.Clear();
        for (int page = 0, offset = 0; page < 100; page++)
        {
            var got = new TaskCompletionSource<List<ApiAvatar>>();
            ApiAvatar.FetchList((o, _) => got.TrySetResult(o.ToList()), e => got.TrySetException(new Exception("自分のアバターの一覧を読めない")), ApiAvatar.Owner.Mine, ApiAvatar.ReleaseStatus.All, null, 20, offset, ApiAvatar.SortHeading.None, ApiAvatar.SortOrder.Descending, null, null, true, false, null, false);
            if (await Task.WhenAny(got.Task, Task.Delay(60000)) != got.Task) throw new Exception("自分のアバターの一覧が返らない");
            var list = await got.Task; if (list.Count == 0) return found; offset += list.Count; var n = found.Count;
            foreach (var a in list) found[a.id] = string.Join("\t", new[] { a.id, a.version.ToString(), a.updated_at.ToUniversalTime().ToString("o"), a.releaseStatus, (a.name ?? "").Replace("\t", " ").Replace("\n", " ") });
            if (found.Count == n) throw new Exception("一覧の続きが進まない");
        }
        throw new Exception("一覧が長すぎる");
    }
}

// ==== ここから下は Unity に触らない（tests/vrchat-unity/hitohako-update-test.sh が、この部分だけを抜き出して試す）
[Serializable] public class UpdatePlan { public string planId, series, set, id, name, folder, scene, checker, state; public int revision; public string[] names; } // name: 送る前の今の名前。names: 送った後の名前として許す物
[Serializable] public class UpdateLabel { public string series, set; public int revision; }
[Serializable] public class UpdateRemote { public bool exists, pending; public string id, name, author, release, updated, file; public int version; }
public class UpdateResult { public string Verdict, Text; public UpdateResult(string v, string t) { Verdict = v; Text = t; } }
public interface IUpdateMarks { bool Has(string name); void Put(string name, string text); }
public class FileMarks : IUpdateMarks
{
    readonly string dir; public FileMarks(string dir) { this.dir = dir; Directory.CreateDirectory(dir); }
    public bool Has(string n) { return File.Exists(Path.Combine(dir, n)); }
    public string Read(string n) { return File.ReadAllText(Path.Combine(dir, n)).Trim(); }
    public void Put(string n, string text) { if (Has(n)) throw new IOException("印がもうある: " + n); Write(n + ".tmp", text); File.Move(Path.Combine(dir, n + ".tmp"), Path.Combine(dir, n)); } // 書き切ってから名前を付ける（途中で落ちた物を印と数えない）
    public void Write(string n, string text) { using (var f = new FileStream(Path.Combine(dir, n), FileMode.Create)) { var b = Encoding.UTF8.GetBytes(text + "\n"); f.Write(b, 0, b.Length); f.Flush(true); } }
    public void Restore() { Write("result.txt", Read("result")); } // 担当へ渡す結果のファイルは、いつでも印から作り直せる
}

public static class UpdateRules
{
    public static bool Good(string id) { return Regex.IsMatch(id ?? "", "^avtr_[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$"); }
    public static string BadPlan(UpdatePlan p)
    {
        if (p == null || !Regex.IsMatch(p.planId ?? "", "^[a-z0-9][a-z0-9-]{0,63}$")) return "計画の番号が読めない";
        if (!Good(p.id)) return "計画の更新先 ID の形が違う";
        if (string.IsNullOrEmpty(p.series) || string.IsNullOrEmpty(p.set) || p.revision <= 0 || string.IsNullOrEmpty(p.name) || p.names == null || !p.names.Contains(p.name) || string.IsNullOrEmpty(p.checker)) return "計画に足りない項目がある";
        if (!Regex.IsMatch(p.folder ?? "", "^Assets/[A-Za-z0-9_-]+$") || !Regex.IsMatch(p.scene ?? "", @"^Assets/[A-Za-z0-9_/-]+\.unity$") || !(p.state ?? "").StartsWith("/", StringComparison.Ordinal)) return "計画の置き場所が違う";
        return null;
    }
    // 担当へ渡す1行: 判定・計画・ID・VRChat で読んだ名前・文
    public static string Line(UpdatePlan p, string name, UpdateResult r) { return string.Join("\t", new[] { r.Verdict, p.planId, p.id, name ?? "", r.Text }.Select(s => Regex.Replace(s, @"[\t\r\n]", " "))); }
    // 用意も結果の確かめも、送信の途中と、SDK の窓が出ている間（asking）はしない
    public static string Reading(UpdateGuard now, bool asking)
    {
        if (now != null && now.Busy) return "まだ送信の途中です。終わってから、もう一度選んでください";
        return asking ? "VRChat SDK の画面に窓が出ています。先に、その窓を読んで選んでください" : null; // 権利の確認は書き出しより前に出るので、Busy では分からない
    }
    public static string Before(IUpdateMarks m, UpdateGuard now = null, bool asking = false) // now と asking は、用意をやり直す時だけ渡す
    {
        var wait = Reading(now, asking); if (wait != null) return wait;
        if (m.Has("sent") || m.Has("success") || m.Has("result")) return "この計画の分は、もう済んでいる";
        return m.Has("sending") ? "前の送信の結果が分からないまま。先に「2. 結果を確かめる」を選んでください（送り直しません）" : null;
    }
    public static string WrongKit(UpdatePlan p, UpdateLabel l)
    {
        if (l == null || l.series != p.series) return "一式のシリーズが、更新先と違う";
        if (l.set != p.set) return "一式の衣装のまとまりが、更新先と違う"; return l.revision != p.revision ? "一式の版が、計画と違う" : null;
    }
    public static string WrongTarget(UpdatePlan p, UpdateRemote r, string me, string sceneId)
    {
        if (!r.exists || r.id != p.id) return "更新先のアバターが VRChat に無い（新しくは作りません）";
        if (string.IsNullOrEmpty(me) || r.author != me) return "更新先の作者が、ログインしている人と違う";
        if (r.release != "private") return "更新先が非公開でない"; if (r.pending) return "更新先が予約だけの状態";
        if (r.name != p.name) return "更新先の名前が、台帳の今の名前と違う";
        if (string.IsNullOrEmpty(r.file)) return "更新先のいまのファイルが読めない";
        return string.IsNullOrWhiteSpace(sceneId) || sceneId == p.id ? null : "場面に別の ID が入っている";
    }
    // 送った後（または送ったか分からない時）に、読んだ値だけで決める。言い切れない時は「check」（要確認）
    public static UpdateResult Judge(UpdatePlan p, UpdateRemote was, UpdateRemote now, IDictionary<string, string> old, IDictionary<string, string> list, string me, bool sending, bool success)
    {
        var added = list.Keys.Except(old.Keys).Count(); var changed = old.Count(o => o.Key != p.id && (!list.TryGetValue(o.Key, out var l) || l != o.Value));
        var text = p.id + " 版 " + was.version + "→" + now.version + "、ほかの " + (old.Count - 1) + "体のうち変わった物 " + changed + "、増えた物 " + added; Func<string, UpdateResult> check = why => new UpdateResult("check", why + "。" + text);
        if (!now.exists || now.id != p.id) return check("更新先が読めない"); if (now.author != me) return check("作者が違う"); if (now.release != "private") return check("非公開でない"); if (now.pending) return check("予約だけの状態");
        if (added != 0) return check("アバターが増えている（重複のおそれ）"); if (changed != 0) return check("ほかのアバターが変わっている"); if (!p.names.Contains(now.name)) return check("名前が違う");
        if (string.IsNullOrEmpty(now.file)) return check("いまのファイルが読めない");
        if (now.file != was.file) return sending ? new UpdateResult("ok", text) : check("この道具の知らない更新が入っている");
        if (now.updated != was.updated || now.version != was.version || now.name != was.name) return check("情報だけが変わり、中身は前のまま"); // SDK は名前や絵を先に送る
        return success ? check("SDK は成功と言ったが、中身が前のまま") : new UpdateResult("unchanged", text);
    }
}

// 本人が Build & Publish を押してから終わるまでの見張り。止める時は例外を投げる（SDK の知らせの中で投げると、そこで送信が終わる）
public class UpdateGuard
{
    readonly UpdatePlan p; readonly IUpdateMarks m; readonly Func<string> read; readonly Action<string> write; readonly Action<string> say; bool broken; string reserved = ""; public bool Busy { get; private set; }
    public bool Keep { get { return Busy || (m.Has("sending") && !m.Has("result")); } } // 送信中か、成否が分からない間は、見張りを外さない
    public UpdateGuard(UpdatePlan p, IUpdateMarks m, Func<string> read, Action<string> write, UpdateGuard before, Action<string> say) { this.p = p; this.m = m; this.read = read; this.write = write; this.say = say; if (before != null) { broken = before.broken; reserved = before.reserved; Busy = before.Busy; } }
    public static bool Live(object builder) // SDK の画面が、アバターを読み終えているか（読むだけ）
    {
        for (var t = builder.GetType(); t != null; t = t.BaseType) { var ui = t.GetProperty("UiEnabled", BindingFlags.NonPublic | BindingFlags.Instance | BindingFlags.DeclaredOnly); if (ui != null) return (bool)ui.GetValue(builder); } throw new Exception("SDK の画面の様子を読む所が見つからない");
    }
    // 一度でも ID が外れたら、この用意は使えない。外れた後に更新先の ID が戻っていたら、消されないように外す
    public void Tick()
    {
        var id = read() ?? "";
        if (id != p.id) { if (!broken) { broken = true; say("場面の ID が外れました。Build & Publish は押さないで、「1. 用意して確かめる」からやり直してください"); } if (id != "") reserved = id; }
        else if (broken) write(reserved);
    }
    void Stop(string why) { say("止めました: " + why); throw new Exception(why); }
    void Check() { Tick(); if (broken) Stop("場面の ID が更新先と違う"); var b = UpdateRules.Before(m); if (b != null) Stop(b); }
    public void BuildStart(bool sameTarget) { Tick(); if (!sameTarget) Stop("用意した物と違うアバターを送ろうとしている"); Check(); Busy = true; }
    public void UploadStart() { Check(); m.Put("sending", DateTime.UtcNow.ToString("o")); Busy = true; say("更新を送り始めました"); } // 印を書けなければ例外になり、送られない
    public void Failed() { Tick(); say("SDK が途中で止まりました。"+ (m.Has("sending") ? "「2. 結果を確かめる」を選んでください" : "まだ送っていません")); }
    public void Success(string id) { if (id == p.id && m.Has("sending") && !m.Has("success")) { m.Put("success", id); say("SDK が成功と知らせました。「2. 結果を確かめる」を選んでください"); } }
    public void BuildFinish() { if (!m.Has("sending")) Busy = false; }
    public void Finish() { Busy = false; }
}
