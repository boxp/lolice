// BOXP-1489: 本人が一度 OK した VRChat のアバターを、同じ ID のまま更新する時の「用意」と「見張り」と「結果の確かめ」。
// 仕様: Obsidian vault Projects/hitohako-3d/vrchat-update-spec.md。使い方は同じ場所の README.md。何体かを続けて行う進行役と案内の窓は HitohakoLine.cs（8節）。
// - この道具は送信を始めない。本人が公式 SDK の画面で Build & Publish を押す。権利の確認の窓にも触らない（同意の記録も読むだけ）。
// - 既存の ID を場面へ書くのは「用意」の時だけ。見張りの間は書き戻さない。SDK は、新しい予約で始めた送信に失敗すると、その時の「場面の ID」のアバターを消すため。
// - 書き出すのは決めた文だけ。作者の名前・メール・認証情報は書かない。
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Reflection; using System.Security.Cryptography; using System.Text; using System.Text.RegularExpressions; using System.Threading.Tasks;
using UnityEditor; using UnityEditor.SceneManagement; using UnityEngine; using UnityEngine.UIElements;
using VRC.Core; using VRC.SDK3A.Editor; using VRC.SDK3A.Editor.Elements; using VRC.SDK3.Avatars.Components; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api; using VRC.SDKBase.Editor.Elements;

public static class HitohakoUpdate
{
    const string Menu = "ひとはこの更新/", PlanPath = "Assets/HitohakoUpdate/update.json", Armed = "hitohakoUpdate.armed", Consent = "VRCSdkControlPanel.CopyrightAgreement.ContentList";
    static UpdateGuard guard; static object watched; static UpdatePlan plan; static UpdatePlan waiting; static bool busy, looked; static double next;

