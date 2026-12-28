// BOXP-1397（本人の承認 CD-12）: 「ひとはこ」第26版の複製を、本人の編集用プロジェクトで組み立てて検査し、顔の追従と肩のちびコハコを付けて、新しい別のアバターとして非公開で1体だけ送る。
// 仕様: Obsidian vault Projects/hitohako-3d/vrchat-upload-spec.md（26版で違う所は10節）。run.sh が一時的にプロジェクトへ置き、終わったら消す。
// - 送り方（照合・予約・見張り・読み直し）は、18版（lolice #2210）・21版（#2217・#2219）・23版（#2234）と BOXP-1436（#2201）で本番を通った物と同じ。
// - 18版・21版・23版のファイルと場面はそのまま残す。26版は、名前と番号を変えた一式を、別の場所に並べて置く。
// - ログイン・権利の確認の窓の操作はしない（SDK の公開 API BuildAndUpload が出す窓を、本人が画面で判断する）。
// - VRChat に予約を作る前に「sending」を残す。それがある間、この道具は二度と送らない（Verify は読むだけ）。
// - 書き出すのは決めた文だけ。作者の名前・メール・認証情報は書かない。
using System; using System.Collections; using System.Collections.Generic; using System.Globalization; using System.IO; using System.Linq; using System.Reflection; using System.Security.Cryptography; using System.Text; using System.Text.RegularExpressions; using System.Threading.Tasks;
using UnityEditor; using UnityEditor.Animations; using UnityEditor.SceneManagement; using UnityEngine; using UnityEngine.UIElements;
using VRC.Core; using VRC.SDK3A.Editor; using VRC.SDK3A.Editor.Elements; using VRC.SDK3.Avatars.Components; using VRC.SDK3.Dynamics.Constraint.Components; using VRC.SDK3.Dynamics.PhysBone.Components; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api;

