// BOXP-1436（本人の承認 CD-01）: 本物の編集用プロジェクトで、アバターの複製にちびコハコを付け、新しい場面に保存し、別アバターとして新規・非公開で送る。
// 仕様: Obsidian vault Projects/kohako-vrchat-companion/navi-companion-spec.md 8節。run.sh が一時的にプロジェクトへ置き、終わったら消す。
// - 元の場面は開いて読むだけで、保存しない。複製は作った直後に blueprint ID を空にする（既存のアバターを上書きしない）。
// - ログイン・権利の確認の窓の操作はしない（SDK の公開 API BuildAndUpload が出す窓を、本人が画面で判断する）。
// - VRChat に予約を作る前に「sending」を残す。それがある間、この道具は二度と送らない（Verify は読むだけ）。
// - 書き出すのは決めた文だけ。作者の名前・メール・認証情報は書かない。
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Reflection; using System.Security.Cryptography; using System.Text; using System.Text.RegularExpressions; using System.Threading.Tasks;
using UnityEditor; using UnityEditor.SceneManagement; using UnityEngine; using UnityEngine.SceneManagement;
using UnityEngine.UIElements; using VRC.Core; using VRC.SDK3A.Editor; using VRC.SDK3A.Editor.Elements; using VRC.SDK3.Avatars.Components; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api;

public static class ShoulderUpload
{
    const string K = "shoulder.", Source = "Assets/Scenes/SampleScene.unity", Scene = "Assets/Scenes/IchihakoKohako.unity", Dry = "Assets/ShoulderUpload/DryRun.unity";
    const string Target = "一箱-春浦-2024-05-30-001-PS-FTTemplate(VRChat)", Copy = "一箱さん_ちびコハコ", AvatarName = "一箱さん（ちびコハコ）", OldId = "avtr_6b1ce8f3";
    const string CamName = "CameraTan", CamFrom = "Assets/OcutanBot/Gimmick/CameraTan/Prefabs/CameraTan.prefab";
    static double t0; static int phase; static bool over, told; static Task task; static EditorWindow panel;

    static string Env(string n) { return Environment.GetEnvironmentVariable("SHOULDER_" + n); }
    static string State(string n) { return Path.Combine(Env("STATE"), n); }
    static void Say(string s) { File.AppendAllText(Path.Combine(Env("OUT"), "ui.txt"), s.Replace("\n", " ") + "\n"); }
    static string Why(Exception e)
    {
        while ((e is AggregateException || e is TargetInvocationException) && e.InnerException != null) e = e.InnerException;
        var text = e.Message ?? ""; var checks = e as ValidationException; if (checks != null && checks.Errors != null) text += ": " + string.Join(" / ", checks.Errors); // SDK の検査で止まった時は、どの検査か
        var m = Regex.Replace(text, @"[\w.+-]+@[\w.-]+|authcookie\S*|https?://\S+|usr_\S+|[A-Za-z0-9+/=_]{40,}", "<…>").Replace("\n", " ");
        return e.GetType().Name + ": " + (m.Length > 200 ? m.Substring(0, 200) : m);
    }
    // 途中で落ちても残るよう、ディスクまで書き切る。すでにあれば例外
    static void Mark(string name, string text)
    {
        using (var f = new FileStream(State(name), FileMode.CreateNew)) { var b = Encoding.UTF8.GetBytes(text + "\n"); f.Write(b, 0, b.Length); f.Flush(true); }
    }
    static string Sha(string p) { using (var h = SHA256.Create()) return BitConverter.ToString(h.ComputeHash(File.ReadAllBytes(p))); }

    public static void Attach() { Begin("attach"); }
    public static void Upload() { Begin("upload"); }
    public static void Verify() { Begin("verify"); }
    static void Begin(string job) { SessionState.SetString(K + "job", job); SessionState.SetBool(K + "called", false); Hook(); }
    [InitializeOnLoadMethod] static void Hook()
    {
        EditorApplication.update -= Tick; if (SessionState.GetString(K + "job", "") == "") return;
        t0 = EditorApplication.timeSinceStartup; EditorApplication.update += Tick; // 読み直しのたびに掛け直す
    }
    static double Since { get { return EditorApplication.timeSinceStartup - t0; } }
    static void Next() { phase++; told = false; t0 = EditorApplication.timeSinceStartup; }
    static void End(string result)
    {
        if (over) return; over = true; SessionState.SetString(K + "job", "");
        File.WriteAllText(Path.Combine(Env("OUT"), "end"), result.Replace("\n", " ") + "\n"); EditorApplication.Exit(0);
    }
    static void Tick()
    {
        if (over || EditorApplication.isCompiling || EditorApplication.isUpdating) { t0 = EditorApplication.timeSinceStartup; return; }
        try { var job = SessionState.GetString(K + "job", ""); if (job == "attach") { if (Since >= 15) End(MakeCopy()); } else TickPanel(job == "verify"); }
        catch (Exception e) { End("failed: " + Why(e)); }
    }