    static string Dir { get { return Path.Combine(plan.state, plan.planId); } }
    static void Say(string s) { Directory.CreateDirectory(Dir); File.AppendAllText(Path.Combine(Dir, "progress.txt"), DateTime.UtcNow.ToString("o") + " " + s.Replace("\n", " ") + "\n"); Debug.Log("ひとはこの更新: " + s); if (Echo != null) Echo(s); }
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
        if (held) return; if (guard != null && (guard.Keep || Asking())) { EditorUtility.DisplayDialog("ひとはこの更新", "送信の途中か、前の送信の結果が分からないので、見張りを続けます。", "閉じる"); return; }
        Disarm();
    }
    static async void Run(Func<Task> f)
    {
        if (busy) return; busy = true;
        try { plan = Load(); if (SessionState.GetString(Armed, plan.planId) != plan.planId) { if (guard != null && guard.Keep) throw new Exception("前の計画の送信が途中か、結果が分からないままです"); Disarm(); } await f(); } catch (Exception e) { var why = "止まりました: " + Clean(e.Message); if (plan != null) Tell(why); else EditorUtility.DisplayDialog("ひとはこの更新", why, "閉じる"); }
        finally { busy = false; }
    }
    internal static string Clean(string s) { return Regex.Replace(s ?? "", @"[\w.+-]+@[\w.-]+|authcookie\S*|https?://\S+|usr_\S+|[A-Za-z0-9+/=_]{40,}", "<…>").Replace("\n", " "); }

    static async Task Prepare()
    {
        for (var i = 0; i < EditorSceneManager.sceneCount; i++) if (EditorSceneManager.GetSceneAt(i).isDirty) throw new Exception("保存していない場面があります。保存するか閉じてから、もう一度選んでください"); // 本人の編集を捨てない
        var now = await Ready(); var asked = (SessionState.GetString(Consent, "") ?? "").Split(';').Contains(plan.id);
        Tell("用意ができました。「" + now.name + "」（いまの版 " + now.version + "）を、" + plan.series + " の第" + plan.revision + "版で更新します。\n\nVRChat SDK の画面で、機種が Windows だけなのを見て、Build & Publish を押してください。\n" + (asked ? "この Unity では OK 済みなので、権利の確認の窓は出ない見込みです。" : "この Unity では初めてなので、権利の確認の窓が1回出ます。読んで、よければ OK を押してください。") + "\n終わったら「2. 結果を確かめる」を選んでください。");
    }
    static async Task Verify()
    {
        var done = new FileMarks(Dir).Has("result"); var r = await Read(); if (!done) waiting = null;
        Tell((done ? "もう確かめてあります: " : "") + (r.Verdict == "ok" ? "更新できました。" : r.Verdict == "unchanged" ? "更新されていません（前のままです）。" : "要確認。もう一度送らないでください。") + r.Text);
    }

    // ---- 用意。メニューと、続けて更新する道具（HitohakoLine.cs）が同じ物を使う
    static string cover; static bool alike; static ICollection<string> line = new string[0]; static Func<string> changed; // 続けて更新する時だけ: 送る表紙・それが、いま VRChat にある物と同じ絵か（同じなら渡さない）・この回の全部の ID・検査の後に中身が変わっていないか（変わっていたら、その文）
    internal static Action<string> Echo; // 続けて更新する時の、経過の写し先
    internal static UpdateGuard Guard { get { return guard; } }
    internal static void Use(UpdatePlan p, string picture, ICollection<string> ids, Func<string> same) { var bad = UpdateRules.BadPlan(p); if (bad != null) throw new Exception(bad); plan = p; cover = picture; alike = false; line = ids; changed = same; }

    class Found { public UpdateRemote Now; public Dictionary<string, string> Mine; public PipelineManager Pipe; }
    static async Task<Found> Look() // 場面を開いて、送る物と送り先を確かめる。何も書かない
    {
        var stop = UpdateRules.Before(new FileMarks(Dir), guard, Asking()); if (stop != null) throw new Exception(stop); // 断る時は、今の見張りを外さない
        Disarm(); var sdk = Builder(); if (sdk != null && (sdk.BuildState != SdkBuildState.Idle || sdk.UploadState != SdkUploadState.Idle)) throw new Exception("SDK の画面が、ほかの書き出しか送信をしている");
        var label = JsonUtility.FromJson<UpdateLabel>(File.ReadAllText(plan.folder + "/series.json")); stop = UpdateRules.WrongKit(plan, label); if (stop != null) throw new Exception(stop);
        EditorSceneManager.OpenScene(plan.scene); var go = Only().gameObject;
        var skins = go.GetComponentsInChildren<SkinnedMeshRenderer>(true).Where(s => s.sharedMesh != null).ToArray(); if (skins.Length == 0 || !skins.Any(s => AssetDatabase.GetAssetPath(s.sharedMesh).StartsWith(plan.folder + "/", StringComparison.Ordinal))) throw new Exception("場面のアバターが、この版の一式から作られていない");
        var check = AppDomain.CurrentDomain.GetAssemblies().Select(a => a.GetType(plan.checker)).FirstOrDefault(t => t != null)?.GetMethod("Check", BindingFlags.Static | BindingFlags.Public, null, new[] { typeof(GameObject) }, null); if (check == null) throw new Exception("この版の検査の台本が見つからない: " + plan.checker);
        var bad = (int)check.Invoke(null, new object[] { go }); if (bad != 0) throw new Exception("この版の検査に不合格が " + bad + "件ある");
        var pipe = Fresh(); // 検査や本人が場面に触っていても、送る物に残さない
        if (!APIUser.IsLoggedIn || APIUser.CurrentUser == null) { Panel(); throw new Exception("VRChat のログインが切れています。VRChat SDK の画面でログインしてから、もう一度選んでください"); }
        if (!APIUser.CurrentUser.canPublishAvatars) throw new Exception("このアカウントはアバターを送れない");
        var mine = await Mine(); var now = await Remote(); stop = UpdateRules.WrongTarget(plan, now, APIUser.CurrentUser.id, pipe.blueprintId); if (stop != null) throw new Exception(stop);
        if (!mine.ContainsKey(plan.id)) throw new Exception("自分のアバターの一覧に、更新先が無い"); alike = await Same(now.image); return new Found { Now = now, Mine = mine, Pipe = pipe };
    }
    static async Task<bool> Same(string url) // この版の表紙が、アバターがいま使っている表紙（url）と同じ絵か。同じ絵を渡すと、SDK は名前を変えた後に「もう送ってある」と断って、中身を送らずに止まる。SDK が送る前にするのと同じ切り抜きをしてから、VRChat の記録と比べる。記録を読めない時は、例外のまま止まる（まだ何も送っていない）
    {
        if (cover == null || UpdateRules.FileId(url) == "") return false; var there = await VRCApi.Get<VRCFile>("file/" + UpdateRules.FileId(url), forceRefresh: true); there.Versions = (there.Versions ?? new List<VRCFile.VersionEntry>()).ToList();
        var crop = typeof(VRC.SDKBase.VRC_EditorTools).GetMethod("CropImage", BindingFlags.Static | BindingFlags.Public | BindingFlags.NonPublic); if (crop == null) throw new Exception("SDK の、表紙を切り抜く所が見つからない");
        var cut = (string)crop.Invoke(null, new object[] { cover, 800f, 600f, true, false, false }); var print = Stamp(cut).Split('\t')[0]; if (cut != cover && File.Exists(cut)) File.Delete(cut); if (print == "") throw new Exception("表紙の絵を切り抜けない");
        if (there.Versions.LastOrDefault(v => v != null && v.Version.ToString() == UpdateRules.FileNo(url))?.File?.MD5 == print) return true;
        if (there.HasQueuedOperation()) there.Versions.RemoveAt(there.GetLatestVersion()); if (there.IsLatestVersionErrored()) there.Versions.RemoveAt(there.GetLatestVersion()); // SDK は、送りかけの版と失敗した版を1つずつ消してから比べる（ここで消すのは、手元の写しだけ）
        if (there.HasExistingOrPendingVersion() && !there.IsLatestVersionWaiting() && there.Versions[there.GetLatestVersion()]?.File?.MD5 == print) throw new Exception("この版の表紙は、VRChat に届いているのに、使われていない。渡しても、SDK が断る"); return false;
    }
    static PipelineManager Fresh() { EditorSceneManager.OpenScene(plan.scene); var pipe = Only(); target = pipe.gameObject; Edited = null; exported = false; return pipe; } // 場面をファイルから開き直す。保存していない直しは残らない。ここから先の直しは、Changed が見る
    static void Put(PipelineManager pipe) // ここで初めて、場面へ更新先の ID を書く（組み立てた物は prefab の実体なので、記録しないと保存されない）
    {
        if (pipe.blueprintId == plan.id) return; if (!string.IsNullOrWhiteSpace(pipe.blueprintId)) throw new Exception("場面に別の ID が入っている"); var scene = pipe.gameObject.scene;
        pipe.blueprintId = plan.id; PrefabUtility.RecordPrefabInstancePropertyModifications(pipe); EditorUtility.SetDirty(pipe); EditorSceneManager.MarkSceneDirty(scene); if (!EditorSceneManager.SaveScene(scene) || !File.ReadAllText(plan.scene).Contains(plan.id)) throw new Exception("場面に更新先の ID を保存できない");
    }
    internal static async Task Try(Func<Task> build) // 本人を呼ぶ前の確かめ: 見る → 書き出しだけの試し → 場面へ ID
    {
        await Look(); if (build != null) { trying = true; try { await build(); } finally { trying = false; } Fresh(); } // 試しの後に入った直しを、ID と一緒に保存しない
        if (!Gone()) Put(Only()); // 見ている間に直された場面（着ごと消した・別の場面を開いた時も）には書かない。呼んだ側が Edited を見て、開き直す
    }
    internal static void Restore(byte[] was) // 場面のファイルを、本人を呼ぶ前の確かめが済んだ時の中身へ戻す。開いている場面のファイルを書き換えると、Unity が「読み直すか」の窓を出す事があるので、何も無い場面に替えてから書いて、読み込ませておく
    {
        if (File.ReadAllBytes(plan.scene).SequenceEqual(was)) return; EditorSceneManager.NewScene(NewSceneSetup.EmptyScene, NewSceneMode.Single); File.WriteAllBytes(plan.scene, was); AssetDatabase.ImportAsset(plan.scene); Say("書き出しの時に保存された場面を、確かめた時の中身へ戻しました");
    }
    internal static async Task<UpdateRemote> Ready() // 見る → 場面へ ID → SDK の画面に出す → 見張りを付ける
    {
        var f = await Look(); if (alike) Say("表紙は、いま VRChat にある物と同じ絵なので、SDK に渡しません（名前と中身だけを送ります）"); Put(f.Pipe); File.WriteAllLines(Path.Combine(Dir, "before.list"), f.Mine.Values); File.WriteAllText(Path.Combine(Dir, "before.json"), JsonUtility.ToJson(f.Now));
        await Show(f.Pipe); if (Edited != null) return f.Now; SessionState.SetString(Armed, plan.planId); Attach(); return f.Now; // 用意の間に直された物は、使わない（進行役が Edited を見て、用意し直す）
    }
    internal static bool Gone() { if (held && Edited == null && target == null) Edited = Fixed + "（着が場面から無くなった）"; return Edited != null; }
    static async Task Show(PipelineManager pipe) // 途中で直されたら、そこでやめる
    {
        if (Gone()) return; var panel = Panel(); var shown = pipe.GetComponent<VRCAvatarDescriptor>();
        for (var n = 0; ; n++)
        {
            if (Gone()) return; if (pipe.blueprintId != plan.id) throw new Exception("SDK の画面が場面の ID を消した（更新先を読めていない）。Build & Publish は押さないでください");
            if (panel.rootVisualElement.Q<AvatarSelector>()?.SelectedAvatar == shown && Builder() != null && UpdateGuard.Live(Builder()) && Sheet().ID == plan.id) break;
            if (n >= 60) throw new Exception("SDK の画面が、用意した場面に替わらない"); if (Main() == null) Back(); await Task.Delay(1000);
        }
        await Task.Delay(3000); await VRCSdkControlPanel.window.DismissNotification(); // 前の送信の「できました」の知らせは、Build & Publish の上に重なったまま残る
        for (int n = 0, good = 0; good < 3; n++) { if (Gone()) return; var no = Fill() ?? Wrong(); good = no == null ? good + 1 : 0; if (n >= 15) throw new Exception(no ?? "SDK の画面の中身が落ち着かない"); await Task.Delay(1000); } // SDK は、読み終えた後にも中身を入れ直す事がある。3回続けて合うまで待つ
        if (!Gone()) clean = !pipe.gameObject.scene.isDirty;
    }

    // ---- SDK の画面の「送る内容」。名前と表紙は、道具が先に入れておく（本人は、見てから押す）
    const BindingFlags Inner = BindingFlags.NonPublic | BindingFlags.Instance | BindingFlags.DeclaredOnly;
    static FieldInfo Field(string name) { for (var t = Builder().GetType(); t != null; t = t.BaseType) { var f = t.GetField(name, Inner); if (f != null) return f; } throw new Exception("SDK の画面の中身を読む所が見つからない: " + name); }
    static object Inside(string name) { return Field(name).GetValue(Builder()); }
    static bool Covering() { return ((string)Inside("_newThumbnailImagePath") ?? "") == (alike ? "" : cover); } // 送る表紙の欄が、決めた物か。空なら、SDK は表紙をとばして、名前と中身だけを送る
    static VRCAvatar Sheet() { return (VRCAvatar)Inside("_avatarData"); }
    static void Back() { var w = VRCSdkControlPanel.window; var tab = typeof(VRCSdkControlPanel).GetMethod("SelectTab", Inner); if (w != null && tab != null) tab.Invoke(w, new[] { Enum.Parse(tab.GetParameters()[0].ParameterType, "Builder") }); } // 本人が SDK の窓の別の画面を見ていたら、Builder の画面に戻す（用意の間だけ。本人の番の間は、案内で知らせるだけ）
    internal static string Fill() // 入れられない時は、その理由
    {
        var b = Builder(); if (b == null || !UpdateGuard.Live(b) || Sheet().ID != plan.id) return "SDK の画面が、アバターを読んでいる途中"; var root = VRCSdkControlPanel.window.rootVisualElement; foreach (var f in new[] { "info-foldout", "build-foldout" }) { var e = root.Q<Foldout>(f); if (e != null) e.value = true; }
        var save = root.Q("save-changes-block"); if (save != null) save.style.display = DisplayStyle.None; // 「Save Changes」を押すと、名前と表紙だけが先に変わる
        if (Sheet().Name != plan.names.Last()) ((VRCTextField)Inside("_nameField")).value = plan.names.Last(); if (Sheet().Description == plan.name) ((VRCTextField)Inside("_descriptionField")).value = plan.names.Last(); // 説明には、初めて送った時の名前を入れてある。前の版の名前のまま残さない（本人が書いた文は変えない）
        if (cover == null || Covering()) return null; // SDK は、アバターを替えても、本人が選んだ（か、前の体で使わなかった）表紙を忘れない
        for (var t = b.GetType(); t != null; t = t.BaseType) { var m = t.GetMethod("HandleThumbnailChanged", Inner); if (m != null) { m.Invoke(b, new object[] { null, cover }); if (alike) Field("_newThumbnailImagePath").SetValue(b, null); return null; } } throw new Exception("SDK の画面に表紙を入れる所が見つからない");
    }
    internal static string Wrong() // 送る内容が、決めた物と違う所。無ければ null
    {
        try
        {
            var a = Sheet(); if (a.ID != plan.id) return "SDK の画面の更新先が違う"; if (held ? a.Name != plan.names.Last() : !plan.names.Contains(a.Name)) return "名前が、決めた物と違う"; if (a.ReleaseStatus != "private") return "公開設定が private でない";
            if (cover != null && !Covering()) return "表紙が、この版の物でない"; var on = (List<BuildTarget>)Inside("_selectedBuildTargets"); if (on.Count != 1 || on[0] != BuildTarget.StandaloneWindows64) return "機種が Windows だけでない"; if (Edited != null) return Edited;
            return changed == null ? null : changed();
        }
        catch (Exception e) { return "送る内容を読めない（" + Clean(e.Message) + "）"; }
    }

    // ---- 読み直し（読むだけ）。「更新できた」か「前のまま」と言い切れたら印を付けて、見張りを外す
    internal static async Task<UpdateResult> Read()
    {
        var marks = new FileMarks(Dir); var stop = UpdateRules.Reading(guard, Asking()); if (stop != null) throw new Exception(stop);
        if (marks.Has("result")) { marks.Restore(); var c = marks.Read("result").Split('\t'); return new UpdateResult(c[0], c.Last()); }
        if (!File.Exists(Path.Combine(Dir, "before.json"))) throw new Exception("用意の記録が無い");
        if (!APIUser.IsLoggedIn || APIUser.CurrentUser == null) throw new Exception("VRChat のログインが切れています");
        var was = JsonUtility.FromJson<UpdateRemote>(File.ReadAllText(Path.Combine(Dir, "before.json"))); var old = File.ReadAllLines(Path.Combine(Dir, "before.list")).ToDictionary(l => l.Split('\t')[0]);
        var sent = marks.Has("sending"); var print = sent ? marks.Read("sending").Split('\t').ElementAtOrDefault(1) : null; UpdateRemote now; UpdateResult r;
        var told = guard != null && guard.Told; var since = UpdateRules.Since(sent ? marks.Read("sending") : null, DateTime.UtcNow); // 終わりの知らせを受けていない送信（途中で Unity が落ちたなど）は、届いていて、読み取りだけが遅れているかもしれない。送り始めから30分たつまで、「前のまま」と決めない
        for (var n = 0; ; n++)
        {
            now = await Remote(); r = UpdateRules.Judge(plan, was, now, old, await Mine(), APIUser.CurrentUser.id, sent, marks.Has("success"), print, line); if (r.Verdict == "ok" || !sent || n >= 6 && (r.Verdict != "unchanged" || told || DateTime.UtcNow - since >= UpdateRules.Settle)) break;
            if (n == 0) Say("まだ新しくなっていないように見えます。遅れて届く事があるので、90秒まで読み直します"); if (n == 6) Say("送信の途中で Unity が止まったので、まだ「前のまま」と決めません。送り始めから30分たつまで（あと約" + Math.Ceiling((UpdateRules.Settle - (DateTime.UtcNow - since)).TotalMinutes) + "分）、読み直します"); await Task.Delay(n < 6 ? 15000 : 60000);
        }
        stop = UpdateRules.Reading(guard, Asking()) ?? (marks.Has("sending") != sent ? "読んでいる間に送信が始まりました。もう一度選んでください" : null); if (stop != null) throw new Exception(stop); // 読んでいる間に本人が押した分を、古い値で決めない
        var text = UpdateRules.Line(plan, now.name, r);
        if (r.Verdict == "ok" || r.Verdict == "unchanged") { marks.Put("result", text); marks.Restore(); Disarm(); } else marks.Write("result.txt", text); // 「要確認」は印を残す。次に選んでも読むだけで、送り直しは始められない
        return r;
    }

    // ---- 続けて更新する間だけ: SDK の Build & Publish は、本人の番の間だけ押せる。1回押したら、その体が終わるまで押せない。番の外で始まった書き出しは断る。押すのは本人
    const string Fixed = "場面が直されている"; static bool held, turn, open, trying, clean, exported; static object gated; static Button main; internal static bool Pressed { get; private set; } internal static string Edited { get; private set; } internal static bool Exported { get { return exported; } } // Edited: 場面を開いてから書き出すまでに、着が直された（どこが、の文。保存していない直しは、ファイルの控えでは分からない）。clean: 用意が終わった時に、場面に「保存していない」の印が付いていない。exported: 書き出しが終わった（できても失敗しても。その中で SDK などが場面に触った分は数えない。この後は、送るか、場面を開き直すか）
    internal static void Hold(bool on) { held = busy = on; turn = open = Pressed = false; Edited = null; }
    internal static void Turn(bool on) { turn = open = on; if (on) Pressed = false; try { Keep(); } catch (Exception e) { Debug.LogException(e); } }
    static Button Main() { var w = VRCSdkControlPanel.window; return w == null ? null : w.rootVisualElement?.Q<Button>("main-action-button"); }
    static void Keep() // 毎回の見回りで呼ぶ（SDK の画面は、タブを替えるだけでも作り直される）
    {
        See(); if (VRCSdkControlPanel.window == null) return; var b = Builder(); if (b != null && !ReferenceEquals(b, gated)) { b.OnSdkBuildStart += Closed; gated = b; }
        foreach (var n in new[] { "platform-switcher-popup", "build-type-dropdown", "save-changes-button" }) { var e = VRCSdkControlPanel.window.rootVisualElement?.Q(n); if (e != null && e.enabledSelf) e.SetEnabled(false); } // 機種と送り方は替えない。Save Changes は、その時に出ているアバターの名前と表紙を、その場で書き換える（SDK は、アバターを替えても、入れてある表紙を忘れない）。Fill が隠すのは、更新先が出ている時だけ
        var m = Main(); if (m == null) return; if (!ReferenceEquals(m, main)) { main = m; m.clicked += () => { if (!held) return; See(); Pressed = true; open = false; m.SetEnabled(false); }; }
        var can = open && guard != null && !guard.Lost && Edited == null && !Asking(); if (m.enabledSelf != can) m.SetEnabled(can); // ID が消えた場面で押すと、SDK は新しいアバターを予約する
    }
    static void See() { if (guard != null) guard.Tick(); if (turn && clean && !exported && (guard == null || !guard.Busy) && Edited == null && target != null && target.scene.isDirty) Edited = Fixed; } // 用意した物が、使えるままか（押した瞬間と、書き出しが始まる瞬間にも見る）
    static void Changed(ref ObjectChangeEventStream s) // Unity が、元へ戻せる直し（本人が画面でする直しは、これになる）を、1コマごとにまとめて知らせる。着の中の物なら、直された。場面に付く印だけでは、Unity や部品が場面を開いた時に自分で付けた物と見分けられない
    {
        if (!held || exported || target == null || Edited != null && Edited != Fixed) return; // 知らせは1コマ遅れるので、書き出しが始まってからも、終わるまでは見る（分かれば、書き出した物を捨てる）。先に印で分かっていた時は、どこが直されたかを足す
        try
        {
            for (var i = 0; i < s.length; i++)
            {
                int id = 0, from = 0;
                switch (s.GetEventType(i))
                {
                    case ObjectChangeKind.ChangeGameObjectOrComponentProperties: s.GetChangeGameObjectOrComponentPropertiesEvent(i, out var a); id = a.instanceId; break;
                    case ObjectChangeKind.ChangeGameObjectStructure: s.GetChangeGameObjectStructureEvent(i, out var b); id = b.instanceId; break;
                    case ObjectChangeKind.ChangeGameObjectStructureHierarchy: s.GetChangeGameObjectStructureHierarchyEvent(i, out var c); id = c.instanceId; break;
                    case ObjectChangeKind.CreateGameObjectHierarchy: s.GetCreateGameObjectHierarchyEvent(i, out var d); id = d.instanceId; break;
                    case ObjectChangeKind.ChangeChildrenOrder: s.GetChangeChildrenOrderEvent(i, out var e); id = e.instanceId; break;
                    case ObjectChangeKind.DestroyGameObjectHierarchy: s.GetDestroyGameObjectHierarchyEvent(i, out var f); from = f.parentInstanceId; break; // 消えた物は、もう引けない
                    case ObjectChangeKind.ChangeGameObjectParent: s.GetChangeGameObjectParentEvent(i, out var g); id = g.instanceId; from = g.previousParentInstanceId; break; // 着の外へ出した物は、前の親で分かる
                }
                foreach (var n in new[] { id, from })
                {
                    var o = n == 0 ? null : EditorUtility.InstanceIDToObject(n); if (o == null || o is PipelineManager) continue; // ID の部品は、SDK も書く。ID が変わったかは、見張りが別に見る
                    var go = o is Component p ? p.gameObject : o as GameObject; if (go != null && go.transform.IsChildOf(target.transform)) { Edited = Fixed + "（" + go.name + (o is Component ? " の " + o.GetType().Name : "") + "）"; return; }
                }
            }
        }
        catch (Exception e) { Debug.LogException(e); Edited = Fixed + "かもしれない（知らせを読めない）"; }
    }
    static void Closed(object s, object go) { if (held && !trying && (guard == null || !turn) && VRC_SdkBuilder.ActiveBuildType == VRC_SdkBuilder.BuildType.Publish) throw new Exception("本人の番でないので、書き出しません"); }
    internal static string Covered() // 押す所はあるのに、押せない理由（見るだけ）。無ければ null。例: 前の1回の「失敗しました」の知らせが、番が来た後に出て重なった
    {
        var m = Main(); if (m == null) return null; var root = VRCSdkControlPanel.window.rootVisualElement;
        foreach (var over in new[] { root.Q("main-action-disabled-block"), root.Q("builder-notification"), root.Q<BuilderProgress>() }) if (over != null && !over.ClassListContains("d-none")) return "Build & Publish の上に、別の物が重なっている"; return m.enabledInHierarchy ? null : "Build & Publish を押せない";
    }
    internal static string Hidden() // 本人が押す所が、画面に出ていて押せるか（見るだけ）。だめなら、その文
    {
        var m = Main(); if (m == null) return "左の窓が、別の画面になっています。上の「Builder」を押すと戻ります"; if (m.text != "Build & Publish") return "押す所が「" + m.text + "」になっている"; var no = Covered(); if (no != null) return no;
        var r = m.worldBound; var all = VRCSdkControlPanel.window.rootVisualElement.worldBound; return r.width >= 50 && r.height >= 10 && all.Contains(r.min) && all.Contains(r.max) ? null : "Build & Publish が画面の外にある";
    }

    // ---- 見張り
    [InitializeOnLoadMethod] static void Hook() { EditorApplication.update -= Tick; EditorApplication.update += Tick; ObjectChangeEvents.changesPublished -= Changed; ObjectChangeEvents.changesPublished += Changed; }
    static void Tick()
    {
        if (held) try { Keep(); } catch (Exception e) { Debug.LogException(e); } var on = SessionState.GetString(Armed, ""); if (on == "") { Resume(); return; } if (EditorApplication.isCompiling || EditorApplication.isUpdating) return;
        try
        {
            if (guard != null) guard.Tick(); // 毎回見る（消えた ID が書き戻されるのを見逃さない）
            if (EditorApplication.timeSinceStartup < next) return; next = EditorApplication.timeSinceStartup + 1;
            if (plan == null) { plan = Load(); if (plan.planId != on) { Disarm(); return; } } // スクリプトの読み直しの後
            var b = Builder(); if (b != null && !ReferenceEquals(b, watched) && (guard == null || !guard.Busy)) Attach(); // SDK の画面が作り直された。送信の途中なら、終わりの知らせは前の方から来る
        }
        catch (Exception e) { if (guard == null || !guard.Keep) Disarm(); Debug.LogError("ひとはこの更新: 見張りが止まりました。Build & Publish は押さないでください（" + Clean(e.Message) + "）"); }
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
        var b = Builder(); if (b == null) throw new Exception("SDK の入口が取れない"); var pipe = Only(); var keep = pipe.gameObject; Unhook();
        guard = new UpdateGuard(plan, new FileMarks(Dir), () => pipe == null ? "" : pipe.blueprintId, v => { if (pipe != null) pipe.blueprintId = v; }, guard, s => Say(s)); watched = b; target = keep; built = "";
        b.OnSdkBuildStart += BuildStart; b.OnSdkBuildError += Failed; b.OnSdkBuildSuccess += Built; b.OnSdkUploadStart += UploadStart; b.OnSdkUploadError += Failed; b.OnSdkUploadSuccess += Success; b.OnSdkUploadFinish += Finish; b.OnSdkBuildFinish += BuildFinish;
    }
    static GameObject target; static string built; internal static Action<string> Moved; // Moved: 「書き出し」「送信」に入った時（案内の窓のため）と、「書き出しの後」（できた時も失敗した時も。送信の失敗でも来る）の知らせ
    static void BuildStart(object s, object go) { if (VRC_SdkBuilder.ActiveBuildType != VRC_SdkBuilder.BuildType.Publish) return; See(); guard.BuildStart(target != null && ReferenceEquals(go, target) && target.scene.path == plan.scene, held && !turn ? "本人の番でない" : Wrong()); if (Moved != null) Moved("書き出し"); }
    static void Built(object s, string path)
    {
        built = path; exported |= guard.Busy; if (Edited != null) { Say("書き出した物を捨てます: " + Edited); try { File.Delete(path); } catch (Exception e) { Debug.LogException(e); } } // 無い物は送れないので、SDK は自分で失敗として片付ける。SDK の知らせの中で例外を投げて断ると、「書き出し中」か「送信中」のまま残り、次の着へ進めない（消せなかった時だけは、送り始める所でそうして断る）
        guard.Built(); if (Moved != null) Moved("書き出しの後");
    }
    static void UploadStart(object s, EventArgs e) { guard.UploadStart(Stamp(built), Edited); if (Moved != null) Moved("送信"); }
    static void Failed(object s, string why) { exported |= guard.Busy; guard.Failed(Clean(why)); if (Moved != null) Moved("書き出しの後"); }
    static void Success(object s, string id) { guard.Success(id); }
    static void Finish(object s, string m) { guard.Finish(); }
    static void BuildFinish(object s, string m) { guard.BuildFinish(); }
    static string Stamp(string path) { try { using (var h = MD5.Create()) using (var f = File.OpenRead(path)) return Convert.ToBase64String(h.ComputeHash(f)) + "\t" + f.Length; } catch (Exception) { return ""; } } // 書き出した物の控え。VRChat のファイルの記録と同じ形（md5 の base64）
    static void Unhook()
    {
        var b = watched as IVRCSdkAvatarBuilderApi; watched = null; if (b == null) return;
        b.OnSdkBuildStart -= BuildStart; b.OnSdkBuildError -= Failed; b.OnSdkBuildSuccess -= Built; b.OnSdkUploadStart -= UploadStart; b.OnSdkUploadError -= Failed; b.OnSdkUploadSuccess -= Success; b.OnSdkUploadFinish -= Finish; b.OnSdkBuildFinish -= BuildFinish;
    }
    static void Disarm() { Unhook(); guard = null; SessionState.EraseString(Armed); }

    // ---- 読むだけ
    static EditorWindow Panel() { var w = EditorWindow.GetWindow(typeof(VRCSdkControlPanel), false, "VRChat SDK"); w.Show(); w.Focus(); return w; }
    internal static bool Asking() { var w = VRCSdkControlPanel.window; return w != null && w.rootVisualElement.Query<Modal>().ToList().Any(m => m.IsOpen); } // SDK の画面に窓が出ているか（読むだけ。押さない・閉じない）
    static IVRCSdkAvatarBuilderApi Builder() { return VRCSdkControlPanel.TryGetBuilder<IVRCSdkAvatarBuilderApi>(out var b) ? b : null; }
    static async Task<UpdateRemote> Remote()
    {
        VRCAvatar a; try { a = await VRCApi.GetAvatar(plan.id, true); } catch (ApiErrorException e) when (e.StatusCode == System.Net.HttpStatusCode.NotFound) { return new UpdateRemote(); }
        // PC 用の本体のファイル。SDK の選び方（最後の新しい物）に合わせるが、SDK の関数は知らない種類（variant）があると例外になるので、自分で選び、SDK の答えは別に控える
        var file = (a.UnityPackages ?? new List<VRCUnityPackage>()).Where(p => p.Platform == "standalonewindows" && (string.IsNullOrEmpty(p.Variant) || p.Variant == "standard")).OrderBy(p => UnityVersion.Parse(p.UnityVersion)).LastOrDefault().AssetUrl ?? ""; string sdk, print = ""; try { sdk = a.GetLatestAssetUrlForPlatform("standalonewindows") ?? ""; } catch (Exception) { sdk = "読めない"; }
        try { if (UpdateRules.FileId(file) != "") print = (await VRCApi.Get<VRCFile>("file/" + UpdateRules.FileId(file), forceRefresh: true)).Versions?.LastOrDefault(v => v != null && v.Version.ToString() == UpdateRules.FileNo(file))?.File?.MD5 ?? ""; } catch (Exception) { } // 届いた物の控え合わせに使うだけ
        return new UpdateRemote { exists = true, id = a.ID, name = a.Name ?? "", author = a.AuthorId, release = a.ReleaseStatus, pending = a.PendingUpload, version = a.Version, updated = a.UpdatedAt.ToUniversalTime().ToString("o"), file = file, sdk = sdk, print = print, image = a.ImageUrl ?? "" };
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
[Serializable] public class UpdatePlan { public string planId, series, set, id, name, folder, scene, checker, state; public int revision; public string[] names; } // name: 送る前の今の名前。names: 送った後の名前として許す物（最後が、画面に入れておく名前）
[Serializable] public class UpdateLabel { public string series, set; public int revision; }
[Serializable] public class UpdateRemote { public bool exists, pending; public string id, name, author, release, updated, file, sdk, print, image; public int version; } // file: いまの PC 用の本体。sdk: SDK が「いまの本体」に選ぶ物。print: 本体の md5（VRChat の記録。読めなければ空）。image: いまの表紙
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
        if (string.IsNullOrEmpty(p.series) || string.IsNullOrEmpty(p.set) || p.revision <= 0 || string.IsNullOrEmpty(p.name) || p.names == null || !p.names.Contains(p.name) || p.names.Any(string.IsNullOrEmpty) || string.IsNullOrEmpty(p.checker)) return "計画に足りない項目がある";
        if (!Regex.IsMatch(p.folder ?? "", "^Assets/[A-Za-z0-9_-]+$") || !Regex.IsMatch(p.scene ?? "", @"^Assets/[A-Za-z0-9_/-]+\.unity$") || !(p.state ?? "").StartsWith("/", StringComparison.Ordinal)) return "計画の置き場所が違う";
        return null;
    }
    public static readonly TimeSpan Settle = TimeSpan.FromMinutes(30); // 終わりの知らせを受けていない送信を、「前のまま」と決めてよくなるまで
    public static DateTime Since(string mark, DateTime now) // 「送信中」の印から、送り始めた時刻。読めない・先の時刻なら now（長く待つ側に倒す）
    {
        return DateTime.TryParse((mark ?? "").Split('\t')[0], System.Globalization.CultureInfo.InvariantCulture, System.Globalization.DateTimeStyles.RoundtripKind, out var t) && t.ToUniversalTime() <= now ? t.ToUniversalTime() : now;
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
        if (string.IsNullOrEmpty(r.file)) return "更新先のいまのファイルが読めない"; if (r.sdk != r.file) return "更新先のいまのファイルを、SDK が読めないか、別の物を選ぶ"; // そのまま送ると、名前と表紙だけが先に変わって止まる
        return string.IsNullOrWhiteSpace(sceneId) || sceneId == p.id ? null : "場面に別の ID が入っている";
    }
    static string Part(string url, int n) { var m = Regex.Match(url ?? "", @"/(file_[0-9a-f-]{36})/([0-9]+)(/|$)"); return m.Success ? m.Groups[n].Value : ""; }
    public static string FileId(string url) { return Part(url, 1); }
    public static string FileNo(string url) { return Part(url, 2); } // ファイルの番号（送るたびに増える）
    static string Lasting(string row) { return string.Join("\t", row.Split('\t').Where((_, n) => n != 1 && n != 2)); } // 一覧の1行から、版と更新の時刻を除いた物
    // 送った後（または送ったか分からない時）に、読んだ値だけで決める。言い切れない時は「check」（要確認）
    // print: 書き出した物の md5。line: 続けて更新する時の、この回の全部の ID（送った後に VRChat の側で版か時刻が動いても、よい事にする）
    public static UpdateResult Judge(UpdatePlan p, UpdateRemote was, UpdateRemote now, IDictionary<string, string> old, IDictionary<string, string> list, string me, bool sending, bool success, string print = null, ICollection<string> line = null)
    {
        int added = list.Keys.Except(old.Keys).Count(), changed = 0, moved = 0; foreach (var o in old.Where(o => o.Key != p.id)) { var there = list.TryGetValue(o.Key, out var l); if (there && l == o.Value) continue; if (there && line != null && line.Contains(o.Key) && Lasting(l) == Lasting(o.Value)) moved++; else changed++; }
        var text = p.id + " 版 " + was.version + "→" + now.version + "、ファイル " + FileNo(was.file) + "→" + FileNo(now.file) + (FileId(was.file) == FileId(now.file) ? "" : "（別のファイル）") + "、ほかの " + (old.Count - 1) + "体のうち変わった物 " + changed + (moved == 0 ? "" : "（この回に更新する物の、版か時刻だけの動き " + moved + "）") + "、増えた物 " + added; Func<string, UpdateResult> check = why => new UpdateResult("check", why + "。" + text);
        if (!now.exists || now.id != p.id) return check("更新先が読めない"); if (now.author != me) return check("作者が違う"); if (now.release != "private") return check("非公開でない"); if (now.pending) return check("予約だけの状態");
        if (added != 0) return check("アバターが増えている（重複のおそれ）"); if (changed != 0) return check("ほかのアバターが変わっている"); if (!p.names.Contains(now.name)) return check("名前が違う");
        if (string.IsNullOrEmpty(now.file)) return check("いまのファイルが読めない");
        if (now.file != was.file)
        {
            if (!sending) return check("この道具の知らない更新が入っている"); var known = !string.IsNullOrEmpty(print) && !string.IsNullOrEmpty(now.print); if (known && now.print != print) return check("書き出した物と違う中身が届いている");
            return new UpdateResult("ok", text + (known ? "、中身は書き出した物と同じ" : "、中身の md5 は比べられなかった"));
        }
        if (success) return check("SDK は成功と言ったが、中身が前のまま"); var info = now.updated != was.updated || now.version != was.version || now.name != was.name; if (info && !sending) return check("情報だけが変わり、中身は前のまま"); // この道具は送っていない
        return new UpdateResult("unchanged", (info ? "名前か表紙などの情報だけが変わり、中身は前のまま。いまの名前は「" + now.name + "」。" : "") + text); // SDK は名前や絵を先に送る。この道具が送って、中身の前で止まったなら、中身は入っていない
    }
}