public static class HitohakoUpload
{
    const string K = "hitohako26.", Root = "Assets/Hitohako26", Scene = "Assets/Scenes/Hitohako26.unity", Dry = "Assets/HitohakoUpload/DryRun.unity", ObjectName = "Hitohako", AvatarName = "ひとはこ 第26版";
    const string Own = "Assets/Scenes/SampleScene.unity", OwnId = "avtr_6b1ce8f3"; // 本人の今のアバター。その作者が、ログインしている人と同じかを見るためだけに読む
    const int TrackingChecks = 7; // 配布物の検査のうち、顔の追従を付けた時に出る項目の数
    static readonly string[] SwayChecks = { "合格  揺れの二重設定がない", "合格  胸元は控えめに付いて行くだけ" }; // 揺れの項目
    static readonly string[] KohakoChecks = { "合格  ちびコハコの肩の場所", "合格  ちびコハコは上の胸の骨に付く", "合格  ちびコハコの切り替えは", "合格  ちびコハコの動きは", "合格  ちびコハコの揺れ1つと制約", "合格  メニューの一番上に「ちびコハコ」が並ぶ", "合格  ちびコハコのメニューに「よぶ」があり", "合格  SDK の性能ランク（PC。ちびコハコ付き。" }; // 26版で増えた、肩のちびコハコの項目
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
        var scene = EditorSceneManager.NewScene(NewSceneSetup.DefaultGameObjects, NewSceneMode.Single); var made = Hitohako26.HitohakoBuilder.Build(); Hitohako26.HitohakoFaceTracking.Add(made); Hitohako26.HitohakoChecker.AddKohako(made); Only();
        if (!EditorSceneManager.SaveScene(scene, Scene)) throw new Exception("新しい場面を保存できない");
        var go = Fresh().gameObject; Say("組み立てて顔の追従と肩のちびコハコを付け、新しい場面に保存しました"); Judge(go); Shots(go); Faces(go); Looks(go);
    }
    static void Judge(GameObject go) // 配布物の検査。1つでも不合格なら止まる
    {
        var bad = Hitohako26.HitohakoChecker.Check(go); var lines = File.ReadAllLines(Root + "/検査結果.txt"); File.WriteAllLines(Out("kensa.txt"), lines);
        var fails = lines.Where(l => l.StartsWith("不合格 ", StringComparison.Ordinal) && !Regex.IsMatch(l, "^不合格 [0-9]+ 件$")).ToArray(); if (bad != 0) throw new Exception("配布物の検査に不合格 " + bad + "件: " + string.Join(" / ", fails)); if (fails.Length != 0) throw new Exception("検査の結果を読めない");
        int good = lines.Count(l => l.StartsWith("合格 ", StringComparison.Ordinal)), track = lines.Count(l => l.StartsWith("合格  顔の追従", StringComparison.Ordinal)); if (track != TrackingChecks) throw new Exception("顔の追従の検査が " + track + "件しかない（" + TrackingChecks + "件のはず）");
        foreach (var want in SwayChecks.Concat(KohakoChecks)) if (lines.Count(l => l.StartsWith(want, StringComparison.Ordinal)) != 1) throw new Exception("揺れかちびコハコの検査が無い: " + want);
        Say("配布物の検査: 合格 " + good + "件（うち顔の追従 " + track + "件、ちびコハコ " + KohakoChecks.Length + "件）、不合格 0件");
    }
    static void Shots(GameObject go) // 配布物の「3. 確認画像」。プロジェクトの下にできるので、結果の置き場へ移す
    {
        var from = Hitohako26.HitohakoChecker.Shots(go); Directory.CreateDirectory(Out("shots")); var all = Directory.GetFiles(from, "*.png");
        foreach (var f in all) File.Copy(f, Path.Combine(Out("shots"), Path.GetFileName(f)), true); Directory.Delete(from, true); Say("確認画像 " + all.Length + "枚");
    }

    // ---- 追従の動きの試し。表 follow.tsv: 名前・日本語の名前・制御表へ入れる値・落ち着いた後の形の強さ（手元の模擬の値。書いていない形は 0）
    struct Row { public string Name, Title; public Dictionary<string, float> Set, Want; }
    static Dictionary<string, float> Pairs(string s) { return s.Split(new[] { ',' }, StringSplitOptions.RemoveEmptyEntries).Select(p => p.Split('=')).ToDictionary(p => p[0], p => float.Parse(p[1], CultureInfo.InvariantCulture)); }
    static Row[] Rows() { return File.ReadAllLines(Env("FOLLOW")).Select(l => l.Split('\t')).Select(c => new Row { Name = c[0], Title = c[1], Set = Pairs(c[2]), Want = Pairs(c[3]) }).ToArray(); }
    static void Faces(GameObject src) // 表の強さにした顔の絵。光・向き・大きさは「3. 確認画像」の表情と同じ
    {
        var go = UnityEngine.Object.Instantiate(src); src.SetActive(false); var light = new GameObject("_light").AddComponent<Light>(); light.type = LightType.Directional; light.intensity = 1; light.transform.rotation = Quaternion.Euler(38, 220, 0);
        var cam = new GameObject("_cam").AddComponent<Camera>(); cam.clearFlags = CameraClearFlags.SolidColor; cam.backgroundColor = new Color(.97f, .97f, .98f); cam.fieldOfView = 14; cam.nearClipPlane = .05f; cam.allowMSAA = true; var look = Quaternion.Euler(0, 15, 0) * Vector3.forward; cam.transform.position = new Vector3(0, 1.487f, 0) + look * (.13f / Mathf.Tan(7 * Mathf.Deg2Rad)); cam.transform.rotation = Quaternion.LookRotation(-look);
        var lights = UnityEngine.Object.FindObjectsOfType<Light>().Where(l => l != light && l.enabled).ToArray(); foreach (var l in lights) l.enabled = false; var mode = RenderSettings.ambientMode; var ambient = RenderSettings.ambientLight; RenderSettings.ambientMode = UnityEngine.Rendering.AmbientMode.Flat; RenderSettings.ambientLight = new Color(.6f, .6f, .6f); DynamicGI.UpdateEnvironment();
        try
        {
            var body = go.GetComponentsInChildren<SkinnedMeshRenderer>(true).Single(s => s.name == "Body"); var mesh = body.sharedMesh; foreach (var s in go.GetComponentsInChildren<SkinnedMeshRenderer>()) { s.updateWhenOffscreen = true; s.forceMatrixRecalculationPerRender = true; } var rows = Rows();
            for (var n = 0; n < rows.Length; n++)
            {
                for (var i = 0; i < mesh.blendShapeCount; i++) body.SetBlendShapeWeight(i, rows[n].Want.TryGetValue(mesh.GetBlendShapeName(i), out var w) ? w : 0);
                var rt = new RenderTexture(700, 700, 24, RenderTextureFormat.ARGB32, RenderTextureReadWrite.sRGB) { antiAliasing = 8 }; cam.targetTexture = rt; cam.Render(); var was = RenderTexture.active; RenderTexture.active = rt; var picture = new Texture2D(700, 700, TextureFormat.RGB24, false); picture.ReadPixels(new Rect(0, 0, 700, 700), 0, 0); picture.Apply(); RenderTexture.active = was;
                File.WriteAllBytes(Path.Combine(Out("shots"), "07_follow_" + n.ToString("00") + "_" + rows[n].Name + ".png"), picture.EncodeToPNG()); cam.targetTexture = null; UnityEngine.Object.DestroyImmediate(rt); UnityEngine.Object.DestroyImmediate(picture);
            }
            Say("追従で動いた時の顔の絵 " + rows.Length + "枚");
        }
        finally { foreach (var l in lights) if (l != null) l.enabled = true; RenderSettings.ambientMode = mode; RenderSettings.ambientLight = ambient; src.SetActive(true); foreach (var o in new[] { go, light.gameObject, cam.gameObject }) UnityEngine.Object.DestroyImmediate(o); }
    }
    // 26版で足した絵: 肩のちびコハコ（4方向）と、模様の光（明るい所・夕方・暗い所を、光を消した物と並べる）。向きと大きさは手元の絵（26版の確認ページ）と同じ。どれも写しに対して行い、材質のファイルは変えない。撮れない時は、知らせるだけで止めない
    static void Looks(GameObject src)
    {
        var data = Hitohako26.HitohakoData.Load(); var go = UnityEngine.Object.Instantiate(src); src.SetActive(false); var light = new GameObject("_light").AddComponent<Light>(); light.type = LightType.Directional; var cam = new GameObject("_cam").AddComponent<Camera>(); cam.clearFlags = CameraClearFlags.SolidColor; cam.nearClipPlane = .05f; cam.fieldOfView = 8; cam.allowMSAA = true; var dark = new List<Material>();
        var lights = UnityEngine.Object.FindObjectsOfType<Light>().Where(l => l != light && l.enabled).ToArray(); foreach (var l in lights) l.enabled = false; var mode = RenderSettings.ambientMode; var ambient = RenderSettings.ambientLight; RenderSettings.ambientMode = UnityEngine.Rendering.AmbientMode.Flat; var n = 0;
        // yaw は本人の左へ回る向きが正。x は画面の右（本人の左）へずらす量
        void Snap(string name, int yaw, float x, float y, float h, int wide, int high, float power, float around, Color back)
        {
            light.intensity = power; RenderSettings.ambientLight = new Color(around, around, around); DynamicGI.UpdateEnvironment(); cam.backgroundColor = back; var from = Quaternion.Euler(0, -yaw, 0) * Vector3.forward; cam.transform.rotation = Quaternion.LookRotation(-from); cam.transform.position = new Vector3(0, y, 0) + cam.transform.right * x + from * (h * .5f / Mathf.Tan(cam.fieldOfView * .5f * Mathf.Deg2Rad)); light.transform.rotation = Quaternion.Euler(38, 205 - yaw, 0);
            var rt = new RenderTexture(wide, high, 24, RenderTextureFormat.ARGB32, RenderTextureReadWrite.sRGB) { antiAliasing = 8 }; cam.targetTexture = rt; cam.aspect = (float)wide / high; cam.Render(); var was = RenderTexture.active; RenderTexture.active = rt; var picture = new Texture2D(wide, high, TextureFormat.RGB24, false); picture.ReadPixels(new Rect(0, 0, wide, high), 0, 0); picture.Apply(); RenderTexture.active = was;
            File.WriteAllBytes(Path.Combine(Out("shots"), name + ".png"), picture.EncodeToPNG()); cam.targetTexture = null; UnityEngine.Object.DestroyImmediate(rt); UnityEngine.Object.DestroyImmediate(picture); n++;
        }
        try
        {
            // 腕を下ろした立ち姿。編集中は補助の骨が動かないので、配布物の確認画像と同じ計算をここで行う
            var bone = go.GetComponentsInChildren<Transform>(true).GroupBy(t => t.name).ToDictionary(g => g.Key, g => g.First()); var rest = bone.ToDictionary(p => p.Key, p => p.Value.rotation); var down = new Dictionary<string, Quaternion> { { "upperArmL", Quaternion.Euler(0, 0, 74) }, { "upperArmR", Quaternion.Euler(0, 0, -74) } };
            void Turn(string b, Quaternion q) { bone[b].localRotation = Quaternion.Inverse(rest[bone[b].parent.name]) * q * rest[b]; }
            foreach (var p in down) Turn(p.Key, p.Value); foreach (var c in data.constraints) if (down.TryGetValue(c.source, out var q)) Turn(c.bone, Quaternion.Slerp(Quaternion.identity, q, c.weight));
            foreach (var r in go.GetComponentsInChildren<SkinnedMeshRenderer>()) { r.updateWhenOffscreen = true; r.forceMatrixRecalculationPerRender = true; }
            var idle = AssetDatabase.LoadAssetAtPath<AnimationClip>(Root + "/Kohako/Generated/Animations/Navi_Motion_Float.anim"); if (idle != null) idle.SampleAnimation(go.transform.Find(Navi).gameObject, 1); // 浮いている時の姿
            var paper = new Color(.97f, .97f, .98f); foreach (var (yaw, x) in new[] { (0, .12f), (38, .04f), (90, -.04f), (180, -.12f) }) Snap("08_kohako_" + yaw.ToString("000"), yaw, x, 1.38f, .86f, 720, 720, 1, .6f, paper);
            var cloth = go.GetComponentsInChildren<SkinnedMeshRenderer>(true).Where(r => r.sharedMaterials.Any(Shining)).ToArray(); if (cloth.Length == 0) throw new Exception("光る材質が見つからない");
            foreach (var on in new[] { true, false })
            {
                if (!on) foreach (var r in cloth) r.sharedMaterials = r.sharedMaterials.Select(m => { if (!Shining(m)) return m; var copy = new Material(m); copy.SetFloat("_UseEmission", 0); dark.Add(copy); return copy; }).ToArray();
                foreach (var (name, power, around, back) in new[] { ("akarui", 1f, .6f, new Color(.93f, .95f, .96f)), ("yugata", .45f, .27f, new Color(.35f, .38f, .43f)), ("kurai", .1f, .06f, new Color(.08f, .09f, .11f)) }) foreach (var yaw in new[] { 0, 180 }) Snap("09_hikari_" + name + "_" + yaw.ToString("000") + (on ? "_on" : "_off"), yaw, 0, 1.055f, .92f, 600, 700, power, around, back);
            }
            Say("ちびコハコと、模様の光の絵 " + n + "枚");
        }
        catch (Exception e) { Say("ちびコハコと、模様の光の絵は途中で止まりました（" + n + "枚まで。" + Why(e) + "）"); }
        finally { foreach (var l in lights) if (l != null) l.enabled = true; RenderSettings.ambientMode = mode; RenderSettings.ambientLight = ambient; src.SetActive(true); foreach (var o in new UnityEngine.Object[] { go, light.gameObject, cam.gameObject }.Concat(dark)) UnityEngine.Object.DestroyImmediate(o); }
    }
    static bool Shining(Material m) { return m != null && m.HasProperty("_UseEmission") && m.GetFloat("_UseEmission") > .5f; }

    // 書き出した物の制御表へ値を入れて動かし、形の強さを手元の模擬と比べる。知らせるだけで、違っても止めない
    static void Follow(GameObject prefab)
    {
        var text = new StringBuilder(); var off = 0; var count = 0;
        try
        {
            foreach (var row in Rows())
            {
                var go = UnityEngine.Object.Instantiate(prefab);
                try
                {
                    var d = go.GetComponent<VRCAvatarDescriptor>(); var an = Started(go); var unknown = row.Set.Where(v => !Put(an, v.Key, v.Value)).Select(v => v.Key).ToArray();
                    for (var i = 0; i < 240; i++) an.Update(1 / 60f);
                    var body = d.VisemeSkinnedMesh; var mesh = body.sharedMesh; var wrong = new List<string>();
                    for (var i = 0; i < mesh.blendShapeCount; i++) { var name = mesh.GetBlendShapeName(i); var got = Mathf.Clamp(body.GetBlendShapeWeight(i), 0, 100); var want = row.Want.TryGetValue(name, out var w) ? w : 0; if (Mathf.Abs(got - want) > 2) wrong.Add(name + " " + got.ToString("0.0", CultureInfo.InvariantCulture) + "（模擬 " + want.ToString("0.0", CultureInfo.InvariantCulture) + "）"); }
                    count++; if (wrong.Count != 0 || unknown.Length != 0) off++; text.AppendLine(row.Title + "\t" + (wrong.Count == 0 ? "同じ" : "違う " + string.Join("、", wrong)) + (unknown.Length == 0 ? "" : "\t無い名前 " + string.Join("、", unknown)));
                }
                finally { UnityEngine.Object.DestroyImmediate(go); }
            }
            Say("追従の動きの試し: " + count + "通りのうち、手元の模擬と違う物 " + off + "通り");
        }
        catch (Exception e) { text.AppendLine("途中で止まった " + Why(e)); Say("追従の動きの試しは途中で止まりました（" + count + "通りまで。" + Why(e) + "）"); }
        File.WriteAllText(Out("follow.txt"), text.ToString());
    }

    static Animator Started(GameObject go) // 書き出した物の写しに、その中の FX の制御表を付けて動かし始める
    {
        var an = go.GetComponent<Animator>(); an.cullingMode = AnimatorCullingMode.AlwaysAnimate; an.runtimeAnimatorController = go.GetComponent<VRCAvatarDescriptor>().baseAnimationLayers.First(l => l.type == VRCAvatarDescriptor.AnimLayerType.FX).animatorController; an.Rebind(); an.Update(0); return an;
    }
    static bool Put(Animator an, string name, float v) // 制御表へ値を1つ入れる。その名前が無ければ false
    {
        var p = an.parameters.FirstOrDefault(q => q.name == name); if (p == null) return false; if (p.type == AnimatorControllerParameterType.Bool) an.SetBool(name, v > .5f); else if (p.type == AnimatorControllerParameterType.Int) an.SetInteger(name, Mathf.RoundToInt(v)); else an.SetFloat(name, v); return true;
    }

    // ---- 書き出した物の、肩のちびコハコの場所と切り替え・揺れの値・模様の光の値（10節の表）。知らせるだけで、違っても止めない
    const string Navi = "KohakoNavi"; static readonly string[] NaviNames = { "Navi/Show", "Navi/Side", "Navi/Place", "Navi/Talk", "Navi/Say", "Navi/Face", "Navi/Call", "Navi/On" }, Places = { "ShoulderL", "ShoulderR", "TalkL", "TalkR", "Front", "Top" }, Smiles = { "soft", "joy_eye", "mouth_joy", "surprise", "shy" };
    [Serializable] class NaviExpect { public float[] shoulder = null; }
    [Serializable] class NaviFile { public NaviExpect expect = null; }
    static bool Near(float a, float b) { return Mathf.Abs(a - b) < .002f; }
    // いまの姿を1行にする: 場所・向き・大きさ・出ているか・顔
    static string Seen(Transform root)
    {
        var body = root.Find(Navi + "/Body"); var turn = body.Find("Turn"); var pop = turn.Find("Size/Pop"); var skin = pop.GetComponentInChildren<SkinnedMeshRenderer>(true); var at = body.GetComponent<VRCPositionConstraint>(); var way = turn.GetComponent<VRCRotationConstraint>();
        var w = Enumerable.Range(0, Places.Length).Select(i => at.Sources[i].Weight).ToArray(); var here = Array.FindIndex(w, v => v > .99f); var place = here >= 0 && Near(w.Sum(), w[here]) ? Places[here] : "途中"; var facing = way.Sources[1].Weight > .99f && way.Sources[0].Weight < .01f ? "こちら" : way.Sources[0].Weight > .99f && way.Sources[1].Weight < .01f ? "前" : "途中";
        var face = Smiles.Where(s => skin.GetBlendShapeWeight(skin.sharedMesh.GetBlendShapeIndex(s)) > 99).ToArray(); return (body.gameObject.activeSelf ? "出ている" : "しまった") + " " + (body.gameObject.activeSelf ? place + " " + facing + " " + (face.Length == 0 ? "ふだん" : string.Join("+", face)) + " " : "") + "大きさ" + pop.localScale.x.ToString("0.###", CultureInfo.InvariantCulture);
    }
    static void Kohako(GameObject prefab)
    {
        var text = new StringBuilder(); var off = 0; var count = 0; void T(bool ok, string s) { count++; if (!ok) off++; text.AppendLine((ok ? "同じ" : "違う") + "\t" + s); }
        try
        {
            var data = Hitohako26.HitohakoData.Load(); var bones = prefab.GetComponentsInChildren<VRCPhysBone>(true);
            foreach (var c in data.physbones)
            {
                var p = bones.Where(q => q.rootTransform != null && q.rootTransform.name == c.root).ToArray(); var touch = VRC.Dynamics.VRCPhysBoneBase.AdvancedBool.False;
                T(p.Length == 1 && Near(p[0].pull, c.pull) && Near(p[0].spring, c.spring) && Near(p[0].stiffness, c.stiffness) && Near(p[0].gravity, c.gravity) && Near(p[0].gravityFalloff, c.falloff) && Near(p[0].immobile, c.immobile) && Near(p[0].maxAngleX, c.maxAngle) && Near(p[0].radius, c.radius) && p[0].colliders.Count(q => q != null) == c.colliders.Length && (p[0].allowGrabbing == touch) == c.noTouch && (p[0].allowCollision == touch) == c.noTouch, "揺れの値 " + c.name);
            }
            T(bones.Length == data.physbones.Length + 1 && bones.Count(q => q.rootTransform != null && q.transform.IsChildOf(prefab.transform.Find(Navi))) == 1, "揺れの部品は、ひとはこ " + data.physbones.Length + " とちびコハコ 1（全部で " + bones.Length + "）");
            var all = prefab.GetComponentsInChildren<SkinnedMeshRenderer>(true).SelectMany(r => r.sharedMaterials).Where(m => m != null).Distinct().ToArray(); var table = data.materials.Single(m => m.name == "cloth"); var lit = all.Where(Shining).ToArray();
            T(lit.Length == 1 && lit[0].name.StartsWith("Hitohako_cloth", StringComparison.Ordinal) && lit[0].GetTexture("_EmissionMap") != null && table.floats.Where(f => f.k.Contains("Emission")).All(f => Near(lit[0].GetFloat(f.k), f.v)) && table.colors.Where(f => f.k.Contains("Emission")).All(f => { var v = lit[0].GetColor(f.k); return Near(v.r, f.v[0]) && Near(v.g, f.v[1]) && Near(v.b, f.v[2]); }), "模様の光の値。光る材質は服だけ（" + string.Join("、", lit.Select(m => m.name)) + "）");
            var top = prefab.GetComponent<VRCAvatarDescriptor>().expressionsMenu.controls.Select(c => c.name).ToArray(); T(top.Contains("ちびコハコ"), "メニューの一番上に「ちびコハコ」がある（" + string.Join("、", top) + "）");

            var stand = UnityEngine.Object.Instantiate(prefab);
            try // 場所は、制御表を付ける前の立ち姿で見る
            {
                var want = JsonUtility.FromJson<NaviFile>(File.ReadAllText(Root + "/Kohako/Data/navi.json")).expect.shoulder; var up = stand.GetComponent<Animator>().GetBoneTransform(HumanBodyBones.UpperChest); var chest = up == null ? null : up.Cast<Transform>().FirstOrDefault(t => t.name.StartsWith("KohakoNavi_Chest", StringComparison.Ordinal)); var far = -1f;
                if (chest != null) { var p = stand.transform.InverseTransformPoint(chest.Find("ShoulderL").position); far = Vector3.Distance(new Vector3(-p.x, p.y, p.z), new Vector3(want[0], want[1], want[2])); }
                T(chest != null && far < .01f, "ちびコハコの肩の点が、上の胸の骨に付いている（決めた場所とのずれ " + (far * 1000).ToString("0.0", CultureInfo.InvariantCulture) + "mm）");
            }
            finally { UnityEngine.Object.DestroyImmediate(stand); }

            foreach (var (set, want) in new[] { ("", "出ている ShoulderL 前 ふだん 大きさ1"), ("Navi/Side=1", "出ている ShoulderR 前 ふだん 大きさ1"), ("Navi/Talk=1", "出ている TalkL こちら ふだん 大きさ1"), ("Navi/Place=1", "出ている Front 前 ふだん 大きさ1"), ("Navi/Place=2", "出ている Front こちら ふだん 大きさ1"), ("Navi/Place=3", "出ている Top 前 ふだん 大きさ1"),
                ("Navi/Face=1", "出ている ShoulderL 前 joy_eye+mouth_joy 大きさ1"), ("Navi/Face=2", "出ている ShoulderL 前 surprise 大きさ1"), ("Navi/Face=3", "出ている ShoulderL 前 shy 大きさ1"), ("Navi/Show=0", "しまった 大きさ0.001") })
            {
                var go = UnityEngine.Object.Instantiate(prefab);
                try { var an = Started(go); var missing = Pairs(set).Where(v => !Put(an, v.Key, v.Value)).Select(v => v.Key).ToArray(); for (var i = 0; i < 240; i++) an.Update(1 / 60f); var got = Seen(go.transform); T(got == want && missing.Length == 0, "切り替え " + (set == "" ? "何も入れない" : set) + ": " + got + (got == want ? "" : "（決まりは " + want + "）") + (missing.Length == 0 ? "" : " 無い名前 " + string.Join("、", missing))); }
                finally { UnityEngine.Object.DestroyImmediate(go); }
            }
            Call(prefab, T);
        }
        catch (Exception e) { off++; text.AppendLine("途中で止まった " + Why(e)); }
        File.WriteAllText(Out("kohako.txt"), text.ToString()); Say("ちびコハコの切り替え・揺れの値・模様の光の値: " + count + "項目のうち、決まりと違う物 " + off + "項目");
    }
    // 「よぶ」: 押すとこちらを向き、離してから20秒で戻る。設定を変える部品（VRCAvatarParameterDriver）は VRChat の中でしか働かないので、その部品に書いてある値を、同じ時にこちらで入れる
    static void Call(GameObject prefab, Action<bool, string> T)
    {
        var layer = AssetDatabase.LoadAssetAtPath<AnimatorController>(Root + "/Kohako/Generated/KohakoNavi_FX.controller").layers.Single(l => l.name == "Navi Call"); var drives = layer.stateMachine.states.ToDictionary(s => s.state.name, s => s.state.behaviours.OfType<VRCAvatarParameterDriver>().SelectMany(b => b.parameters).ToDictionary(p => p.name, p => p.value));
        var go = UnityEngine.Object.Instantiate(prefab);
        try
        {
            var an = Started(go); var at = Enumerable.Range(0, an.layerCount).Where(i => an.GetLayerName(i).Contains("Navi Call")).DefaultIfEmpty(-1).First(); if (at < 0) { T(false, "「よぶ」の段が、書き出した物に無い"); return; }
            bool In(string s) { return an.GetCurrentAnimatorStateInfo(at).shortNameHash == Animator.StringToHash(s); } void Drive(string s) { foreach (var p in drives[s]) Put(an, p.Key, p.Value); }
            float turned = -1, back = -1; bool pressed = false, waiting = false; const int Down = 30, Up = 48; // 0.5秒で押し、0.8秒で離す
            for (var i = 0; i < 27 * 60 && back < 0; i++)
            {
                if (i == Down) Put(an, "Navi/Call", 1); else if (i == Up) Put(an, "Navi/Call", 0); an.Update(1 / 60f);
                if (In("Press") && !pressed) Drive("Press"); pressed = In("Press"); if (waiting && !In("Turned")) Drive("Back"); waiting = In("Turned"); // 「Back」は1コマで通り過ぎるので、向いている段から出た時に入れる
                if (i > Down && turned < 0 && Seen(go.transform).StartsWith("出ている TalkL こちら", StringComparison.Ordinal)) turned = (i - Down) / 60f; if (turned > 0 && i > Up + 60 && Seen(go.transform).StartsWith("出ている ShoulderL 前", StringComparison.Ordinal)) back = (i - Up) / 60f;
            }
            T(turned > 0 && turned < 2 && back > 19.5f && back < 22.5f, "「よぶ」: 押してから " + turned.ToString("0.0", CultureInfo.InvariantCulture) + "秒でこちらを向き、離してから " + back.ToString("0.0", CultureInfo.InvariantCulture) + "秒で左の肩へ戻る（設定を変える部品の代わりに、同じ値を道具が入れた）");
        }
        finally { UnityEngine.Object.DestroyImmediate(go); }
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
            var fx = d.baseAnimationLayers.First(l => l.type == VRCAvatarDescriptor.AnimLayerType.FX).animatorController; var sync = d.expressionParameters; var table = Hitohako26.HitohakoData.Load().ft;
            var parts = new[] { ("人型", human != null && human.isValid && human.isHuman), ("口の形", d.VisemeSkinnedMesh != null && d.VisemeBlendShapes.Length == 15 && d.VisemeBlendShapes.All(s => d.VisemeSkinnedMesh.sharedMesh.GetBlendShapeIndex(s) >= 0)), ("表情の切り替え", fx != null), ("メニュー", d.expressionsMenu != null && sync != null), ("壊れた部品なし", lost == 0),
                ("追従の形", table.shapes.Concat(table.own).All(s => d.VisemeSkinnedMesh.sharedMesh.GetBlendShapeIndex(s) >= 0)), ("追従の入り切り", new[] { "EyeTrackingActive", "LipTrackingActive", "FT/v2/JawOpen", "HitohakoFace" }.All(n => sync != null && sync.parameters.Any(p => p.name == n))), ("同期する量", sync != null && sync.CalcTotalCost() <= 256), ("ちびコハコ", skins.Count(s => s.sharedMesh.name.StartsWith(Navi, StringComparison.Ordinal)) == 1), ("ちびコハコの設定", NaviNames.All(n => sync != null && sync.parameters.Any(p => p.name == n))) };
            var missing = parts.Where(p => !p.Item2).Select(p => p.Item1).ToArray(); if (missing.Length != 0) throw new Exception("書き出した物に足りない: " + string.Join("、", missing));
            Say("書き出した物を開き直した: 形 " + skins.Length + "、三角形 " + triangles + "、揺れ " + go.GetComponentsInChildren<VRCPhysBone>(true).Length + "、" + string.Join("・", parts.Select(p => p.Item1)) + "。同期 " + sync.CalcTotalCost() + " / 256、動き " + fx.animationClips.Length); Follow(go); Kohako(go);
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