    // ---- 複製に付けて、新しい場面に保存する（画面なし）
    static string MakeCopy()
    {
        if (File.Exists(Scene)) return "failed: 新しい場面がもうある";
        var before = Sha(Source); var from = EditorSceneManager.OpenScene(Source);
        var hit = from.GetRootGameObjects().SelectMany(r => r.GetComponentsInChildren<Transform>(true)).Where(t => t.name == Target && t.GetComponent<VRCAvatarDescriptor>() != null).ToArray();
        if (hit.Length != 1) return "failed: 元のアバターが1つに決まらない（" + hit.Length + "）";
        var src = hit[0].gameObject; var id = src.GetComponent<PipelineManager>(); if (id == null || !(id.blueprintId ?? "").StartsWith(OldId)) return "failed: 元のアバターの ID が違う";
        var cam = src.transform.Cast<Transform>().Where(t => t.name == CamName && PrefabUtility.GetPrefabAssetPathOfNearestInstanceRoot(t.gameObject) == CamFrom).ToArray();
        if (cam.Length != 1) return "failed: カメラたんが1つに決まらない（" + cam.Length + "）";
        var at = cam[0].GetSiblingIndex();

        var copy = UnityEngine.Object.Instantiate(src); copy.transform.SetParent(null, false); copy.name = Copy; copy.SetActive(true);
        var pipes = copy.GetComponentsInChildren<PipelineManager>(true); foreach (var p in pipes) p.blueprintId = ""; if (pipes.Length != 1) return "failed: 複製の PipelineManager が1つでない（" + pipes.Length + "）";
        copy.transform.SetPositionAndRotation(Vector3.zero, Quaternion.identity);
        UnityEngine.Object.DestroyImmediate(copy.transform.GetChild(at).gameObject); if (copy.transform.Find(CamName) != null) return "failed: カメラたんが残っている";
        KohakoNavi.KohakoNaviAttach.Attach(copy.GetComponent<VRCAvatarDescriptor>(), 28, 58, false, false, out var done); if (done.gameObject != copy || copy.transform.Find("KohakoNavi/KohakoNavi_Chest") == null) return "failed: ちびコハコが付いていない";

        var to = EditorSceneManager.NewScene(NewSceneSetup.EmptyScene, NewSceneMode.Additive); SceneManager.MoveGameObjectToScene(copy, to);
        if (!EditorSceneManager.SaveScene(to, Scene)) return "failed: 新しい場面を保存できない";
        if (Sha(Source) != before) return "failed: 元の場面が変わった";
        // 保存した物を開き直して確かめる
        to = EditorSceneManager.OpenScene(Scene, OpenSceneMode.Single); var got = Only(); if (got.gameObject.name != Copy || got.blueprintId != "") return "failed: 保存した複製が違う";
        if (File.Exists(State("original"))) File.Delete(State("original")); Mark("original", FullId());
        Say("複製にちびコハコを付けて、新しい場面に保存しました（元の場面は保存していません）"); return "ok";
    }
    static string FullId()
    {
        var ids = Regex.Matches(File.ReadAllText(Source), OldId + "-[0-9a-f-]{27}").Cast<Match>().Select(m => m.Value).Distinct().ToArray(); if (ids.Length != 1) throw new Exception("元のアバターの ID が1つに決まらない"); return ids[0];
    }
    static PipelineManager Only()
    {
        var all = Resources.FindObjectsOfTypeAll<PipelineManager>().Where(p => p.gameObject.scene.IsValid() && !EditorUtility.IsPersistent(p)).ToArray(); if (all.Length != 1) throw new Exception("場面のアバターが1つでない（" + all.Length + "）"); return all[0];
    }