// 本人が Build & Publish を押してから終わるまでの見張り。止める時は例外を投げる（SDK の知らせの中で投げると、そこで送信が終わる）
public class UpdateGuard
{
    readonly UpdatePlan p; readonly IUpdateMarks m; readonly Func<string> read; readonly Action<string> write; readonly Action<string> say; bool broken, built; string reserved = "";
    public bool Busy { get; private set; } // 書き出しか送信の途中
    public string Stopped { get; private set; } // この見張りが止めた理由。その時は、SDK から終わりの知らせが来ない
    public int Ends { get; private set; } // SDK が「終わり」と知らせた回数
    public bool Told { get; private set; } // この Unity で始めた送信の終わり（成功か失敗）を、SDK が知らせた
    public bool Lost { get { return broken; } } // 場面の ID が一度でも外れた。この用意は使えない
    public bool Keep { get { return Busy || (m.Has("sending") && !m.Has("result")); } } // 送信中か、成否が分からない間は、見張りを外さない
    public UpdateGuard(UpdatePlan p, IUpdateMarks m, Func<string> read, Action<string> write, UpdateGuard before, Action<string> say) { this.p = p; this.m = m; this.read = read; this.write = write; this.say = say; if (before != null && before.p.planId == p.planId) { broken = before.broken; reserved = before.reserved; Busy = before.Busy; built = before.built; Stopped = before.Stopped; Ends = before.Ends; Told = before.Told; } }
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
    public void BuildStart(bool sameTarget, string wrong = null) // wrong: 送る内容が、決めた物と違う所
    {
        if (Busy) Stop("前の書き出しか送信が、まだ終わっていない"); // 二度押しなど。前の分の様子は変えない
        try { Tick(); if (!sameTarget) Stop("用意した物と違うアバターを送ろうとしている"); Check(); if (wrong != null) Stop(wrong); } catch (Exception e) { Stopped = e.Message; throw; }
        Busy = true; built = false; Stopped = null;
    }
    public void Built() { built = true; } // SDK は、書き出しが終わった時と、送信が終わった時に「終わり」と言う。書き出せた後の1つ目は、まだ途中
    public void UploadStart(string stamp = "", string wrong = null) // stamp: 書き出した物の md5 と大きさ。wrong: 書き出した物を送れない理由（ふつうは、その前に捨ててある）。印を書けなければ例外になり、送られない
    {
        try { Check(); if (wrong != null) Stop(wrong); m.Put("sending", DateTime.UtcNow.ToString("o") + (stamp == "" ? "" : "\t" + stamp)); } catch (Exception e) { Busy = false; Stopped = e.Message; throw; }
        Busy = true; say("更新を送り始めました");
    }
    public void Failed(string why = "") { Tick(); built = false; say("SDK が途中で止まりました" + (string.IsNullOrEmpty(why) ? "" : "（" + why + "）") + "。" + (m.Has("sending") ? "「2. 結果を確かめる」を選んでください" : "まだ送っていません")); }
    public void Success(string id) { if (id == p.id && m.Has("sending") && !m.Has("success")) { m.Put("success", id); say("SDK が成功と知らせました。「2. 結果を確かめる」を選んでください"); } }
    public void BuildFinish() { if (!built) Finish(); }
    public void Finish() { Told |= Busy && m.Has("sending"); Busy = false; built = false; Ends++; }
}
