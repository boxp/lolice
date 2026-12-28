// BOXP-1493（本人の承認 CD-08）: 共通素体 v4 の「ひとはこ」6着（sets.tsv）を、本人の編集用プロジェクトで1着ずつ組み立てて検査し、1着ずつ別の新しいアバターとして非公開で送る。
// 仕様: Obsidian vault Projects/hitohako-3d/vrchat-upload-spec.md（6着で違う所は11節）。run.sh が一時的にプロジェクトへ置き、終わったら消す。
// - 送り方（照合・予約・見張り・読み直し）は、18版（lolice #2210）・21版（#2217・#2219）・23版（#2234）・26版（#2254）と BOXP-1436（#2201）で本番を通った物と同じ。6着で増えたのは、道具の窓（HitohakoGate.cs）と、1着ずつ進む順番（SendLine）。
// - 前からある版（18・21・23・26版）のファイルと場面はそのまま残す。6着は、名前と番号が初めから別の一式を、別の場所に並べて置く。
// - 本人が道具の窓で着に印を入れて「送り始める」を押すまで、VRChat には何も作らない。1着の成否が分からなくなったら、そこで全部止める。
// - ログイン・権利の確認の窓の操作はしない（SDK の公開 API BuildAndUpload が出す窓を、本人が画面で判断する）。
// - VRChat に予約を作る前に、その着の「sending」を残す。それがある着が1つでもある間、この道具はどの着も送らない（run.sh が Verify だけを呼ぶ。Verify は読むだけ）。
// - 書き出すのは決めた文だけ。作者の名前・メール・認証情報は書かない。
using System; using System.Collections; using System.Collections.Generic; using System.Globalization; using System.IO; using System.Linq; using System.Reflection; using System.Security.Cryptography; using System.Text; using System.Text.RegularExpressions; using System.Threading.Tasks;
using UnityEditor; using UnityEditor.Animations; using UnityEditor.SceneManagement; using UnityEngine; using UnityEngine.UIElements;
using VRC.Core; using VRC.SDK3A.Editor; using VRC.SDK3A.Editor.Elements; using VRC.SDK3.Avatars.Components; using VRC.SDK3.Dynamics.Constraint.Components; using VRC.SDK3.Dynamics.PhysBone.Components; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api;
using Kit = HitohakoHenshin;

public static class HitohakoUpload
{
    // Kit は、一式の台本の名前空間（6着とも作りは同じ）。すぐ上の using の行は、run.sh がその回の着の物に替えて置く
    const string K = "hitohako6.", Dry = "Assets/HitohakoUpload/DryRun.unity";
    const string Own = "Assets/Scenes/SampleScene.unity", OwnId = "avtr_6b1ce8f3"; // 本人の今のアバター。その作者が、ログインしている人と同じかを見るためだけに読む
    const int TrackingChecks = 7; // 配布物の検査のうち、顔の追従を付けた時に出る項目の数
    static readonly string[] SwayChecks = { "合格  揺れの二重設定がない", "合格  胸元は控えめに付いて行くだけ" }; // 揺れの項目
    static readonly string[] KohakoChecks = { "合格  ちびコハコの肩の場所", "合格  ちびコハコは上の胸の骨に付く", "合格  ちびコハコの切り替えは", "合格  ちびコハコの動きは", "合格  ちびコハコの揺れ1つと制約", "合格  メニューの一番上に「ちびコハコ」が並ぶ", "合格  ちびコハコのメニューに「よぶ」があり", "合格  SDK の性能ランク（PC。ちびコハコ付き。" }; // 肩のちびコハコの項目。最後が性能の段階
    const BindingFlags Any = BindingFlags.Static | BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic;
    static double t0; static int phase; static bool over, told; static Task task; static EditorWindow panel; static readonly List<Material> warm = new List<Material>();

    class Outfit { public string Id, Folder, Name, Rank, Memo; } // sets.tsv の1行: 着・置く場所（場面の中の名前も同じ）・送る名前・性能の段階・受けている指摘
    static Outfit[] table, outfits; static Outfit cur; // 表の全部・この回に頼まれた着（表の順）・いま見ている着
    static string Root { get { return "Assets/" + cur.Folder; } }
    static string Scene { get { return "Assets/Scenes/" + cur.Folder + ".unity"; } }
    static void Load()
    {
        if (outfits != null) return; var ids = (Env("IDS") ?? "").Split(new[] { ' ' }, StringSplitOptions.RemoveEmptyEntries);
        table = File.ReadAllLines(Env("SETS")).Select(l => l.Split('\t')).Select(c => new Outfit { Id = c[0], Folder = c[1], Name = c[2], Rank = c[3], Memo = c[4] }).ToArray(); var mine = table.Where(o => ids.Contains(o.Id)).ToArray();
        if (mine.Length == 0 || mine.Length != ids.Length || table.Any(o => !Regex.IsMatch(o.Folder, "^Hitohako[A-Z][a-z]+$"))) throw new Exception("着の一覧を読めない"); cur = mine[0]; outfits = mine;
    }