    // ---- 送る・読み直す（画面あり）
    static void TickPanel(bool verify)
    {
        if (phase == 0)
        {
            if (Since < 10) return;
            if (SessionState.GetBool(K + "called", false)) { End("failed: 途中で Unity が読み直しをした"); return; }
            Say("Unity が開きました。描画=" + SystemInfo.graphicsDeviceName); EditorSceneManager.OpenScene(Scene); Only();
            panel = EditorWindow.GetWindow(typeof(VRCSdkControlPanel), false, "VRChat SDK"); panel.Show(); panel.position = new Rect(80, 50, 640, 780); panel.Focus(); Next();
        }
        else if (phase == 1)
        {
            if (!APIUser.IsLoggedIn || APIUser.CurrentUser == null) { if (Since > 60 && !told) { told = true; Say("本人の操作待ち: VRChat のログインが切れています。Unity の「VRChat SDK」の窓でログインしてください"); } return; }
            Say("本人のログインで開けました"); Next();
        }
        else if (phase == 2) { if (Since < 15) return; task = verify ? Reread() : Send(); Next(); } // パネルが Builder の画面を作り終えるまで少し待つ
        else if (task.IsCompleted) End("failed: " + (task.Exception == null ? "結果を書かずに終わった" : Why(task.Exception)));
    }

    static async Task<List<ApiAvatar>> Mine()
    {
        var found = new Dictionary<string, ApiAvatar>(); ApiCache.Clear();
        for (int page = 0, offset = 0; page < 100; page++)
        {
            var got = new TaskCompletionSource<List<ApiAvatar>>();
            ApiAvatar.FetchList((o, _) => got.TrySetResult(o.ToList()), e => got.TrySetException(new Exception("自分のアバターの一覧を読めない")), ApiAvatar.Owner.Mine, ApiAvatar.ReleaseStatus.All, null, 20, offset, ApiAvatar.SortHeading.None, ApiAvatar.SortOrder.Descending, null, null, true, false, null, false);
            if (await Task.WhenAny(got.Task, Task.Delay(60000)) != got.Task) throw new Exception("自分のアバターの一覧が返らない");
            var list = await got.Task; if (list.Count == 0) return found.Values.ToList();
            offset += list.Count; var n = found.Count; foreach (var a in list) found[a.id] = a; if (found.Count == n) throw new Exception("一覧の続きが進まない");
        }
        throw new Exception("一覧が長すぎる");
    }
    static string Line(ApiAvatar a) { return string.Join("\t", new[] { a.id, a.version.ToString(), a.updated_at.ToUniversalTime().ToString("o"), a.releaseStatus, (a.name ?? "").Replace("\t", " ").Replace("\n", " ") }); }

