// BOXP-1397（本人の承認 CD-08）: 「ひとはこ」第18版の複製を、本人の編集用プロジェクトで組み立てて検査し、新しい別のアバターとして非公開で1体だけ送る。
// 仕様: Obsidian vault Projects/hitohako-3d/vrchat-upload-spec.md 。run.sh が一時的にプロジェクトへ置き、終わったら消す。
// - 送り方（照合・予約・見張り・読み直し）は、BOXP-1436（lolice #2201）で本番を通った物と同じ。
// - ログイン・権利の確認の窓の操作はしない（SDK の公開 API BuildAndUpload が出す窓を、本人が画面で判断する）。
// - VRChat に予約を作る前に「sending」を残す。それがある間、この道具は二度と送らない（Verify は読むだけ）。
// - 書き出すのは決めた文だけ。作者の名前・メール・認証情報は書かない。
using System; using System.Collections; using System.Collections.Generic; using System.Globalization; using System.IO; using System.Linq; using System.Reflection; using System.Security.Cryptography; using System.Text; using System.Text.RegularExpressions; using System.Threading.Tasks;
using UnityEditor; using UnityEditor.SceneManagement; using UnityEngine; using UnityEngine.UIElements;
using VRC.Core; using VRC.SDK3A.Editor; using VRC.SDK3A.Editor.Elements; using VRC.SDK3.Avatars.Components; using VRC.SDK3.Dynamics.PhysBone.Components; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api;

public static class HitohakoUpload
{
    const string K = "hitohako.", Root = "Assets/Hitohako", Scene = "Assets/Scenes/Hitohako.unity", Dry = "Assets/HitohakoUpload/DryRun.unity", ObjectName = "Hitohako", AvatarName = "ひとはこ 第18版";
    const string Own = "Assets/Scenes/SampleScene.unity", OwnId = "avtr_6b1ce8f3"; // 本人の今のアバター。その作者が、ログインしている人と同じかを見るためだけに読む
    const int BrowPoints = 70; // 前髪に重ねた眉の線のうち、前髪と一緒に揺れる点の数（18版の設計）
    const BindingFlags Any = BindingFlags.Static | BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic;
    static double t0; static int phase; static bool over, told; static Task task; static EditorWindow panel; static readonly List<Material> warm = new List<Material>();

    static string Env(string n) { return Environment.GetEnvironmentVariable("HITOHAKO_" + n); }
    static string State(string n) { return Path.Combine(Env("STATE"), n); }
    static string Out(string n) { return Path.Combine(Env("OUT"), n); }
    static void Say(string s) { File.AppendAllText(Out("ui.txt"), s.Replace("\n", " ") + "\n"); }
    static string Why(Exception e)
    {
        while ((e is AggregateException || e is TargetInvocationException) && e.InnerException != null) e = e.InnerException;
        var text = e.Message ?? ""; var checks = e as ValidationException; if (checks != null && checks.Errors != null) text += ": " + string.Join(" / ", checks.Errors); // SDK の検査で止まった時は、どの検査か
        var m = Regex.Replace(text, @"[\w.+-]+@[\w.-]+|authcookie\S*|https?://\S+|usr_\S+|[A-Za-z0-9+/=_]{40,}", "<…>").Replace("\n", " ");
        return e.GetType().Name + ": " + (m.Length > 300 ? m.Substring(0, 300) : m);
    }
    // 途中で落ちても残るよう、ディスクまで書き切る。すでにあれば例外
    static void Mark(string name, string text)
    {
        using (var f = new FileStream(State(name), FileMode.CreateNew)) { var b = Encoding.UTF8.GetBytes(text + "\n"); f.Write(b, 0, b.Length); f.Flush(true); }
    }
    static string Sha(string p) { using (var h = SHA256.Create()) return BitConverter.ToString(h.ComputeHash(File.ReadAllBytes(p))); }