    static string Env(string n) { return Environment.GetEnvironmentVariable("HITOHAKO_" + n); }
    static string State(string n) { return Path.Combine(Env("STATE"), cur.Id, n); } // その着の印
    static string Out(string n) { return Path.Combine(Env("OUT"), n); }
    static void Say(string s) { File.AppendAllText(Out("ui.txt"), s.Replace("\n", " ") + "\n"); }
    static string Why(Exception e)
    {
        while ((e is AggregateException || e is TargetInvocationException) && e.InnerException != null) e = e.InnerException;
        var text = e.Message ?? ""; var api = e as ApiErrorException; if (api != null) text = (int)api.StatusCode + " " + api.ErrorMessage; var checks = e as ValidationException; if (checks != null && checks.Errors != null) text += ": " + string.Join(" / ", checks.Errors); // SDK の検査で止まった時は、どの検査か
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
        if (over) return; over = true; SessionState.SetString(K + "job", ""); HitohakoGate.CloseAll(); // 残すと、次に本人が開いた時の窓の並びに、もう無い窓が入る
        File.WriteAllText(Out("end"), result.Replace("\n", " ") + "\n"); EditorApplication.Exit(0);
    }
    static void Tick()
    {
        if (over || EditorApplication.isCompiling || EditorApplication.isUpdating) { t0 = EditorApplication.timeSinceStartup; return; }
        try { Load(); var job = SessionState.GetString(K + "job", ""); if (job == "build") TickBuild(); else TickPanel(job == "verify"); }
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
        EditorSceneManager.OpenScene(Scene); var pipe = Only(); if (pipe.gameObject.name != cur.Folder || !pipe.gameObject.activeSelf || !string.IsNullOrWhiteSpace(pipe.blueprintId)) throw new Exception("場面のアバターが、検査した物と違う"); return pipe;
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
    static bool Warmed(double waited)
    {
        if (ShaderUtil.anythingCompiling && waited < 90) return false;
        foreach (var m in warm) { UnityEngine.Object.DestroyImmediate(m.shader); UnityEngine.Object.DestroyImmediate(m); } warm.Clear(); return true;
    }

    // ---- 2節: 組み立てて検査する（画面なし）
    static void TickBuild()
    {
        if (phase == 0) { if (Since < 15) return; NotBegun(); Begun(); Assemble(); Warm(); Next(); }
        else if (phase == 1) { if (!Warmed(Since)) return; OpenPanel(); Next(); }
        else if (phase == 2) { if (Since < 15) return; task = Inspect(); Next(); } // パネルが Builder を作り終えるまで少し待つ
        else Finished();
    }
    static void Assemble()
    {
        if (File.Exists(Scene)) throw new Exception("新しい場面がもうある"); Say("描画=" + SystemInfo.graphicsDeviceName);
        var scene = EditorSceneManager.NewScene(NewSceneSetup.DefaultGameObjects, NewSceneMode.Single); var made = Kit.HitohakoBuilder.Build(); Kit.HitohakoFaceTracking.Add(made); Kit.HitohakoChecker.AddKohako(made); Only();
        if (!EditorSceneManager.SaveScene(scene, Scene)) throw new Exception("新しい場面を保存できない");
        var go = Fresh().gameObject; Say("組み立てて顔の追従と肩のちびコハコを付け、新しい場面に保存しました"); Judge(go); Shots(go); Faces(go); Looks(go);
        if (!File.Exists(Out("shots/" + Cover + ".png"))) throw new Exception("表紙の絵を撮れない");
    }
    static void Judge(GameObject go) // 配布物の検査。1つでも不合格なら止まる
    {
        var bad = Kit.HitohakoChecker.Check(go); var lines = File.ReadAllLines(Root + "/検査結果.txt"); File.WriteAllLines(Out("kensa.txt"), lines);
        var fails = lines.Where(l => l.StartsWith("不合格 ", StringComparison.Ordinal) && !Regex.IsMatch(l, "^不合格 [0-9]+ 件$")).ToArray(); if (bad != 0) throw new Exception("配布物の検査に不合格 " + bad + "件: " + string.Join(" / ", fails)); if (fails.Length != 0) throw new Exception("検査の結果を読めない");
        int good = lines.Count(l => l.StartsWith("合格 ", StringComparison.Ordinal)), track = lines.Count(l => l.StartsWith("合格  顔の追従", StringComparison.Ordinal)); if (track != TrackingChecks) throw new Exception("顔の追従の検査が " + track + "件しかない（" + TrackingChecks + "件のはず）");
        foreach (var want in SwayChecks.Concat(KohakoChecks)) if (lines.Count(l => l.StartsWith(want, StringComparison.Ordinal)) != 1) throw new Exception("揺れかちびコハコの検査が無い: " + want);
        var rank = lines.Single(l => l.StartsWith(KohakoChecks.Last(), StringComparison.Ordinal)); if (!RankLine.Fine(rank, cur.Rank)) throw new Exception("性能の段階が決まり（" + cur.Rank + "）より下: " + rank);
        Say("配布物の検査: 合格 " + good + "件（うち顔の追従 " + track + "件、ちびコハコ " + KohakoChecks.Length + "件）、不合格 0件。" + rank.Substring("合格  ".Length));
    }
    static void Shots(GameObject go) // 配布物の「3. 確認画像」。プロジェクトの下にできるので、結果の置き場へ移す
    {
        var from = Kit.HitohakoChecker.Shots(go); Directory.CreateDirectory(Out("shots")); var all = Directory.GetFiles(from, "*.png");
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
    const string Cover = "00_hyoushi"; // 表紙（VRChat の一覧に出る絵）。run.sh がこの名前で取り出す
    // 表紙・肩のちびコハコ（4方向）・明るい所と夕方と暗い所（光る材質がある着は、光を消した物と並べる）。向きと大きさは手元の絵（26版の確認ページ）と同じ。どれも写しに対して行い、材質のファイルは変えない。表紙が撮れなければ不合格。ほかは、撮れない時も知らせるだけで止めない
    static void Looks(GameObject src)
    {
        var data = Kit.HitohakoData.Load(); var go = UnityEngine.Object.Instantiate(src); src.SetActive(false); var light = new GameObject("_light").AddComponent<Light>(); light.type = LightType.Directional; var cam = new GameObject("_cam").AddComponent<Camera>(); cam.clearFlags = CameraClearFlags.SolidColor; cam.nearClipPlane = .05f; cam.fieldOfView = 8; cam.allowMSAA = true; var dark = new List<Material>();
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
            Snap(Cover, 24, .10f, 1.36f, .86f, 1200, 900, 1, .6f, new Color(.90f, .88f, .95f)); // 腰から上・左の斜め前・肩のちびコハコ入り
            var paper = new Color(.97f, .97f, .98f); foreach (var (yaw, x) in new[] { (0, .12f), (38, .04f), (90, -.04f), (180, -.12f) }) Snap("08_kohako_" + yaw.ToString("000"), yaw, x, 1.38f, .86f, 720, 720, 1, .6f, paper);
            var cloth = go.GetComponentsInChildren<SkinnedMeshRenderer>(true).Where(r => r.sharedMaterials.Any(Shining)).ToArray();
            foreach (var on in cloth.Length == 0 ? new[] { true } : new[] { true, false }) // 光る材質が無い着は、同じ明るさの絵を1通りだけ
            {
                if (!on) foreach (var r in cloth) r.sharedMaterials = r.sharedMaterials.Select(m => { if (!Shining(m)) return m; var copy = new Material(m); copy.SetFloat("_UseEmission", 0); dark.Add(copy); return copy; }).ToArray();
                foreach (var (name, power, around, back) in new[] { ("akarui", 1f, .6f, new Color(.93f, .95f, .96f)), ("yugata", .45f, .27f, new Color(.35f, .38f, .43f)), ("kurai", .1f, .06f, new Color(.08f, .09f, .11f)) }) foreach (var yaw in new[] { 0, 180 }) Snap("09_hikari_" + name + "_" + yaw.ToString("000") + (cloth.Length == 0 ? "" : on ? "_on" : "_off"), yaw, 0, 1.055f, .92f, 600, 700, power, around, back);
            }
            Say("表紙と、ちびコハコと、明るさを変えた絵 " + n + "枚");
        }
        catch (Exception e) { Say("表紙と、ちびコハコと、明るさを変えた絵は途中で止まりました（" + n + "枚まで。" + Why(e) + "）"); }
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

    // ---- 書き出した物の、肩のちびコハコの場所と切り替え・揺れの値・模様の光の値（10節の表。光るのは変身後だけ）。知らせるだけで、違っても止めない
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
            var data = Kit.HitohakoData.Load(); var bones = prefab.GetComponentsInChildren<VRCPhysBone>(true);
            foreach (var c in data.physbones)
            {
                var p = bones.Where(q => q.rootTransform != null && q.rootTransform.name == c.root).ToArray(); var touch = VRC.Dynamics.VRCPhysBoneBase.AdvancedBool.False;
                T(p.Length == 1 && Near(p[0].pull, c.pull) && Near(p[0].spring, c.spring) && Near(p[0].stiffness, c.stiffness) && Near(p[0].gravity, c.gravity) && Near(p[0].gravityFalloff, c.falloff) && Near(p[0].immobile, c.immobile) && Near(p[0].maxAngleX, c.maxAngle) && Near(p[0].radius, c.radius) && p[0].colliders.Count(q => q != null) == c.colliders.Length && (p[0].allowGrabbing == touch) == c.noTouch && (p[0].allowCollision == touch) == c.noTouch, "揺れの値 " + c.name);
            }
            T(bones.Length == data.physbones.Length + 1 && bones.Count(q => q.rootTransform != null && q.transform.IsChildOf(prefab.transform.Find(Navi))) == 1, "揺れの部品は、ひとはこ " + data.physbones.Length + " とちびコハコ 1（全部で " + bones.Length + "）");
            var all = prefab.GetComponentsInChildren<SkinnedMeshRenderer>(true).SelectMany(r => r.sharedMaterials).Where(m => m != null).Distinct().ToArray(); var glow = data.materials.SingleOrDefault(m => m.floats.Any(f => f.k == "_UseEmission" && f.v > .5f)); var lit = all.Where(Shining).ToArray(); var names = string.Join("、", lit.Select(m => m.name));
            if (glow == null) T(lit.Length == 0, "光る材質は無い（" + names + "）");
            else T(lit.Length == 1 && lit[0].name.StartsWith("Hitohako_" + glow.name, StringComparison.Ordinal) && lit[0].GetTexture("_EmissionMap") != null && glow.floats.Where(f => f.k.Contains("Emission")).All(f => Near(lit[0].GetFloat(f.k), f.v)) && glow.colors.Where(f => f.k.Contains("Emission")).All(f => { var v = lit[0].GetColor(f.k); return Near(v.r, f.v[0]) && Near(v.g, f.v[1]) && Near(v.b, f.v[2]); }), "模様の光の値。光る材質は服だけ（" + names + "）");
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
            var fx = d.baseAnimationLayers.First(l => l.type == VRCAvatarDescriptor.AnimLayerType.FX).animatorController; var sync = d.expressionParameters; var table = Kit.HitohakoData.Load().ft;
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

    // ---- 3節と11節: 送る・読み直す（画面あり）
    static void TickPanel(bool verify)
    {
        if (phase == 0) { if (Since < 10) return; NotBegun(); Say("Unity が開きました。描画=" + SystemInfo.graphicsDeviceName); EditorSceneManager.OpenScene(Scene); Only(); OpenPanel(); Next(); }
        else if (phase == 1)
        {
            if (!APIUser.IsLoggedIn || APIUser.CurrentUser == null) { if (Since > 60 && !told) { told = true; Say("本人の操作待ち: VRChat のログインが切れています。Unity の「VRChat SDK」の窓でログインしてください"); } return; }
            Say("本人のログインで開けました"); Next();
        }
        else if (phase == 2) { if (Since < 15) return; if (!verify) Warm(); Next(); } // パネルが Builder の画面を作り終えるまで少し待つ
        else if (phase == 3) { if (!Warmed(Since)) return; task = verify ? ReadAll() : SendAll(); Next(); }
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

    // ---- 送る（11節）: 照合 → 送る着の全部で書き出しの試し → 道具の窓 → 印の入った着を、表の順に1着ずつ
    static string account, halted = ""; static string[] start; static bool asked, stopped; static HitohakoGate gate; static readonly Dictionary<string, string> prints = new Dictionary<string, string>(); static readonly List<string> sent = new List<string>(), fresh = new List<string>(); // この回に送った着と、その新しい ID
    static bool Has(Outfit o, string mark) { return File.Exists(Path.Combine(Env("STATE"), o.Id, mark)); }
    static Dictionary<string, string> Ours() // この6着のうち、もう送った物（新しい ID → 送った名前）
    {
        return table.Where(o => Has(o, "sent") && Has(o, "id")).ToDictionary(o => File.ReadAllText(Path.Combine(Env("STATE"), o.Id, "id")).Trim(), o => o.Name);
    }
    static string Print() // この着のファイル全部の控え（保存していない直しも書いてから）。道具の窓を待つ間に手が入っていないかを見る
    {
        AssetDatabase.SaveAssets(); return string.Join("\n", Directory.GetFiles(Root, "*", SearchOption.AllDirectories).Concat(new[] { Root + ".meta", Scene, Scene + ".meta" }).OrderBy(f => f, StringComparer.Ordinal).Select(f => f + " " + Sha(f)));
    }
    static void Show(Action<HitohakoGate> f) { if (gate != null) f(gate); }
    static void Note(string result, string text) { File.AppendAllText(Out("kekka.tsv"), cur.Id + "\t" + result + "\t" + text.Replace("\n", " ") + "\n"); Show(g => g.Mark(cur.Id, result)); }
    static SendLine.Result Halt(string why) { halted = why; Note("止めた", why); Say(why); return SendLine.Result.Stop; }
    static bool Still() { stopped |= File.Exists(Out("stop")); return !stopped && gate != null && !gate.Later; } // 道具の窓が開いていて、設定も外されていないか
    static string Quit() { return gate == null ? "道具の窓が閉じられた" : gate.Later ? "本人が「" + gate.Why + "」を押した" : "30分押されなかった"; } // 残りを送らずに終わる理由
    static string Names(IEnumerable<string> ids) { return string.Join("、", ids); }
    static bool Named(List<ApiAvatar> mine, Outfit o) { return mine.Any(a => a.name == o.Name && a.releaseStatus != "hidden"); } // 同じ名前の物がもうあるか。hidden は、VRChat で消した物

    static async Task<bool> Owner() // ログインしている人が、本人の今のアバターの作者か
    {
        account = APIUser.CurrentUser.id; var own = await VRCApi.GetAvatar(FullId(), true); if (own.AuthorId == account) return true; End("failed: 本人の今のアバターと作者が違うアカウント"); return false;
    }
    static async Task<PipelineManager> Settle() // 場面を開き直し、SDK の画面がこの1体に替わるのを待つ
    {
        // 開き直した直後は、SDK の画面の一覧に、閉じた場面のアバターが残っている。その間にこちらから選ばせると、消えた物の名前を読んで落ちる。SDK が1秒ごとの見直しで、この1体に替えるのを待つ（前の着を送った後や、道具の窓を待った後で画面が止まっていても、場面が替わった時の見直しは動く）
        if (panel == null) { OpenPanel(); await Task.Delay(15000); } // 待つ間に、本人が SDK の窓を閉じていた
        var pipe = Fresh(); var shown = pipe.GetComponent<VRCAvatarDescriptor>(); panel.Focus(); for (var n = 0; panel.rootVisualElement.Q<AvatarSelector>()?.SelectedAvatar != shown; n++) { if (n >= 60) throw new Exception("SDK の画面が、開き直した場面に替わらない"); await Task.Delay(1000); }
        await Task.Delay(5000); return pipe;
    }

    static async Task SendAll()
    {
        if (table.Any(o => Has(o, "sending") && !Has(o, "sent")) || outfits.Any(o => Has(o, "sending") || Has(o, "sent"))) { End("failed: 送信の印が残っている"); return; }
        if (!APIUser.CurrentUser.canPublishAvatars) { End("failed: このアカウントはアバターを送れない"); return; } if (!await Owner()) return;
        var mine = await Mine(); var same = outfits.Where(o => Named(mine, o)).Select(o => o.Name).ToArray(); Say("照合: 本人のアカウント、送る権限あり、自分のアバター " + mine.Count + "件、同じ名前 " + same.Length + "件");
        if (same.Length != 0) { End("failed: 同じ名前のアバターがもうある（" + Names(same) + "）"); return; } var own = FullId(); if (mine.All(a => a.id != own)) { End("failed: 一覧に本人の今のアバターが無い"); return; }

        Begun();
        foreach (var o in outfits)
        {
            if (File.Exists(Out("stop"))) { End("failed: 設定が外された。何も送っていない"); return; }
            cur = o; Say("送る前に、書き出しだけを試しています: " + o.Name); var saved = Sha(Scene); Fresh(); await DryRun(Builder()); Fresh(); if (Sha(Scene) != saved) { End("failed: 書き出しの試しで場面が変わった（" + o.Id + "）"); return; } prints[o.Id] = Print();
        }
        var how = await SendLine.Run(outfits.Select(o => o.Id).ToArray(), Ask, SendOne, Still); var tally = "送った " + sent.Count + "着（" + Names(sent) + "）、送っていない " + (outfits.Length - sent.Count) + "着（" + Names(outfits.Select(o => o.Id).Except(sent)) + "）";
        End(how == "done" ? "ok " + tally : how == "stop" ? halted + "。" + tally : stopped ? "failed: 設定が外された。" + tally : "later あとにする（" + Quit() + "）。" + tally);
    }

    // 道具の窓を出し、本人が着に印を入れて「送り始める」を押すのを待つ。1回目は期限が無い。取りやめの後は30分
    static async Task<string[]> Ask(string[] left, string[] ticks)
    {
        if (asked && !Still()) return null;
        await Settle(); await new AvatarIdGuard(Builder(), () => "", v => { }, new string[0]).Freeze(); // 待つ間に、SDK の画面の Build & Publish が押されないようにする
        if (asked && !Still()) return null; if (!asked) gate = HitohakoGate.Open(outfits.Select(o => new HitohakoGate.Row { Id = o.Id, Name = o.Name, Memo = o.Memo, Picture = Path.Combine(Env("STATE"), o.Id, "thumb.png") }));
        gate.Ask(left, ticks); var until = asked ? EditorApplication.timeSinceStartup + 1800 : double.MaxValue; var picture = asked ? double.MaxValue : EditorApplication.timeSinceStartup + 3; asked = true;
        Say("本人の操作待ち: 右の「ひとはこを VRChat へ送る」の窓で、送る着に印を入れて「送り始める」を押してください（押すまで、VRChat には何も作りません）");
        while (Still())
        {
            var go = gate.Take(); if (go != null) { Say("本人が「送り始める」を押しました: " + Names(go)); start = (await Mine()).Select(Line).ToArray(); return go; }
            if (EditorApplication.timeSinceStartup > until) { Say("30分押されなかったので、残りは送らずに終わります"); return null; }
            if (EditorApplication.timeSinceStartup > picture) { picture = double.MaxValue; gate.Copy(Out("gate.png")); }
            await Task.Delay(200);
        }
        return null;
    }

    static async Task<SendLine.Result> SendOne(string id)
    {
        cur = outfits.Single(o => o.Id == id); var name = "「" + cur.Name + "」"; Say(name + "を送る用意をしています"); Show(g => g.Now(id, "用意しています / Preparing")); PipelineManager pipe; IVRCSdkAvatarBuilderApi builder; List<ApiAvatar> mine;
        try // ここまでは、VRChat に何も作らない
        {
            builder = Builder(); if (builder.BuildState != SdkBuildState.Idle || builder.UploadState != SdkUploadState.Idle) return Halt("failed: SDK の画面が、ほかの書き出しか送信をしている");
            if (!APIUser.IsLoggedIn || APIUser.CurrentUser == null || APIUser.CurrentUser.id != account) return Halt("failed: ログインしている人が、照合した時と違う");
            if (Has(cur, "sending") || Has(cur, "sent")) return Halt("failed: " + name + "の送信の印が残っている"); if (Print() != prints[id]) return Halt("failed: 検査の後に、" + name + "の場面か形・材質が変わっている");
            pipe = await Settle(); builder = Builder(); Warm(); for (var n = 0; !Warmed(n); n++) await Task.Delay(1000); // 長く待った後は、シェーダーの組み立て役を起こし直す
            mine = await Mine(); var d = AvatarList.Compare(start, mine.Select(Line), Ours(), null, fresh); if (!d.Same) return Halt("要確認 " + name + "を予約する前に、一覧が「送り始める」の時と違う。" + d); if (Named(mine, cur)) return Halt("failed: 同じ名前のアバターがもうある（" + cur.Name + "）");
        }
        catch (Exception e) { return Halt("failed: " + name + "を予約する前に止まった（" + Why(e) + "）"); }
        if (!Still()) return SendLine.Result.Cancel; // 用意の間に窓が閉じられた。まだ予約していない
        File.WriteAllLines(State("start"), start); File.WriteAllLines(State("before"), mine.Select(Line)); if (File.Exists(State("id"))) File.Delete(State("id"));

        var target = pipe.gameObject; var guard = new AvatarIdGuard(builder, () => pipe.blueprintId, v => SetId(pipe, v), mine.Select(a => a.id)); bool agreed = false, uploading = false, cancelled = false, refused = false; Task up = null;
        EventHandler<object> onBuild = (s, e) => { guard.Check(); if (!agreed) { Say("権利の確認が済みました。書き出しています"); Show(g => g.Now(id, "書き出しています / Building")); } agreed = true; };
        EventHandler onUpload = (s, e) => { guard.Check(); uploading = true; Say("送信を始めました"); Show(g => g.Now(id, "送っています / Uploading")); }; EventHandler<string> keep = (s, e) => guard.Keep();
        builder.OnSdkBuildStart += onBuild; builder.OnSdkUploadStart += onUpload; builder.OnSdkBuildError += keep; builder.OnSdkBuildFinish += keep; builder.OnSdkUploadError += keep;
        var avatar = new VRCAvatar { Name = cur.Name, Description = "", Tags = new List<string>(), ReleaseStatus = "private" };
        try
        {
            await guard.Hold(() => { Mark("sending", DateTime.UtcNow.ToString("o")); VRC_SdkBuilder.ActiveBuildType = VRC_SdkBuilder.BuildType.Publish; up = builder.BuildAndUpload(target, avatar, State("thumb.png")); return up; }, () => agreed, v => { Mark("id", v); Show(g => g.Now(id, "権利の確認の OK を待っています / Waiting for your OK")); },
                () => Say("本人の操作待ち: " + name + "の権利の確認です。「VRChat SDK」の窓の「Copyright ownership agreement」を読んで、よければ OK を押してください"));
            if (!uploading) Say("送信が始まらないまま終わりました。サーバーを読みます");
        }
        catch (Exception e)
        {
            if (!Has(cur, "sending")) return Halt("failed: " + name + "を送る前に止まった（" + Why(e) + "）"); cancelled = Ending.Cancelled(e, agreed); refused = Ending.Refused(e, Has(cur, "id"));
            Say((cancelled ? "本人が、権利の確認で取りやめました" : (uploading ? "送信中" : "送信の前") + "に止まりました（" + Why(e) + "）") + "。サーバーを読みます"); await Task.Delay(5000);
        }
        finally // 次の着の知らせに、この着の受け手が混ざらないように外す。こちらから止めて SDK がまだ動いている時は、ID を守るために残す（その時は、次の着へは進まない）
        {
            if (up == null || up.IsCompleted) { builder.OnSdkBuildStart -= onBuild; builder.OnSdkUploadStart -= onUpload; builder.OnSdkBuildError -= keep; builder.OnSdkBuildFinish -= keep; builder.OnSdkUploadError -= keep; }
        }
        return await Reread(cancelled, refused);
    }

    // 読むだけ。読めて予約中でなければ「送信済み」にし、無いと言い切れる時だけ「送信中」の印を外す
    static async Task<SendLine.Result> Reread(bool cancelled, bool refused)
    {
        var name = "「" + cur.Name + "」"; if (APIUser.CurrentUser == null || APIUser.CurrentUser.id != account) return Halt("要確認 " + name + " ログインしている人が変わった"); var begun = File.ReadAllLines(State("start")); var before = File.ReadAllLines(State("before")).Select(l => l.Split('\t')[0]).ToArray();
        var id = Has(cur, "id") ? File.ReadAllText(State("id")).Trim() : null; if (id != null && (!AvatarIdGuard.Good(id) || before.Contains(id) || begun.Any(l => l.StartsWith(id + "\t", StringComparison.Ordinal)))) return Halt("要確認 " + name + " 印の ID がおかしい");
        VRCAvatar a = default; var exists = id != null;
        for (var n = 0; exists; n++)
        {
            try { a = await VRCApi.GetAvatar(id, true); } catch (ApiErrorException e) when (e.StatusCode == System.Net.HttpStatusCode.NotFound) { exists = false; }
            if (!exists || !cancelled || !a.PendingUpload || a.ReleaseStatus == "hidden" || n >= 6) break; await Task.Delay(5000); // 取りやめた予約が消えるのを、少しだけ待つ
        }
        var others = AvatarList.Compare(begun, (await Mine()).Select(Line), Ours(), id, fresh); bool mine = exists && a.AuthorId == account, hidden = exists && a.ReleaseStatus == "hidden", pending = exists && a.PendingUpload;
        var line = !exists ? "" : id + " 作者=" + (mine ? "本人" : "違う") + " 公開設定=" + a.ReleaseStatus + " 版=" + a.Version + " 名前=" + (a.Name == cur.Name ? "同じ" : "違う") + " 対応=" + string.Join(",", (a.UnityPackages ?? new List<VRCUnityPackage>()).Select(p => p.Platform).Distinct()) + "。";
        switch (ServerRead.Judge(id != null, refused, cancelled, exists, pending, hidden, mine, others.Extra != 0))
        {
            case ServerRead.State.Absent:
                var gone = Out(cur.Id + ".absent"); if (File.Exists(gone)) File.Delete(gone); File.Move(State("sending"), gone);
                if (!cancelled || !others.Same) return Halt("failed: " + name + "は、サーバーに無い（送信は成立していない" + (refused ? "。VRChat が予約を断った" : "") + "）。" + others);
                Note("取りやめ", others.ToString()); Say(name + "は、本人が取りやめ。サーバーに無い（送信は成立していない）。" + others); return SendLine.Result.Cancel;
            case ServerRead.State.Unsure:
                return Halt("要確認 " + name + (id == null ? " 新しい ID が分からない。" : !exists ? " 新しい ID は無いが、アバターが増えている。" : pending ? " 予約だけが残っている " + id + "。" : " " + line) + others);
        }
        sent.Add(cur.Id); fresh.Add(id); var pipe = Only(); SetId(pipe, id); EditorUtility.SetDirty(pipe); EditorSceneManager.MarkSceneDirty(pipe.gameObject.scene); var kept = EditorSceneManager.SaveScene(pipe.gameObject.scene) && File.ReadAllText(Scene).Contains(id);
        Mark("sent", line + others); // 場面に ID を保存した後に付ける。間で止まっても「送信中」のままなので、次に読み直した時に保存し直せる
        if (!kept || a.ReleaseStatus != "private" || a.Name != cur.Name || !others.Same || !others.Found) return Halt("要確認 " + name + "は送ったが、決まりと違う所がある。" + line + others + (kept ? "" : "。新しい場面に ID を保存できない"));
        Note("送信済み", line + others); Say(name + "を送りました。" + line + others); return SendLine.Result.Ok;
    }
    static async Task ReadAll() // 前の送信の成否が分からない着を、サーバーで読むだけ
    {
        if (!await Owner()) return; var bad = new List<string>(); foreach (var o in outfits) { cur = o; EditorSceneManager.OpenScene(Scene); if (await Reread(false, false) != SendLine.Result.Ok) bad.Add(halted); }
        End(bad.Count == 0 ? "ok 送信済みと確かめた（" + Names(sent) + "）" : string.Join(" / ", bad));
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
    // SDK の画面の用意が終わるのを待ってから止める。読み込みの途中で止めると、後で動き出してしまう。止めている間は、画面のボタン（Build & Publish など）も押せない
    public async Task Freeze()
    {
        for (var n = 0; !Live; n++) { if (n >= 60) throw new Exception("SDK の画面の用意が終わらない"); await Wait(1); }
        ui.SetValue(builder, false); if (Live) throw new Exception("SDK の画面が止まらない");
    }
    // send を始め、新しい ID が付いたら named を1回、20秒残っていたら ready を1回呼ぶ。本人が OK を押す（agreed）までに ID が変わったら止め、押した後は終わるまで元の ID に戻し続ける
    public async Task Hold(Func<Task> send, Func<bool> agreed, Action<string> named, Action ready)
    {
        await Freeze(); if (!string.IsNullOrWhiteSpace(read())) throw new Exception("送る前の場面に ID がある");
        var up = send();
        for (var n = 0; string.IsNullOrWhiteSpace(read()); n++) { if (up.IsCompleted) { await up; throw new Exception("新しい ID が付かない"); } if (n >= 1200) throw new Exception("新しい ID が付かない"); await Wait(0.1); }
        var got = read(); if (!Good(got) || known.Contains(got)) throw new Exception("新しい ID ではない"); id = got; named(id);
        for (var n = 1; !up.IsCompleted && !agreed(); n++) { await Task.WhenAny(up, Wait(1)); if (up.IsCompleted || agreed()) break; Check(); if (n == 20) ready(); }
        while (!up.IsCompleted) { await Task.WhenAny(up, Wait(0.2)); if (!up.IsCompleted) Keep(); }
        await up;
    }
}

// 11節の「1着の結果」の表。印の入った着を、表の順に1着ずつ送る。ok なら次へ、本人が取りやめたら道具の窓に戻り、それ以外はそこで全部止める
public static class SendLine
{
    public enum Result { Ok, Cancel, Stop }
    // ask（残っている着・入れておく印 → 本人が選んだ着。空か null は「閉じて、あとにする」）、send（1着を送る）、still（道具の窓が開いていて、設定も外されていないか）。返すのは done・later・stop
    public static async Task<string> Run(string[] order, Func<string[], string[], Task<string[]>> ask, Func<string, Task<Result>> send, Func<bool> still)
    {
        var left = order.ToList(); var ticks = new string[0];
        while (left.Count > 0)
        {
            var chosen = await ask(left.ToArray(), ticks); var go = chosen == null ? new List<string>() : left.Where(id => chosen.Contains(id)).ToList(); if (go.Count == 0) return "later"; var again = false; // 送った着は left に無いので、選び直しても送らない
            while (go.Count > 0 && !again)
            {
                if (!still()) return "later"; var id = go[0]; go.RemoveAt(0); var r = await send(id);
                if (r == Result.Ok) left.Remove(id); else if (r == Result.Cancel) again = true; else return "stop";
            }
            if (!again) return "done"; ticks = go.ToArray();
        }
        return "done";
    }
}

// 自分のアバターの一覧を、「送り始める」を押した時と比べる。1行 = ID・版・更新の時刻・公開設定・名前（タブ区切り）
public static class AvatarList
{
    public class Diff
    {
        public int Before, Changed, Ours, Broken, Moved, Extra; public bool Found;
        public bool Same { get { return Changed == 0 && Broken == 0 && Extra == 0; } }
        public override string ToString() { return "前からのアバター " + Before + "件のうち変わった物 " + Changed + "件、この6着のうち先に送った物 " + Ours + "件のうちおかしい物 " + Broken + "件（版か更新の時刻だけの違い " + Moved + "件）、知らない物 " + Extra + "件"; }
    }
    // ours: この6着のうち、もう送った物（ID → 送った名前）。id: いまの着の新しい ID（無ければ null）。fresh: 「送り始める」を押した後に送った物の ID
    // 先に送った物は、押した時にあったなら、公開設定と名前がその時と同じか（それより前に、本人が名前を変えていてもよい）。押した後に送った物なら、ある・非公開・送った名前か。どちらでもなくて今も無い物は、押す前に本人が消した物なので数えない
    public static Diff Compare(IEnumerable<string> start, IEnumerable<string> now, IDictionary<string, string> ours, string id, ICollection<string> fresh = null)
    {
        Func<IEnumerable<string>, Dictionary<string, string>> read = lines => lines.ToDictionary(l => l.Split('\t')[0]); var was = read(start); var map = read(now); var d = new Diff { Ours = ours.Count, Found = id != null && map.ContainsKey(id) && !was.ContainsKey(id) && !ours.ContainsKey(id) };
        foreach (var p in was.Where(p => !ours.ContainsKey(p.Key))) { d.Before++; string line; if (!map.TryGetValue(p.Key, out line) || line != p.Value) d.Changed++; }
        foreach (var o in ours)
        {
            string line, old; var c = map.TryGetValue(o.Key, out line) ? line.Split('\t') : null; var had = was.TryGetValue(o.Key, out old) ? old.Split('\t') : null; if (c == null && had == null && (fresh == null || !fresh.Contains(o.Key))) continue;
            if (c == null || c[3] != (had == null ? "private" : had[3]) || c[4] != (had == null ? o.Value : had[4])) d.Broken++; else if (had != null && old != line) d.Moved++;
        }
        d.Extra = map.Keys.Count(k => k != id && !was.ContainsKey(k) && !ours.ContainsKey(k)); return d;
    }
}

// 3節の「サーバーを読んだ結果」の表
public static class ServerRead
{
    public enum State { Sent, Absent, Unsure }
    // known: 新しい ID が分かる。refused: VRChat が予約を断った。cancelled: 本人が OK の前にやめ、SDK が予約を消した。exists・pending・hidden・mine: 新しい ID を読んだ値。added: 知らない物が一覧に増えている
    public static State Judge(bool known, bool refused, bool cancelled, bool exists, bool pending, bool hidden, bool mine, bool added)
    {
        var gone = known ? !exists || cancelled && hidden && mine : refused; // VRChat は、消したアバターを hidden として番号だけ残す事がある
        if (gone) return added ? State.Unsure : State.Absent; return known && !pending && !hidden && mine ? State.Sent : State.Unsure;
    }
}

// 送信が途中で終わった時の見分け
public static class Ending
{
    static Exception Inner(Exception e) { while (e is AggregateException && e.InnerException != null) e = e.InnerException; return e; }
    // 本人が、権利の確認で OK の前に Cancel（×）を押した
    public static bool Cancelled(Exception e, bool agreed) { var o = Inner(e) as OwnershipException; return !agreed && o != null && o.Message.StartsWith("You must agree to the ownership agreement", StringComparison.Ordinal); }
    // VRChat が予約を断った（4xx の返事）。ID を受け取る前の通信は、予約の1回だけ
    public static bool Refused(Exception e, bool reserved) { var a = Inner(e) as ApiErrorException; return !reserved && a != null && (int)a.StatusCode >= 400 && (int)a.StatusCode < 500; }
}

// 配布物の検査の「SDK の性能ランク（PC。ちびコハコ付き。…）: <段階>（…）」の行が、着の決まりに合うか
public static class RankLine
{
    public static bool Fine(string line, string limit)
    {
        var rank = Regex.Match(line ?? "", @"）: ([A-Za-z]+)（").Groups[1].Value; var good = new[] { "Excellent", "Good", "Medium" }.Contains(rank);
        return limit == "Medium" ? good : limit == "VeryPoor" && (good || rank == "Poor" || rank == "VeryPoor");
    }
}