    static async Task Send()
    {
        var me = APIUser.CurrentUser; var pipe = Only(); var target = pipe.gameObject; var saved = Sha(Scene);
        if (File.Exists(State("sending")) || File.Exists(State("sent"))) { End("failed: 送信の印が残っている"); return; }
        if (!string.IsNullOrWhiteSpace(pipe.blueprintId)) { End("failed: 場面に既存の ID がある"); return; }
        if (!me.canPublishAvatars) { End("failed: このアカウントはアバターを送れない"); return; }
        var old = await VRCApi.GetAvatar(File.ReadAllText(State("original")).Trim(), true); if (old.AuthorId != me.id) { End("failed: 元のアバターと作者が違うアカウント"); return; }
        var mine = await Mine(); var same = mine.Count(a => a.name == AvatarName); Say("照合: 本人のアカウント、送る権限あり、自分のアバター " + mine.Count + "件、同じ名前 " + same + "件");
        if (same != 0) { End("failed: 同じ名前のアバターがもうある"); return; } if (mine.All(a => a.id != old.ID)) { End("failed: 一覧に元のアバターが無い"); return; }
        if (!VRCSdkControlPanel.TryGetBuilder<IVRCSdkAvatarBuilderApi>(out var builder)) { End("failed: SDK の送信の入口が取れない"); return; }
        SessionState.SetBool(K + "called", true);

        // 予約を作る前に、別の一時的な複製で書き出しだけを試す（通信なし。だめなら、VRChat に何も作らずに止まる）
        // SDK は書き出しの途中で、開いている場面をファイルへ保存する。だから、道具と一緒に消える写しの場面を開いて試し、新しい場面は後で開き直す
        Say("送る前に、書き出しだけを試しています"); File.Copy(Scene, Dry, true); AssetDatabase.ImportAsset(Dry); EditorSceneManager.OpenScene(Dry); target = Only().gameObject;
        var dry = UnityEngine.Object.Instantiate(target); dry.name = target.name + "_書き出し"; target.SetActive(false);
        try { dry.GetComponent<PipelineManager>().AssignId(PipelineManager.ContentType.avatar); VRC_SdkBuilder.ActiveBuildType = VRC_SdkBuilder.BuildType.Publish; var path = await builder.Build(dry); Say("書き出しの試しは合格 " + (new FileInfo(path).Length / 1048576f).ToString("0.0") + "MB"); }
        finally { if (dry != null) UnityEngine.Object.DestroyImmediate(dry); EditorSceneManager.OpenScene(Scene); }
        pipe = Only(); target = pipe.gameObject;
        if (Sha(Scene) != saved || target.name != Copy || !target.activeSelf || !string.IsNullOrWhiteSpace(pipe.blueprintId)) { End("failed: 書き出しの試しで場面が変わった"); return; }
        if (!VRCSdkControlPanel.TryGetBuilder<IVRCSdkAvatarBuilderApi>(out builder)) { End("failed: SDK の送信の入口が取れない"); return; } // 場面を開き直した後の物
        // 開き直した直後は、SDK の画面の一覧に、閉じた場面のアバターが残っている。その間に SelectAvatar を呼ぶと、消えた物の名前を読んで落ちる。SDK が1秒ごとの見直しで、この複製に替えるのを待つ
        var shown = target.GetComponent<VRCAvatarDescriptor>(); panel.Focus(); for (var n = 0; panel.rootVisualElement.Q<AvatarSelector>()?.SelectedAvatar != shown; n++) { if (n >= 60) { End("failed: SDK の画面が、開き直した場面に替わらない"); return; } await Task.Delay(1000); }
        await Task.Delay(5000);

        File.WriteAllLines(State("before"), mine.Select(Line)); if (File.Exists(State("id"))) File.Delete(State("id"));
        var guard = new AvatarIdGuard(builder, () => pipe.blueprintId, v => pipe.blueprintId = v, mine.Select(a => a.id)); var agreed = false; var uploading = false;
        builder.OnSdkBuildStart += (s, e) => { guard.Check(); if (!agreed) Say("権利の確認が済みました。書き出しています"); agreed = true; };
        builder.OnSdkUploadStart += (s, e) => { guard.Check(); uploading = true; Say("送信を始めました"); };
        builder.OnSdkBuildError += (s, e) => guard.Keep(); builder.OnSdkBuildFinish += (s, e) => guard.Keep(); builder.OnSdkUploadError += (s, e) => guard.Keep();
        var avatar = new VRCAvatar { Name = AvatarName, Description = "", Tags = (old.Tags ?? new List<string>()).Where(t => t.StartsWith("content_")).ToList(), ReleaseStatus = "private" };
        try
        {
            await guard.Hold(() => { Mark("sending", DateTime.UtcNow.ToString("o")); VRC_SdkBuilder.ActiveBuildType = VRC_SdkBuilder.BuildType.Publish; return builder.BuildAndUpload(target, avatar, Env("THUMB")); }, () => agreed, id => Mark("id", id),
                () => Say("本人の操作待ち: 「Copyright ownership agreement」の窓を読んで、よければ OK を押してください"));
            if (!uploading) Say("送信が始まらないまま終わりました。サーバーを読みます");
        }
        catch (Exception e) { if (!File.Exists(State("sending"))) { End("failed: 送る前に止まった（" + Why(e) + "）"); return; } Say((uploading ? "送信中" : "送信の前") + "に止まりました（" + Why(e) + "）。サーバーを読みます"); await Task.Delay(5000); }
        await Reread();
    }

    // 読むだけ。読めて予約中でなければ「送信済み」にし、無いと言い切れる時だけ「送信中」の印を外す
    static async Task Reread()
    {
        var was = File.ReadAllLines(State("before")).ToDictionary(l => l.Split('\t')[0]); var now = (await Mine()).ToDictionary(a => a.id, Line); var added = now.Keys.Except(was.Keys).ToArray();
        var changed = was.Count(p => !now.TryGetValue(p.Key, out var l) || l != p.Value); var others = "前からのアバター " + was.Count + "件のうち変わった物 " + changed + "件、増えた物 " + added.Length + "件";
        var id = File.Exists(State("id")) ? File.ReadAllText(State("id")).Trim() : null; if (id == null) { End("要確認 新しい ID が分からない。" + others); return; }
        if (!AvatarIdGuard.Good(id) || was.ContainsKey(id)) { End("要確認 印の ID がおかしい。" + others); return; }
        VRCAvatar a = default; var exists = true; try { a = await VRCApi.GetAvatar(id, true); } catch (ApiErrorException e) when (e.StatusCode == System.Net.HttpStatusCode.NotFound) { exists = false; }
        if (!exists)
        {
            if (added.Length != 0) { End("要確認 新しい ID は無いが、アバターが増えている。" + others); return; }
            File.Move(State("sending"), Path.Combine(Env("OUT"), "sending.absent")); End("failed: サーバーに無い（送信は成立していない）。" + others); return;
        }
        if (a.PendingUpload) { End("要確認 予約だけが残っている " + id + "。" + others); return; }
        var mine = a.AuthorId == APIUser.CurrentUser.id; var line = id + " 作者=" + (mine ? "本人" : "違う") + " 公開設定=" + a.ReleaseStatus + " 版=" + a.Version + " 名前=" + (a.Name == AvatarName ? "同じ" : "違う") + " 対応=" + string.Join(",", (a.UnityPackages ?? new List<VRCUnityPackage>()).Select(p => p.Platform).Distinct()) + "。" + others;
        if (!mine || a.ReleaseStatus == "hidden") { End("要確認 " + line); return; }
        Mark("sent", line); var pipe = Only(); pipe.blueprintId = id; EditorUtility.SetDirty(pipe); EditorSceneManager.MarkSceneDirty(pipe.gameObject.scene); var kept = EditorSceneManager.SaveScene(pipe.gameObject.scene);
        End((kept && a.ReleaseStatus == "private" && a.Name == AvatarName && changed == 0 && added.Length == 1 && added[0] == id ? "ok " : "要確認 ") + line + (kept ? "" : "。新しい場面に ID を保存できない"));
    }
}