    public static void Build() { Begin("build"); }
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
        File.WriteAllText(Out("end"), result.Replace("\n", " ") + "\n"); EditorApplication.Exit(0);
    }
    static void Tick()
    {
        if (over || EditorApplication.isCompiling || EditorApplication.isUpdating) { t0 = EditorApplication.timeSinceStartup; return; }
        try { var job = SessionState.GetString(K + "job", ""); if (job == "build") TickBuild(); else TickPanel(job == "verify"); }
        catch (Exception e) { End("failed: " + Why(e)); }
    }
    static void Finished() { if (task.IsCompleted) End("failed: " + (task.Exception == null ? "結果を書かずに終わった" : Why(task.Exception))); }
    // 組み立てや SDK の書き出しを始めた後に Unity が読み直しをしたら、続きから始めずに止まる
    static void Begun() { SessionState.SetBool(K + "called", true); }
    static void NotBegun() { if (SessionState.GetBool(K + "called", false)) throw new Exception("途中で Unity が読み直しをした"); }

    static PipelineManager Only()
    {
        var all = Resources.FindObjectsOfTypeAll<PipelineManager>().Where(p => p.gameObject.scene.IsValid() && !EditorUtility.IsPersistent(p)).ToArray(); if (all.Length != 1) throw new Exception("場面のアバターが1つでない（" + all.Length + "）"); return all[0];
    }
    static PipelineManager Fresh() // 場面を開き直した時の、ID がまだ無い「ひとはこ」1体
    {
        EditorSceneManager.OpenScene(Scene); var pipe = Only(); if (pipe.gameObject.name != ObjectName || !pipe.gameObject.activeSelf || !string.IsNullOrWhiteSpace(pipe.blueprintId)) throw new Exception("場面のアバターが、検査した物と違う"); return pipe;
    }
    static void OpenPanel()
    {
        if (Application.isBatchMode) { panel = ScriptableObject.CreateInstance<VRCSdkControlPanel>(); return; }
        panel = EditorWindow.GetWindow(typeof(VRCSdkControlPanel), false, "VRChat SDK"); panel.Show(); panel.position = new Rect(80, 50, 640, 780); panel.Focus();
    }
    static IVRCSdkAvatarBuilderApi Builder() { if (!VRCSdkControlPanel.TryGetBuilder<IVRCSdkAvatarBuilderApi>(out var builder)) throw new Exception("SDK の入口が取れない"); return builder; }

    // Unity（Linux）は、シェーダーの組み立て役を書き出しの途中で起こすと落ちることがある（15版の検証で3回中3回）。小さなシェーダーをいくつも頼んで、先に全部起こしておく
    static void Warm()
    {
        ShaderUtil.allowAsyncCompilation = true; var salt = DateTime.UtcNow.Ticks % 100000 / 100000.0; // 毎回違う中身にして、前に作った物の使い回しを避ける
        for (var i = 0; i < 24; i++)
        {
            var color = (i / 24.0).ToString("0.0000", CultureInfo.InvariantCulture) + "," + salt.ToString("0.00000", CultureInfo.InvariantCulture) + ",0,1";
            var shader = ShaderUtil.CreateShaderAsset("Shader \"Hidden/HitohakoWarm" + i + "\" { SubShader { Pass { CGPROGRAM\n#pragma vertex v\n#pragma fragment f\n#include \"UnityCG.cginc\"\nfloat4 v(float4 p : POSITION) : SV_POSITION { return UnityObjectToClipPos(p); }\nfixed4 f() : SV_Target { return fixed4(" + color + "); }\nENDCG } } }", false);
            var m = new Material(shader); warm.Add(m); ShaderUtil.CompilePass(m, 0, false);
        }
    }
    static bool Warmed()
    {
        if (ShaderUtil.anythingCompiling && Since < 90) return false;
        foreach (var m in warm) { UnityEngine.Object.DestroyImmediate(m.shader); UnityEngine.Object.DestroyImmediate(m); } warm.Clear(); return true;
    }

    // ---- 2節: 組み立てて検査する（画面なし）
    static void TickBuild()
    {
        if (phase == 0) { if (Since < 15) return; NotBegun(); Begun(); Assemble(); Warm(); Next(); }
        else if (phase == 1) { if (!Warmed()) return; OpenPanel(); Next(); }
        else if (phase == 2) { if (Since < 15) return; task = Inspect(); Next(); } // パネルが Builder を作り終えるまで少し待つ
        else Finished();
    }
    static void Assemble()
    {
        if (File.Exists(Scene)) throw new Exception("新しい場面がもうある"); Say("描画=" + SystemInfo.graphicsDeviceName);
        var scene = EditorSceneManager.NewScene(NewSceneSetup.DefaultGameObjects, NewSceneMode.Single); Hitohako.HitohakoBuilder.Build(); Only();
        if (!EditorSceneManager.SaveScene(scene, Scene)) throw new Exception("新しい場面を保存できない");
        var go = Fresh().gameObject; Say("組み立てて、新しい場面に保存しました"); Judge(go); Shots(go);
    }
    // 配布物の検査。18版で不合格と出てよいのは「顔と目は揺れない」の1行だけ: 台本の上限（眉の線は60点まで）が15版の数のままで、18版は70点。数と骨が設計どおりの時に限る
    static void Judge(GameObject go)
    {
        var bad = Hitohako.HitohakoChecker.Check(go); var lines = File.ReadAllLines(Root + "/検査結果.txt"); File.WriteAllLines(Out("kensa.txt"), lines);
        var fails = lines.Where(l => l.StartsWith("不合格 ", StringComparison.Ordinal) && !Regex.IsMatch(l, "^不合格 [0-9]+ 件$")).ToArray(); if (fails.Length != bad) throw new Exception("検査の結果を読めない");
        var known = bad == 1 && fails[0].StartsWith("不合格 顔と目は揺れない", StringComparison.Ordinal) && lines.Any(l => l.Contains("Hitohako_face 0 / Hitohako_eye 0 / Hitohako_parts " + BrowPoints + " /")) && BrowOnBangs(go);
        if (bad != 0 && !known) throw new Exception("配布物の検査に不合格 " + bad + "件: " + string.Join(" / ", fails));
        Say("配布物の検査: 合格 " + lines.Count(l => l.StartsWith("合格 ", StringComparison.Ordinal)) + "件" + (known ? "。ほかの1件は、台本の上限が前の版のままの所（眉の線 " + BrowPoints + "点は設計どおりで、前髪の骨だけに付いている）" : "、不合格 0件"));
    }
    static bool BrowOnBangs(GameObject go)
    {
        var sway = new HashSet<Transform>(go.GetComponentsInChildren<VRCPhysBone>(true).SelectMany(p => p.rootTransform.GetComponentsInChildren<Transform>(true)));
        var body = go.GetComponentsInChildren<SkinnedMeshRenderer>(true).Single(s => s.name == "Body"); var bones = body.bones; var w = body.sharedMesh.boneWeights; var sub = Array.FindIndex(body.sharedMaterials, m => m.name == "Hitohako_parts");
        return body.sharedMesh.GetTriangles(sub).Distinct().SelectMany(i => new[] { (w[i].weight0, w[i].boneIndex0), (w[i].weight1, w[i].boneIndex1), (w[i].weight2, w[i].boneIndex2), (w[i].weight3, w[i].boneIndex3) })
            .Where(x => x.Item1 > .01f && sway.Contains(bones[x.Item2])).All(x => bones[x.Item2].name.StartsWith("bang", StringComparison.Ordinal));
    }
    static void Shots(GameObject go) // 配布物の「3. 確認画像」。プロジェクトの下にできるので、結果の置き場へ移す
    {
        var from = Hitohako.HitohakoChecker.Shots(go); Directory.CreateDirectory(Out("shots")); var all = Directory.GetFiles(from, "*.png");
        foreach (var f in all) File.Copy(f, Path.Combine(Out("shots"), Path.GetFileName(f)), true); Directory.Delete(from, true); Say("確認画像 " + all.Length + "枚");
    }
    static async Task Inspect()
    {
        var saved = Sha(Scene); var builder = Builder(); var errors = Issues(builder, Fresh().gameObject); if (errors != 0) { End("failed: SDK の画面に誤りが " + errors + "件ある"); return; }
        var made = Out("hitohako.vrca"); File.Copy(await DryRun(builder), made, true); Reload(made);
        Fresh(); if (Sha(Scene) != saved) { End("failed: 書き出しの試しで場面が変わった"); return; }
        End("ok 組み立て・検査・書き出しの試しに合格");
    }
    static int Issues(object builder, GameObject go) // SDK の画面に出る指摘を、そのまま書き出す。返すのは誤り（赤）の数
    {
        var type = typeof(VRCSdkControlPanel); type.GetMethod("ResetIssues", Any).Invoke(panel, null); builder.GetType().GetMethod("OnGUIAvatarCheck", Any).Invoke(builder, new object[] { go.GetComponent<VRCAvatarDescriptor>() });
        var text = new StringBuilder(); var n = new List<int>();
        foreach (var kind in new[] { "GUIErrors", "GUIWarnings", "GUIInfos", "GUIStats" })
        {
            var all = ((IDictionary)type.GetField(kind, Any).GetValue(panel)).Values.Cast<IEnumerable>().SelectMany(l => l.Cast<object>()).ToArray(); n.Add(all.Length);
            foreach (var i in all) { var f = i.GetType().GetField("issueText", Any); text.AppendLine(kind + "\t" + (f == null ? i : f.GetValue(i)).ToString().Replace("\n", " ")); }
        }
        File.WriteAllText(Out("sdk.txt"), text.ToString()); Say("SDK の画面の指摘: 誤り " + n[0] + "件、警告 " + n[1] + "件、お知らせ " + n[2] + "件"); return n[0];
    }
    static void Reload(string path) // 書き出した物を開き直して、中身がそろっているかを見る（PC 用なので、この Unity では描けない）
    {
        var bundle = AssetBundle.LoadFromFile(path); if (bundle == null) throw new Exception("書き出した物を開けない");
        try
        {
            var go = bundle.LoadAsset<GameObject>(bundle.GetAllAssetNames().First(a => a.EndsWith(".prefab", StringComparison.Ordinal))); var skins = go.GetComponentsInChildren<SkinnedMeshRenderer>(true); var human = go.GetComponent<Animator>().avatar; var d = go.GetComponent<VRCAvatarDescriptor>();
            var lost = go.GetComponentsInChildren<Component>(true).Count(c => c == null) + skins.Sum(s => s.bones.Count(b => b == null) + s.sharedMaterials.Count(m => m == null || m.shader == null)); var triangles = skins.Sum(s => Enumerable.Range(0, s.sharedMesh.subMeshCount).Sum(i => (long)s.sharedMesh.GetIndexCount(i))) / 3;
            var parts = new[] { ("人型", human != null && human.isValid && human.isHuman), ("口の形", d.VisemeSkinnedMesh != null && d.VisemeBlendShapes.Length == 15 && d.VisemeBlendShapes.All(s => d.VisemeSkinnedMesh.sharedMesh.GetBlendShapeIndex(s) >= 0)), ("表情の切り替え", d.baseAnimationLayers.Any(l => l.type == VRCAvatarDescriptor.AnimLayerType.FX && l.animatorController != null)), ("メニュー", d.expressionsMenu != null && d.expressionParameters != null), ("壊れた部品なし", lost == 0) };
            var missing = parts.Where(p => !p.Item2).Select(p => p.Item1).ToArray(); if (missing.Length != 0) throw new Exception("書き出した物に足りない: " + string.Join("、", missing));
            Say("書き出した物を開き直した: 形 " + skins.Length + "、三角形 " + triangles + "、揺れ " + go.GetComponentsInChildren<VRCPhysBone>(true).Length + "、" + string.Join("・", parts.Select(p => p.Item1)));
        }
        finally { bundle.Unload(true); }
    }

    // ---- 送る前の書き出しの試し（通信なし。だめなら、VRChat に何も作らずに止まる）
    // SDK は書き出しの途中で、開いている場面をファイルへ保存する。だから、道具と一緒に消える写しの場面を開いて、その中の一時的な複製で試す
    static async Task<string> DryRun(IVRCSdkAvatarBuilderApi builder)
    {
        File.Copy(Scene, Dry, true); AssetDatabase.ImportAsset(Dry); EditorSceneManager.OpenScene(Dry); var target = Only().gameObject; var dry = UnityEngine.Object.Instantiate(target); dry.name = target.name + "_書き出し"; target.SetActive(false);
        try { dry.GetComponent<PipelineManager>().AssignId(PipelineManager.ContentType.avatar); VRC_SdkBuilder.ActiveBuildType = VRC_SdkBuilder.BuildType.Publish; var path = await builder.Build(dry); Say("書き出しの試しは合格 " + (new FileInfo(path).Length / 1048576f).ToString("0.0", CultureInfo.InvariantCulture) + "MB"); return path; }
        finally { if (dry != null) UnityEngine.Object.DestroyImmediate(dry); EditorSceneManager.OpenScene(Scene); }
    }

    // ---- 3節: 送る・読み直す（画面あり）
    static void TickPanel(bool verify)
    {
        if (phase == 0) { if (Since < 10) return; NotBegun(); Say("Unity が開きました。描画=" + SystemInfo.graphicsDeviceName); EditorSceneManager.OpenScene(Scene); Only(); OpenPanel(); Next(); }
        else if (phase == 1)
        {
            if (!APIUser.IsLoggedIn || APIUser.CurrentUser == null) { if (Since > 60 && !told) { told = true; Say("本人の操作待ち: VRChat のログインが切れています。Unity の「VRChat SDK」の窓でログインしてください"); } return; }
            Say("本人のログインで開けました"); Next();
        }
        else if (phase == 2) { if (Since < 15) return; if (!verify) Warm(); Next(); } // パネルが Builder の画面を作り終えるまで少し待つ
        else if (phase == 3) { if (!Warmed()) return; task = verify ? Reread() : Send(); Next(); }
        else Finished();
    }

    static string FullId()
    {
        var ids = Regex.Matches(File.ReadAllText(Own), OwnId + "-[0-9a-f-]{27}").Cast<Match>().Select(m => m.Value).Distinct().ToArray(); if (ids.Length != 1) throw new Exception("本人の今のアバターの ID が1つに決まらない"); return ids[0];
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
    static void SetId(PipelineManager pipe, string id) { pipe.blueprintId = id; PrefabUtility.RecordPrefabInstancePropertyModifications(pipe); } // 組み立てた物は prefab の実体なので、記録しないと保存されない

    static async Task Send()
    {
        var me = APIUser.CurrentUser; var saved = Sha(Scene); var pipe = Fresh();
        if (File.Exists(State("sending")) || File.Exists(State("sent"))) { End("failed: 送信の印が残っている"); return; }
        if (!me.canPublishAvatars) { End("failed: このアカウントはアバターを送れない"); return; }
        var own = await VRCApi.GetAvatar(FullId(), true); if (own.AuthorId != me.id) { End("failed: 本人の今のアバターと作者が違うアカウント"); return; }
        var mine = await Mine(); var same = mine.Count(a => a.name == AvatarName); Say("照合: 本人のアカウント、送る権限あり、自分のアバター " + mine.Count + "件、同じ名前 " + same + "件");
        if (same != 0) { End("failed: 同じ名前のアバターがもうある"); return; } if (mine.All(a => a.id != own.ID)) { End("failed: 一覧に本人の今のアバターが無い"); return; }

        Say("送る前に、書き出しだけを試しています"); Begun(); await DryRun(Builder());
        pipe = Fresh(); if (Sha(Scene) != saved) { End("failed: 書き出しの試しで場面が変わった"); return; } var target = pipe.gameObject; var builder = Builder(); // どちらも、場面を開き直した後の物
        // 開き直した直後は、SDK の画面の一覧に、閉じた場面のアバターが残っている。その間にこちらから選ばせると、消えた物の名前を読んで落ちる。SDK が1秒ごとの見直しで、この1体に替えるのを待つ
        var shown = target.GetComponent<VRCAvatarDescriptor>(); panel.Focus(); for (var n = 0; panel.rootVisualElement.Q<AvatarSelector>()?.SelectedAvatar != shown; n++) { if (n >= 60) { End("failed: SDK の画面が、開き直した場面に替わらない"); return; } await Task.Delay(1000); }
        await Task.Delay(5000);

        File.WriteAllLines(State("before"), mine.Select(Line)); if (File.Exists(State("id"))) File.Delete(State("id"));
        var guard = new AvatarIdGuard(builder, () => pipe.blueprintId, v => SetId(pipe, v), mine.Select(a => a.id)); var agreed = false; var uploading = false;
        builder.OnSdkBuildStart += (s, e) => { guard.Check(); if (!agreed) Say("権利の確認が済みました。書き出しています"); agreed = true; };
        builder.OnSdkUploadStart += (s, e) => { guard.Check(); uploading = true; Say("送信を始めました"); };
        builder.OnSdkBuildError += (s, e) => guard.Keep(); builder.OnSdkBuildFinish += (s, e) => guard.Keep(); builder.OnSdkUploadError += (s, e) => guard.Keep();
        var avatar = new VRCAvatar { Name = AvatarName, Description = "", Tags = new List<string>(), ReleaseStatus = "private" };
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
            File.Move(State("sending"), Out("sending.absent")); End("failed: サーバーに無い（送信は成立していない）。" + others); return;
        }
        if (a.PendingUpload) { End("要確認 予約だけが残っている " + id + "。" + others); return; }
        var mine = a.AuthorId == APIUser.CurrentUser.id; var line = id + " 作者=" + (mine ? "本人" : "違う") + " 公開設定=" + a.ReleaseStatus + " 版=" + a.Version + " 名前=" + (a.Name == AvatarName ? "同じ" : "違う") + " 対応=" + string.Join(",", (a.UnityPackages ?? new List<VRCUnityPackage>()).Select(p => p.Platform).Distinct()) + "。" + others;
        if (!mine || a.ReleaseStatus == "hidden") { End("要確認 " + line); return; }
        Mark("sent", line); var pipe = Only(); SetId(pipe, id); EditorUtility.SetDirty(pipe); EditorSceneManager.MarkSceneDirty(pipe.gameObject.scene); var kept = EditorSceneManager.SaveScene(pipe.gameObject.scene) && File.ReadAllText(Scene).Contains(id);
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