// SDK の画面は1秒ごとに場面の ID を見て、変わると読み直す。公式の Build & Publish ボタンと同じく、送る前に画面を止める（UiEnabled = false。BOXP-1409 の IdGuard と同じ理由）。
// アバターの新しい ID は VRChat の予約から届くので、付くのを待ってから見張る。既存のアバターの ID なら止める。
public class AvatarIdGuard
{
    public static double Second = 1; // 試験では縮める
    readonly object builder; readonly Func<string> read; readonly Action<string> write; readonly HashSet<string> known; readonly PropertyInfo ui; string id; bool moved;
    public static bool Good(string id) { return Regex.IsMatch(id ?? "", "^avtr_[0-9a-f-]{36}$"); }
    public AvatarIdGuard(object builder, Func<string> read, Action<string> write, IEnumerable<string> known)
    {
        this.builder = builder; this.read = read; this.write = write; this.known = new HashSet<string>(known);
        for (var t = builder.GetType(); t != null && ui == null; t = t.BaseType) ui = t.GetProperty("UiEnabled", BindingFlags.NonPublic | BindingFlags.Instance | BindingFlags.DeclaredOnly);
        if (ui == null || ui.PropertyType != typeof(bool)) throw new Exception("SDK の画面を止める所が見つからない");
    }
    bool Live { get { return (bool)ui.GetValue(builder); } }
    static Task Wait(double s) { return Task.Delay(TimeSpan.FromSeconds(s * Second)); }
    // SDK は、書き出しに失敗すると「場面の ID」のアバターを VRChat から消す。別の ID のまま止めると既存のアバターが消えうるので、予約した ID に戻してから止める
    public void Keep() { if (id == null || read() == id) return; moved = true; write(id); } // 戻すだけ。SDK の失敗の知らせは、消す処理の前に来る
    public void Check() { Keep(); if (id == null || moved) throw new Exception("新しい ID が途中で変わった"); }
    // send を始め、新しい ID が付いたら named を1回、20秒残っていたら ready を1回呼ぶ。本人が OK を押す（agreed）までに ID が変わったら止め、押した後は終わるまで元の ID に戻し続ける
    public async Task Hold(Func<Task> send, Func<bool> agreed, Action<string> named, Action ready)
    {
        for (var n = 0; !Live; n++) { if (n >= 60) throw new Exception("SDK の画面の用意が終わらない"); await Wait(1); } // 読み込みの途中で止めると、後で動き出してしまう
        if (!string.IsNullOrWhiteSpace(read())) throw new Exception("送る前の場面に ID がある");
        ui.SetValue(builder, false); if (Live) throw new Exception("SDK の画面が止まらない");
        var up = send();
        for (var n = 0; string.IsNullOrWhiteSpace(read()); n++) { if (up.IsCompleted) { await up; throw new Exception("新しい ID が付かない"); } if (n >= 1200) throw new Exception("新しい ID が付かない"); await Wait(0.1); }
        var got = read(); if (!Good(got) || known.Contains(got)) throw new Exception("新しい ID ではない"); id = got; named(id);
        for (var n = 1; !up.IsCompleted && !agreed(); n++) { await Task.WhenAny(up, Wait(1)); if (up.IsCompleted || agreed()) break; Check(); if (n == 20) ready(); }
        while (!up.IsCompleted) { await Task.WhenAny(up, Wait(0.2)); if (!up.IsCompleted) Keep(); }
        await up;
    }
}
