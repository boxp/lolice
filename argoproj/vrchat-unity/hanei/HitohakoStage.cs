// 1着分の、本人の編集用プロジェクトでの組み立て・検査と、既存の非公開の体の更新（BOXP-1548。常設の反映の台本の一部）。
// 仕様: Obsidian vault Projects/hitohako-3d/vrchat-standing-reflection-spec.md の4節と、vrchat-update-spec.md の8節（組み立てと検査は vrchat-upload-spec.md の2節と11節）。
// - kai.sh が、着ごとに写しを作って（すぐ下の using の行と、入れ物の名前だけを替えて HitohakoStage_<置く場所>.cs に）一時的にプロジェクトへ置き、終わったら消す。起こすのは HitohakoRetsu.cs。
// - 組み立てと検査（Build。画面なし）の中身は、6体に表情を足した時（BOXP-1529、lolice #2315）の物のまま。着ごとに違う数（追従の検査の数・三つ編みの角度・足した表情の数）は、着の一覧（sets.tsv）から読む。
// - 着によって有ったり無かったりする部品（手持ちの薙刀・ふれる。naginata-spec の12節、BOXP-1536）は、一式を見て、有る着だけに付けて、その検査を全部必須にする。無い着では、前と同じに動く。
//   新しい種類の検査を足す時は、ここに書き足す。
// - Update（更新）と Verify（読むだけ）は、ログインと画面の用意だけをして、HitohakoLine.cs（進行役と案内の窓）に渡す。用意・見張り・読み直しは HitohakoUpdate.cs。どちらも scripts/vrchat-unity/hitohako-update/ の物の写し。
// - 送信を始めるのも、権利の確認で OK を押すのも本人。この道具は、どちらも押さない。
// - 前からある版のファイルと場面はそのまま残す。着は、名前と番号が初めから別の一式を、別の場所に並べて置く。
// - 書き出すのは決めた文だけ。作者の名前・メール・認証情報は書かない。
using System; using System.Collections; using System.Collections.Generic; using System.Globalization; using System.IO; using System.Linq; using System.Reflection; using System.Security.Cryptography; using System.Text; using System.Text.RegularExpressions; using System.Threading.Tasks;
using UnityEditor; using UnityEditor.Animations; using UnityEditor.SceneManagement; using UnityEngine; using UnityEngine.UIElements;
using VRC.Core; using VRC.SDK3A.Editor; using VRC.SDK3.Avatars.Components; using VRC.SDK3.Dynamics.Constraint.Components; using VRC.SDK3.Dynamics.PhysBone.Components; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api;
using Kit = HitohakoHenshin5;

public static class HitohakoStage
{
    // Kit は、一式の台本の名前空間（どの着も作りは同じ。名前は、置く場所と同じ）
    static readonly string Mine = typeof(Kit.HitohakoBuilder).Namespace, K = "hanei." + Mine + "."; const string Dry = "Assets/HitohakoUpdate/DryRun.unity";
    static readonly string[] SwayChecks = { "合格  揺れの二重設定がない" }; // 揺れの項目。胸元の行は、着によって違うので ChestLine が見る
    static readonly string[] KohakoChecks = { "合格  ちびコハコの肩の場所", "合格  ちびコハコは上の胸の骨に付く", "合格  ちびコハコの切り替えは", "合格  ちびコハコの動きは", "合格  ちびコハコの揺れ1つと制約", "合格  メニューの一番上に「ちびコハコ」が並ぶ", "合格  ちびコハコのメニューに「よぶ」があり", "合格  SDK の性能ランク（PC。ちびコハコ付き。" }; // 肩のちびコハコの項目。最後が性能の段階
    static readonly string[] BladeChecks = { "薙刀のまとまりが1つ", "フォーム: {0}（", "はじめは手ぶら", "設定は 2 つ。はじめは切・保存しない・ほかの人にも届く", "右手の骨に付く", "手からの場所と向きが表と同じ", "刃先は親指の側、刃はこぶしの側", "形が表と同じ", "材質は1つ", "動きの入れ方", "出す・しまう・返すが表と同じ", "右手の「握る」と左手の「添える」が表と同じ", "右手の握り: ", "　皮と柄の間 ", "左手の添え: ", "　皮と柄の間 ", "メニューの一番上に「薙刀」「薙刀の刃を返す」", "メニューの一番上は ", "同期する量 ", "三角形 " }; // 薙刀の行の書き出し（20 件の全部。「皮と柄の間」は、右手と左手で1回ずつ出る）。{0} は、その着のフォームの名前
    const string StillChest = "胸そのものは、手にも前腕にも反応しない"; // 「ふれる」の行のうち、胸が「触れない」着だけの物
    static readonly string[] TouchChecks = { "前腕の当たりが左右1本ずつ", "前腕に触れて動く列は ", StillChest, "曲がる向きの上限が、表のとおり", "ほかの人の手への反応は、前の版と同じ", "人型の骨は揺らさず" }, RibbonChecks = { "リボンのたれと輪の皮が", "リボンは、触れない間は体に付いたまま" }; // 「ふれる」の行の書き出し。後の2つは、リボンの揺れがある着だけ
    const BindingFlags Any = BindingFlags.Static | BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic;
    static double t0, beat; static int phase; static bool over, told; static Task task; static EditorWindow panel; static readonly List<Material> warm = new List<Material>();

    class Outfit { public string Id, Folder, Name, Rank, Memo; public int Tracking, Extras; public float Braid; } // sets.tsv の1行: 着・置く場所（場面の中の名前も同じ）・送る名前・性能の段階・受けている指摘・配布物の検査のうち顔の追従の項目の数・三つ編みを起こす角度（0 は無し）・足した表情の数
    static Outfit[] table, outfits; static Outfit cur; // 表の全部・この回に頼まれた着（表の順）・いま見ている着
    static string Root { get { return "Assets/" + cur.Folder; } }
    static string Scene { get { return "Assets/Scenes/" + cur.Folder + ".unity"; } }
    static void Load()
    {
        if (outfits != null) return; var ids = (Env("IDS") ?? "").Split(new[] { ' ' }, StringSplitOptions.RemoveEmptyEntries);
        table = File.ReadAllLines(Env("SETS")).Select(l => l.Split('\t')).Select(c => new Outfit { Id = c[0], Folder = c[1], Name = c[2], Rank = c[3], Memo = c[4], Tracking = int.Parse(c[5], CultureInfo.InvariantCulture), Braid = float.Parse(c[6], CultureInfo.InvariantCulture), Extras = int.Parse(c[7], CultureInfo.InvariantCulture) }).ToArray(); var mine = table.Where(o => ids.Contains(o.Id)).ToArray();
        if (mine.Length == 0 || mine.Length != ids.Length || table.Any(o => !Regex.IsMatch(o.Folder, "^Hitohako[A-Z][a-z]+[0-9]+$"))) throw new Exception("着の一覧を読めない"); cur = HitohakoRetsu.Building ? mine.Single(o => o.Folder == Mine) : mine[0]; outfits = mine;
    }

    static string Env(string n) { return Environment.GetEnvironmentVariable("HITOHAKO_" + n); }
    static string State(string n) { return Path.Combine(Env("STATE"), cur.Id, n); } // その着の控え
    static string Out(string n) { return Path.Combine(HitohakoRetsu.Place, n); } // 結果の置き場。組み立ての段では、着ごとに分かれる
    static void Say(string s) { HitohakoRetsu.Say(HitohakoRetsu.Building ? cur.Name + ": " + s : s); }
    static string Why(Exception e)
    {
        while ((e is AggregateException || e is TargetInvocationException) && e.InnerException != null) e = e.InnerException;
        var text = e.Message ?? ""; var api = e as ApiErrorException; if (api != null) text = (int)api.StatusCode + " " + api.ErrorMessage; var checks = e as ValidationException; if (checks != null && checks.Errors != null) text += ": " + string.Join(" / ", checks.Errors); // SDK の検査で止まった時は、どの検査か
        var m = Regex.Replace(text, @"[\w.+-]+@[\w.-]+|authcookie\S*|https?://\S+|usr_\S+|[A-Za-z0-9+/=_]{40,}", "<…>").Replace("\n", " ");
        return e.GetType().Name + ": " + (m.Length > 300 ? m.Substring(0, 300) : m);
    }
    static string Sha(string p) { using (var h = SHA256.Create()) return BitConverter.ToString(h.ComputeHash(File.ReadAllBytes(p))); }

    public static void Build() { Begin("build"); }
    public static void Update() { Begin("update"); }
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
        if (over) return; over = true; SessionState.SetString(K + "job", ""); HitohakoGuide.CloseAll(); // 残すと、次に本人が開いた時の窓の並びに、もう無い窓が入る
        if (HitohakoRetsu.Building) { EditorApplication.update -= Tick; if (panel != null) try { UnityEngine.Object.DestroyImmediate(panel); } catch (Exception e) { Debug.LogException(e); } panel = null; } // SDK の入口は、いちばん新しい窓の物が使われる。次の着のために外す
        HitohakoRetsu.Ended(result);
    }
    static void Alive() // 「動いている」の印。1分ごとに書き直す（中身は、Unity が開いてからの秒）。3時間書き直されなければ、Unity が固まったと見て、流す側（kai.sh）が止める
    {
        var t = EditorApplication.timeSinceStartup; if (beat > 0 && t < beat + 60) return; beat = t; try { File.WriteAllText(Out("alive"), t.ToString("0", CultureInfo.InvariantCulture) + "\n"); } catch (Exception) { }
    }
    static void Broke(string why) // 思わぬ所で止まった。更新と読むだけの段では、送信の印を見て、言い方を決める
    {
        var said = "failed: " + why; if (SessionState.GetString(K + "job", "") != "build") try { said = HitohakoLine.Cut(Every(), why); } catch (Exception) { } End(said);
    }
    static void Tick()
    {
        if (!HitohakoRetsu.Building) Alive(); if (over || EditorApplication.isCompiling || EditorApplication.isUpdating) { t0 = EditorApplication.timeSinceStartup; return; }
        try { Load(); var job = SessionState.GetString(K + "job", ""); if (job == "build") TickBuild(); else TickPanel(job == "verify"); }
        catch (Exception e) { Broke(Why(e)); }
    }
    static void Finished() { if (task.IsCompleted) Broke(task.Exception == null ? "結果を書かずに終わった" : Why(task.Exception)); }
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

    // ---- 組み立てて検査する（画面なし）
    static void TickBuild()
    {
        if (phase == 0) { if (Since < HitohakoRetsu.Settle) return; NotBegun(); Begun(); HitohakoRetsu.Clean(); Assemble(); Warm(); Next(); }
        else if (phase == 1) { if (!Warmed(Since)) return; OpenPanel(); Next(); }
        else if (phase == 2) { if (Since < 15) return; task = Inspect(); Next(); } // パネルが Builder を作り終えるまで少し待つ
        else Finished();
    }
    static MethodInfo Own(string n) { return typeof(Kit.HitohakoChecker).GetMethod(n, Any); } // 一式の検査の台本の、着によって有ったり無かったりする手続き
    static bool Armed { get { return Directory.Exists(Root + "/" + Blade); } } // 手持ちの薙刀がある着
    static X Maybe<X>(object item, string field) { var f = item.GetType().GetField(field); return f == null ? default(X) : (X)f.GetValue(item); } // 一式の表の、新しい一式にだけある欄
    static void Assemble()
    {
        ShaderUtil.allowAsyncCompilation = false; // 絵は、シェーダーができるのを待って描く。前の着の Warm が true のまま残すので、切らないと、2着目からの絵が全部、できるまでの仮の色（水色一色）で写る（BOXP-1536 の1回目の組み立て）
        if (File.Exists(Scene)) throw new Exception("新しい場面がもうある"); if (Armed != (Own("AddNaginata") != null)) throw new Exception("薙刀の部品と台本が、片方しか無い"); Say("描画=" + SystemInfo.graphicsDeviceName);
        var scene = EditorSceneManager.NewScene(NewSceneSetup.DefaultGameObjects, NewSceneMode.Single); var made = Kit.HitohakoBuilder.Build(); Kit.HitohakoFaceTracking.Add(made); Kit.HitohakoChecker.AddKohako(made); if (Armed) Own("AddNaginata").Invoke(null, new object[] { made }); Only();
        if (!EditorSceneManager.SaveScene(scene, Scene)) throw new Exception("新しい場面を保存できない");
        var go = Fresh().gameObject; Say("組み立てて顔の追従と肩のちびコハコ" + (Armed ? "と薙刀" : "") + "を付け、新しい場面に保存しました"); Judge(go); Shots(go); Faces(go); Looks(go);
        if (!File.Exists(Out("shots/" + Cover + ".png"))) throw new Exception("表紙の絵を撮れない"); Drawn();
    }
    static void Drawn() // 撮った絵の全部を読み直し、仮の色が写った物があれば不合格にする（検査の行が全部合格でも、絵だけが違う事がある。表紙は VRChat の一覧に出る）
    {
        var all = Directory.GetFiles(Out("shots"), "*.png"); var odd = new List<string>();
        foreach (var f in all.OrderBy(f => f, StringComparer.Ordinal))
        {
            var t = new Texture2D(2, 2); if (!t.LoadImage(File.ReadAllBytes(f))) throw new Exception("撮った絵を読めない: " + Path.GetFileName(f)); var dots = t.GetPixels32(); UnityEngine.Object.DestroyImmediate(t);
            if (!PictureLine.Fine(dots.Length, dots.Count(d => PictureLine.Unready(d.r, d.g, d.b)))) odd.Add(Path.GetFileNameWithoutExtension(f));
        }
        if (odd.Count != 0) throw new Exception("絵 " + all.Length + "枚のうち " + odd.Count + "枚に、シェーダーができる前の仮の色（水色）が写っている: " + string.Join(" ", odd.Take(3)));
    }
    static void Judge(GameObject go) // 配布物の検査。1つでも不合格なら止まる
    {
        var bad = Kit.HitohakoChecker.Check(go); var lines = File.ReadAllLines(Root + "/検査結果.txt"); File.WriteAllLines(Out("kensa.txt"), lines);
        var fails = lines.Where(l => l.StartsWith("不合格 ", StringComparison.Ordinal) && !Regex.IsMatch(l, "^不合格 [0-9]+ 件$")).ToArray(); if (bad != 0) throw new Exception("配布物の検査に不合格 " + bad + "件: " + string.Join(" / ", fails)); if (fails.Length != 0) throw new Exception("検査の結果を読めない");
        int good = lines.Count(l => l.StartsWith("合格 ", StringComparison.Ordinal)), track = lines.Count(l => l.StartsWith("合格  顔の追従", StringComparison.Ordinal)); if (track != cur.Tracking) throw new Exception("顔の追従の検査が " + track + "件（" + cur.Tracking + "件のはず）");
        foreach (var want in SwayChecks.Concat(KohakoChecks)) if (lines.Count(l => l.StartsWith(want, StringComparison.Ordinal)) != 1) throw new Exception("揺れかちびコハコの検査が無い: " + want);
        var odd = new[] { PartLine.Wrong(lines, "薙刀", Armed, Armed ? BladeChecks.Select(w => string.Format(w, Nagi().Form.label)).ToArray() : new string[0]), Touched(lines), Chest(go, lines, true) }.FirstOrDefault(s => s != ""); if (odd != null) throw new Exception(odd);
        var rank = lines.Single(l => l.StartsWith(KohakoChecks.Last(), StringComparison.Ordinal)); if (rank.Contains("薙刀付き。") != Armed) throw new Exception("性能の行と、薙刀の有り無しが合わない: " + rank); if (!RankLine.Fine(rank, cur.Rank)) throw new Exception("性能の段階が決まり（" + cur.Rank + "）より下: " + rank);
        Say("配布物の検査: 合格 " + good + "件（うち顔の追従 " + track + "件、ちびコハコ " + KohakoChecks.Length + "件" + string.Concat(new[] { "薙刀", "ふれる" }.Select(p => (p, lines.Count(l => l.StartsWith("合格  " + p + ": ", StringComparison.Ordinal)))).Where(p => p.Item2 > 0).Select(p => "、" + p.Item1 + " " + p.Item2 + "件")) + "）、不合格 0件。" + rank.Substring("合格  ".Length));
    }
    static string Touched(IEnumerable<string> lines) // 「ふれる」の行がそろっているか。合わなければ、その訳
    {
        var heads = TouchChecks.Where(h => h != StillChest || !Maybe<bool>(Mune(), "own")).Concat(Kit.HitohakoData.Load().physbones.Any(p => p.name == "ribon") ? RibbonChecks : new string[0]).ToArray(); return PartLine.Wrong(lines, "ふれる", Own("CheckTouch") != null, heads);
    }
    static Kit.PhysItem Mune() // 一式の表の、胸の揺れの行
    {
        var all = Kit.HitohakoData.Load().physbones.Where(p => p.name == "mune" || p.root == "mune").ToArray(); if (all.Length != 1) throw new Exception("胸の揺れの表が " + all.Length + "件（1件のはず）"); return all[0];
    }
    static string Chest(GameObject go, IEnumerable<string> lines, bool whole) // 胸の揺れが、着の決まり（触れない・自分の手だけ）のとおりか。行だけでなく、部品の設定も、一式の検査とは別にここで見る。合わなければ、その訳
    {
        var item = Mune(); var own = Maybe<bool>(item, "own"); var odd = ChestLine.Wrong(lines, item.noTouch, own, Own("CheckTouch") != null, whole); if (odd != "") return odd;
        var navi = go.transform.Find(Navi); var parts = go.GetComponentsInChildren<VRCPhysBone>(true).Where(p => (navi == null || !p.transform.IsChildOf(navi)) && p.rootTransform != null && p.rootTransform.name == item.root).ToArray();
        return parts.Length != 1 ? "胸の揺れの部品が " + parts.Length + "個（1個のはず）" : Hands(parts[0], item) ? "" : "胸の揺れの部品が、" + (own ? "自分の手だけに反応する" : "だれの手にも反応しない") + "設定になっていない";
    }
    static bool Hands(VRCPhysBone p, Kit.PhysItem c) { return HandLine.Fine(c.noTouch, Maybe<bool>(c, "own"), p.allowCollision.ToString(), p.collisionFilter.allowSelf, p.collisionFilter.allowOthers, p.allowGrabbing.ToString(), p.allowPosing.ToString()); } // 触れ方の設定が、一式の表の印のとおりか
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
    const string Cover = "00_hyoushi"; // 表紙（VRChat の一覧に出る絵）。kai.sh がこの名前で取り出す
    // 着の一覧の Braid は、下の写しだけで、左右の耳の下の骨（braid1）を前へ起こす角度（度）。編集中は揺れが動かず、三つ編みの途中が服の下に入って房の先だけが写るので、VRChat で揺れが落ち着いた時の向きにする。下で撮る絵は全部この向き（組み立てた形のままの重なりは、配布物の検査が撮る立ち姿・頭・座りの絵で見る）。場面と送る物は変えない（8節の表）

    // 表紙・肩のちびコハコ（4方向）・明るい所と夕方と暗い所（光る材質がある着は、光を消した物と並べる）・薙刀がある着は持った姿。向きと大きさは手元の絵（26版の確認ページ）と同じ。どれも写しに対して行い、材質のファイルは変えない。表紙が撮れなければ不合格。ほかは、撮れない時も知らせるだけで止めない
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
            var navi = go.transform.Find(Navi); var bone = go.GetComponentsInChildren<Transform>(true).Where(t => !t.IsChildOf(navi)).GroupBy(t => t.name).ToDictionary(g => g.Key, g => g.First()); var rest = bone.ToDictionary(p => p.Key, p => p.Value.rotation); var down = new Dictionary<string, Quaternion> { { "upperArmL", Quaternion.Euler(0, 0, 74) }, { "upperArmR", Quaternion.Euler(0, 0, -74) } };
            void Turn(string b, Quaternion q) { bone[b].localRotation = Quaternion.Inverse(rest[bone[b].parent.name]) * q * rest[b]; }
            foreach (var p in down) Turn(p.Key, p.Value); foreach (var c in data.constraints) if (down.TryGetValue(c.source, out var q)) Turn(c.bone, Quaternion.Slerp(Quaternion.identity, q, c.weight));
            if (cur.Braid != 0) foreach (var b in new[] { "braid1L", "braid1R" }) Turn(b, Quaternion.Euler(-cur.Braid, 0, 0)); // ちびコハコにも同じ名前の骨があるので、上で除いてある
            foreach (var r in go.GetComponentsInChildren<SkinnedMeshRenderer>()) { r.updateWhenOffscreen = true; r.forceMatrixRecalculationPerRender = true; }
            var idle = AssetDatabase.LoadAssetAtPath<AnimationClip>(Root + "/Kohako/Generated/Animations/Navi_Motion_Float.anim"); if (idle != null) idle.SampleAnimation(navi.gameObject, 1); // 浮いている時の姿
            Snap(Cover, 24, .10f, 1.36f, .86f, 1200, 900, 1, .6f, new Color(.90f, .88f, .95f)); // 腰から上・左の斜め前・肩のちびコハコ入り
            var paper = new Color(.97f, .97f, .98f); foreach (var (yaw, x) in new[] { (0, .12f), (38, .04f), (90, -.04f), (180, -.12f) }) Snap("08_kohako_" + yaw.ToString("000"), yaw, x, 1.38f, .86f, 720, 720, 1, .6f, paper);
            var cloth = go.GetComponentsInChildren<SkinnedMeshRenderer>(true).Where(r => r.sharedMaterials.Any(Shining)).ToArray(); var paint = cloth.Select(r => r.sharedMaterials).ToArray();
            foreach (var on in cloth.Length == 0 ? new[] { true } : new[] { true, false }) // 光る材質が無い着は、同じ明るさの絵を1通りだけ
            {
                if (!on) foreach (var r in cloth) r.sharedMaterials = r.sharedMaterials.Select(m => { if (!Shining(m)) return m; var copy = new Material(m); copy.SetFloat("_UseEmission", 0); dark.Add(copy); return copy; }).ToArray();
                foreach (var (name, power, around, back) in new[] { ("akarui", 1f, .6f, new Color(.93f, .95f, .96f)), ("yugata", .45f, .27f, new Color(.35f, .38f, .43f)), ("kurai", .1f, .06f, new Color(.08f, .09f, .11f)) }) foreach (var yaw in new[] { 0, 180 }) Snap("09_hikari_" + name + "_" + yaw.ToString("000") + (cloth.Length == 0 ? "" : on ? "_on" : "_off"), yaw, 0, 1.055f, .92f, 600, 700, power, around, back);
            }
            if (Armed)
            {
                for (var i = 0; i < cloth.Length; i++) cloth[i].sharedMaterials = paint[i];
                Hold(go); var hand = bone["handR"]; float Side(int yaw) { return Vector3.Dot(hand.position, Quaternion.LookRotation(Quaternion.Euler(0, -yaw, 0) * Vector3.back) * Vector3.right); } // 手が、その向きの絵の真ん中に来るずらし方
                Snap("10_naginata_tachi_mae", 0, 0, .86f, 1.9f, 700, 1000, 1, .6f, paper); Snap("10_naginata_tachi_yoko", -90, .42f, .86f, 2.35f, 1000, 1000, 1, .6f, paper); foreach (var yaw in new[] { 0, -90 }) Snap("10_naginata_tachi_te_" + (yaw == 0 ? "mae" : "yoko"), yaw, Side(yaw), hand.position.y, .32f, 720, 720, 1, .6f, paper);
                var arm = Uprights[cur.Id]; foreach (var p in arm) Turn(p.Key, p.Value); foreach (var c in data.constraints) if (arm.TryGetValue(c.source, out var q)) Turn(c.bone, Quaternion.Slerp(Quaternion.identity, q, c.weight)); // 立てて持つ
                foreach (var yaw in new[] { 0, -40 }) Snap("10_naginata_tate_" + (yaw == 0 ? "mae" : "naname"), yaw, 0, 1.135f, 2.62f, 800, 1200, 1, .6f, paper); foreach (var yaw in new[] { 0, -90 }) Snap("10_naginata_tate_te_" + (yaw == 0 ? "mae" : "yoko"), yaw, Side(yaw), hand.position.y, .32f, 720, 720, 1, .6f, paper);
                hand.GetComponentsInChildren<MeshFilter>(true).Single(m => m.name == Blade).transform.localRotation = new Quaternion(0, 1, 0, 0); Snap("10_naginata_kaesu_mae", 0, 0, 1.135f, 2.62f, 800, 1200, 1, .6f, paper); // 刃を返す（柄を軸に半回転）
            }
            Say("表紙と、ちびコハコと、明るさを変えた絵" + (Armed ? "と、薙刀を持った絵" : "") + " " + n + "枚");
        }
        catch (Exception e) { Say("表紙と、ちびコハコと、明るさを変えた絵は途中で止まりました（" + n + "枚まで。" + Why(e) + "）"); }
        finally { foreach (var l in lights) if (l != null) l.enabled = true; RenderSettings.ambientMode = mode; RenderSettings.ambientLight = ambient; src.SetActive(true); foreach (var o in new UnityEngine.Object[] { go, light.gameObject, cam.gameObject }.Concat(dark)) UnityEngine.Object.DestroyImmediate(o); }
    }
    static bool Shining(Material m) { return m != null && m.HasProperty("_UseEmission") && m.GetFloat("_UseEmission") > .5f; }
    // 薙刀を立てて持つ時の、右の肩と腕の向き（BOXP-1532 の比較ページの「立てて持つ」と同じ姿勢。立ち姿の体の軸での回し方）
    static readonly Dictionary<string, Dictionary<string, Quaternion>> Uprights = new Dictionary<string, Dictionary<string, Quaternion>> {
        { "henshin", new Dictionary<string, Quaternion> { { "shoulderR", new Quaternion(0, -.090574f, -.079960f, .992675f) }, { "upperArmR", new Quaternion(-.180539f, .117113f, -.487325f, .846289f) }, { "lowerArmR", new Quaternion(-.037730f, -.386881f, -.015845f, .921221f) }, { "handR", new Quaternion(-.189650f, -.251201f, .336639f, .887471f) } } },
        { "kani", new Dictionary<string, Quaternion> { { "shoulderR", new Quaternion(0, -.075740f, -.079802f, .993929f) }, { "upperArmR", new Quaternion(-.160018f, .106483f, -.495866f, .846860f) }, { "lowerArmR", new Quaternion(-.038252f, -.395946f, -.016511f, .917328f) }, { "handR", new Quaternion(-.189581f, -.250806f, .346029f, .883979f) } } } };
    // 絵を撮る写しに、薙刀を持たせる。編集中は、Modular Avatar も手の合図の動きも働かないので、書き出しの時と同じ所（右手の骨の下）へこちらで移し、右手の指には、付けた時にできた「握る」の動きの値を入れる。骨へ直すのは、体のファイルをもう1つ置いて行う（この写しの腕の向きを変えないため）
    static void Hold(GameObject go)
    {
        var an = go.GetComponent<Animator>(); var te = go.transform.Find("HitohakoNaginata/Te"); foreach (var c in te.GetComponents<MonoBehaviour>()) UnityEngine.Object.DestroyImmediate(c);
        te.SetParent(an.GetBoneTransform(HumanBodyBones.RightHand), false); te.localPosition = Vector3.zero; te.localRotation = Quaternion.identity; te.Find("Oku/" + Blade).gameObject.SetActive(true);
        var clip = AssetDatabase.LoadAssetAtPath<AnimationClip>(Root + "/Naginata/Generated/" + cur.Id + "/Hand_Nigiru.anim"); var body = UnityEngine.Object.Instantiate(AssetDatabase.LoadAssetAtPath<GameObject>(AssetDatabase.GetAssetPath(an.avatar)));
        try
        {
            using (var poser = new HumanPoseHandler(an.avatar, body.transform))
            {
                var pose = new HumanPose(); poser.GetHumanPose(ref pose); foreach (var b in AnimationUtility.GetCurveBindings(clip)) pose.muscles[Array.IndexOf(HumanTrait.MuscleName, b.propertyName.Replace("RightHand.", "Right ").Replace('.', ' '))] = AnimationUtility.GetEditorCurve(clip, b).Evaluate(0); poser.SetHumanPose(ref pose);
            }
            var bent = body.GetComponentsInChildren<Transform>(true).GroupBy(t => t.name).ToDictionary(g => g.Key, g => g.First()); for (var b = HumanBodyBones.RightThumbProximal; b <= HumanBodyBones.RightLittleDistal; b++) { var finger = an.GetBoneTransform(b); finger.localRotation = bent[finger.name].localRotation; }
        }
        finally { UnityEngine.Object.DestroyImmediate(body); }
    }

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

    // 合図の顔で自動（face-tracking-spec の6.5の表）: 書き出した物に合図の値を入れて、出た時と消えた時を測る。知らせるだけで、違っても止めない
    static void Auto(GameObject prefab)
    {
        var text = new StringBuilder(); var off = 0; var count = 0;
        try
        {
            var own = Kit.HitohakoData.Load(); var made = AssetDatabase.FindAssets("t:AnimatorController", new[] { Root + "/FaceTracking" }).Select(g => AssetDatabase.LoadAssetAtPath<AnimatorController>(AssetDatabase.GUIDToAssetPath(g))).SelectMany(c => c.layers).ToArray();
            foreach (var (item, layer, name, sign, wait) in new[] { (own.extras[0], "Hitohako Auto Guru", "寄り目", "FT/v2/EyeLeftX=0.6,FT/v2/EyeRightX=-0.6", .4f), (own.extras[1], "Hitohako Auto Hoho", "頬をふくらませる", "FT/v2/CheekPuffLeft=1,FT/v2/CheekPuffLeft1=1,FT/v2/CheekPuffLeft2=1,FT/v2/CheekPuffLeft4=1", .35f) })
            {
                var drives = made.Single(l => l.name == layer).stateMachine.states.ToDictionary(s => Animator.StringToHash(s.state.name), s => s.state.behaviours.OfType<VRCAvatarParameterDriver>().SelectMany(b => b.parameters).ToArray()); var stop = string.Join(",", Pairs(sign).Keys.Select(k => k + "=0")); var show = (wait, .8f); var gone = (1.5f, 2f);
                foreach (var (what, auto, then, seconds, want) in new[] { ("8秒続ける", 1, "", 8, new[] { show, (wait + 4.9f, 5.9f) }), ("1.5秒でやめる", 1, stop, 4, new[] { show, gone }), ("続けたまま、1.5秒の所で「えがお」を選ぶ", 1, "HitohakoFace=1,HitohakoHold=3,HitohakoNow=1", 4, new[] { show, gone }), ("自動は切のまま、3秒続ける", 0, "", 3, new (float, float)[0]) })
                {
                    var at = Play(prefab, layer, item.shape, drives, own.auto.param + "=" + auto, sign, then, seconds); count++; var good = TurnLine.Fine(at, want); if (!good) off++;
                    text.AppendLine((good ? "同じ" : "違う") + "\t" + name + "を、" + what + ": " + (at.Count == 0 ? "何も出ない" : string.Join("、", at.Select((t, i) => t.ToString("0.00", CultureInfo.InvariantCulture) + "秒で" + (i % 2 == 0 ? "出る" : "消える")))));
                }
            }
        }
        catch (Exception e) { off++; text.AppendLine("途中で止まった " + Why(e)); }
        File.WriteAllText(Out("auto.txt"), text.ToString()); Say("合図の顔で自動の試し: " + count + "通りのうち、決まりと違う物 " + off + "通り");
    }
    // 合図を入れてから、形が半分より強くなった時と、弱くなった時の秒を、順に返す。then は1.5秒の所で入れる値。値を書く部品（VRCAvatarParameterDriver）は VRChat の中でしか働かないので、その部品に書いてある値（drives）を、その段に入った時にこちらで入れる（「よぶ」と同じ）
    static List<float> Play(GameObject prefab, string layer, string shape, Dictionary<int, VRC.SDKBase.VRC_AvatarParameterDriver.Parameter[]> drives, string auto, string sign, string then, int seconds)
    {
        var go = UnityEngine.Object.Instantiate(prefab); var turns = new List<float>();
        try
        {
            var an = Started(go); var body = go.GetComponent<VRCAvatarDescriptor>().VisemeSkinnedMesh; var n = body.sharedMesh.GetBlendShapeIndex(shape); var at = Enumerable.Range(0, an.layerCount).First(i => an.GetLayerName(i).Contains(layer)); int was = 0; var on = false;
            void Enter(string set) { foreach (var v in Pairs(set)) if (!Put(an, v.Key, v.Value)) throw new Exception("無い名前 " + v.Key); }
            Enter("EyeTrackingActive=1,LipTrackingActive=1,IsLocal=1,Smoothing/Local=0.25," + auto);
            for (var i = -60; i < seconds * 60; i++) // はじめの1秒は、落ち着くまで待つ
            {
                if (i == 0) Enter(sign); if (i == 90) Enter(then); an.Update(1 / 60f); var state = an.GetCurrentAnimatorStateInfo(at).shortNameHash; if (state != was) foreach (var p in drives[was = state]) Put(an, p.name, p.value);
                if (body.GetBlendShapeWeight(n) > 50 != on) { on = !on; turns.Add((i + 1) / 60f); }
            }
            return turns;
        }
        finally { UnityEngine.Object.DestroyImmediate(go); }
    }

    static VRCAvatarDescriptor.CustomAnimLayer Layer(GameObject go, VRCAvatarDescriptor.AnimLayerType type) { return go.GetComponent<VRCAvatarDescriptor>().baseAnimationLayers.First(l => l.type == type); }
    static Animator Started(GameObject go) { return Started(go, Layer(go, VRCAvatarDescriptor.AnimLayerType.FX).animatorController); } // 書き出した物の写しに、その中の FX の制御表を付けて動かし始める
    static Animator Started(GameObject go, RuntimeAnimatorController table)
    {
        var an = go.GetComponent<Animator>(); an.cullingMode = AnimatorCullingMode.AlwaysAnimate; an.runtimeAnimatorController = table; an.Rebind(); an.Update(0); return an;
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
                var p = bones.Where(q => q.rootTransform != null && q.rootTransform.name == c.root).ToArray(); var polar = Maybe<float[]>(c, "polar"); var bend = polar != null && polar.Length == 3 ? polar[1] : c.maxAngle; // polar: 曲がる上限が、向きごとに違う
                T(p.Length == 1 && Near(p[0].pull, c.pull) && Near(p[0].spring, c.spring) && Near(p[0].stiffness, c.stiffness) && Near(p[0].gravity, c.gravity) && Near(p[0].gravityFalloff, c.falloff) && Near(p[0].immobile, c.immobile) && Near(p[0].maxAngleX, bend) && Near(p[0].radius, c.radius) && p[0].colliders.Count(q => q != null) == c.colliders.Length && Hands(p[0], c), "揺れの値 " + c.name);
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

    // ---- 書き出した物の「ふれる」（naginata-spec の12節）: 一式の検査を、書き出した物の写しで、もう一度流す。編集中の体で合っていても、書き出しで外れたら、VRChat では触れないため。返すのは、合わない訳（空なら合格）。ふれるの検査が無い前の版でも、胸の揺れの設定だけは見る
    static string Touch(GameObject prefab)
    {
        var check = Own("CheckTouch"); if (check == null) return Chest(prefab, new string[0], false); var lines = new List<string>(); var go = UnityEngine.Object.Instantiate(prefab);
        try
        {
            var navi = go.transform.Find(Navi); var data = Kit.HitohakoData.Load(); var sway = go.GetComponentsInChildren<VRCPhysBone>(true).Where(p => !p.transform.IsChildOf(navi)).ToArray(); var names = sway.Select(p => p.name).ToArray(); var want = data.physbones.Select(p => "PB_" + p.name).ToArray(); var odd = want.Except(names).Concat(names.Except(want)).ToArray();
            if (names.Length != want.Length || odd.Length != 0) lines.Add("不合格 ふれる: 揺れの部品が " + names.Length + "個（" + want.Length + "個のはず" + (odd.Length == 0 ? "" : "。合わない名前 " + string.Join("、", odd)) + "）"); // 一式の検査は、書き出しで部品が消えても気付かない
            check.Invoke(null, new object[] { go, data, sway, go.GetComponentsInChildren<SkinnedMeshRenderer>(true).Where(s => !s.transform.IsChildOf(navi)).ToArray(), (Action<bool, string>)((ok, s) => lines.Add((ok ? "合格  " : "不合格 ") + s)) });
        }
        catch (Exception e) { lines.Add("不合格 ふれる: 途中で止まった " + Why(e)); }
        finally { UnityEngine.Object.DestroyImmediate(go); }
        var bad = lines.Where(l => l.StartsWith("不合格 ", StringComparison.Ordinal)).ToArray(); File.WriteAllLines(Out("fureru.txt"), lines); Say("書き出した物の「ふれる」: " + lines.Count + "件のうち、不合格 " + bad.Length + "件"); return bad.Length != 0 ? string.Join(" / ", bad) : new[] { Touched(lines), Chest(prefab, lines, false) }.FirstOrDefault(s => s != "") ?? "";
    }

    // ---- 書き出した物の、手持ちの薙刀（naginata-spec の12節の表）。指の場所のほかは、1つでも違えば止める。返すのは、合わない訳（空なら合格）
    const string Blade = "Naginata", SdkHands = "404d228aeae421f4590305bc4cdaba16"; // 薙刀の形の部品の名前（右手の骨の下の Te/Oku の中）・SDK の手の合図の動き（vrc_AvatarV3HandsLayer）の番号
    [Serializable] class NagiMesh { public float[] edge = null; }
    [Serializable] class NagiParam { public string name = null, label = null; }
    [Serializable] class NagiHand { public string layer = null, state = null, clip = null; }
    [Serializable] class NagiPoint { public string h = null; public float[] p = null; }
    [Serializable] class NagiForm { public string key = null, label = null; public float[] pos = null, rot = null; public NagiPoint[] joints = null; }
    [Serializable] class NagiFile { public int triangles = 0; public NagiMesh mesh = null; public NagiParam[] @params = null; public NagiHand[] hands = null; public NagiForm[] forms = null; public NagiForm Form { get { return forms.Single(f => f.key == cur.Id); } } } // 一式の薙刀の表（Data/naginata.json）のうち、ここで使う所
    static NagiFile Nagi() { return JsonUtility.FromJson<NagiFile>(File.ReadAllText(Root + "/Naginata/Data/naginata.json")); }
    static Vector3 V(float[] a) { return new Vector3(a[0], a[1], a[2]); }
    static long Triangles(Mesh m) { return m == null ? 0 : Enumerable.Range(0, m.subMeshCount).Sum(i => (long)m.GetIndexCount(i)) / 3; }
    static string Naginata(GameObject prefab)
    {
        var text = new StringBuilder(); var off = new List<string>(); var count = 0; void T(bool ok, string s) { count++; if (!ok) off.Add(s); text.AppendLine((ok ? "同じ" : "違う") + "\t" + s); } var made = new List<GameObject>(); GameObject Copy() { var o = UnityEngine.Object.Instantiate(prefab); made.Add(o); return o; }
        try
        {
            var d = Nagi(); var form = d.Form; var go = Copy(); var hand = go.GetComponent<Animator>().GetBoneTransform(HumanBodyBones.RightHand); var all = go.GetComponentsInChildren<MeshFilter>(true).Where(m => m.name == Blade).ToArray(); if (hand == null || all.Length != 1 || !all[0].transform.IsChildOf(hand)) throw new Exception("薙刀が、右手の骨の下に1つだけ、になっていない（" + all.Length + "）");
            // 制御表を付ける前の立ち姿で見る: 場所・向き・隠れている所・形・材質・マスク
            var item = all[0].transform; var back = Quaternion.Inverse(go.transform.rotation); var rest = back * hand.rotation; var gap = (back * (item.position - hand.position) - V(form.pos)).magnitude * 1000; var tilt = Quaternion.Angle(back * item.rotation, new Quaternion(form.rot[0], form.rot[1], form.rot[2], form.rot[3]));
            T(gap < 1 && tilt < 1 && (item.lossyScale - Vector3.one).magnitude < .01f, "手からの場所と向きと大きさが表と同じ（差 " + gap.ToString("0.00", CultureInfo.InvariantCulture) + "mm・" + tilt.ToString("0.00", CultureInfo.InvariantCulture) + "度・大きさ " + item.lossyScale.x.ToString("0.###", CultureInfo.InvariantCulture) + "）");
            var above = new List<string>(); for (var t = item.parent; t != hand; t = t.parent) if (!t.gameObject.activeSelf) above.Add(t.name); T(!item.gameObject.activeSelf && above.Count == 0, "着た直後は手ぶら（隠れているのは薙刀だけ" + (above.Count == 0 ? "" : "ではない: " + string.Join("、", above)) + "）");
            var skin = item.GetComponent<MeshRenderer>(); var paint = skin == null ? new Material[0] : skin.sharedMaterials; T(Triangles(all[0].sharedMesh) == d.triangles && skin != null && skin.enabled && paint.Length == 1 && paint[0] != null && paint[0].shader != null && paint[0].GetTexture("_MainTex") != null, "三角形 " + Triangles(all[0].sharedMesh) + "・材質 " + paint.Length + "（色の絵が入っている）");
            // 設定とメニュー
            var desc = go.GetComponent<VRCAvatarDescriptor>(); var sync = desc.expressionParameters.parameters; var menu = desc.expressionsMenu.controls; T(d.@params.Select(p => p.name).OrderBy(x => x).SequenceEqual(BladeLine.Steps.Select(s => s.name).Distinct().OrderBy(x => x)), "切り替える設定は、表の2つ（" + string.Join("、", d.@params.Select(p => p.name)) + "）");
            foreach (var p in d.@params)
            {
                var mine = sync.Where(q => q.name == p.name).ToArray(); T(mine.Length == 1 && mine[0].valueType == VRC.SDK3.Avatars.ScriptableObjects.VRCExpressionParameters.ValueType.Bool && mine[0].defaultValue == 0 && !mine[0].saved && mine[0].networkSynced, "設定「" + p.label + "」は1つだけで、はじめは切・保存しない・ほかの人にも届く（" + mine.Length + "）");
                var show = menu.Count(c => c.name == p.label && c.parameter != null && c.parameter.name == p.name && c.value == 1 && c.type == VRC.SDK3.Avatars.ScriptableObjects.VRCExpressionsMenu.Control.ControlType.Toggle); T(show == 1, "メニューの一番上に「" + p.label + "」が1つある（" + show + "）");
            }
            T(menu.Count <= 8 && desc.expressionParameters.CalcTotalCost() <= 256, "メニューの一番上は " + menu.Count + " 個（8 個まで）、同期する量は " + desc.expressionParameters.CalcTotalCost() + "（256 まで）");
            // 動きの入れ方
            var fx = Layer(go, VRCAvatarDescriptor.AnimLayerType.FX); T(!fx.isDefault && fx.animatorController != null && fx.mask == null, "FX の動きに、動かす物を絞るマスクが無い（あると、VRChat では刃の向きが変わらない）");
            var te = Layer(go, VRCAvatarDescriptor.AnimLayerType.Gesture); T(!te.isDefault && te.animatorController != null && te.mask != null && Enumerable.Range(0, (int)AvatarMaskBodyPart.LastBodyPart).Select(i => (AvatarMaskBodyPart)i).All(p => te.mask.GetHumanoidBodyPartActive(p) == (p == AvatarMaskBodyPart.LeftFingers || p == AvatarMaskBodyPart.RightFingers)), "手の合図の動きが入っていて、動かすのは指だけ");
            // 出す・しまう・刃を返す（8手）。刃の向きは、手の骨から見て測る（制御表を付けると、腕の姿勢が変わるため）
            var an = Started(go); string See() { return BladeLine.Seen(item.gameObject.activeSelf, (rest * (Quaternion.Inverse(hand.rotation) * (item.rotation * V(d.mesh.edge)))).x); } void Run(params Animator[] who) { for (var i = 0; i < 30; i++) foreach (var a in who) a.Update(1 / 60f); }
            Run(an); T(See() == BladeLine.Empty, "0手目 何もしない: " + See()); var n = 0;
            foreach (var (name, on, want) in BladeLine.Steps) { var known = Put(an, name, on); Run(an); var got = See(); T(known && got == want, ++n + "手目 「" + d.@params.Single(p => p.name == name).label + "」を" + (on == 1 ? "入れる" : "切る") + ": " + got + (got == want ? "" : "（決まりは " + want + "）") + (known ? "" : "（設定が無い）")); }
            // 手の合図: 薙刀を しまう → 持つ → しまう の順に、合図 0〜7 を両手に入れる。足した「握る」「添える」のほかは、SDK の元の動きと同じ段にいる（しまっている間も、持っていて添えない左手も、いつもの合図のまま）
            var ours = Started(Copy(), te.animatorController); var plain = Started(Copy(), AssetDatabase.LoadAssetAtPath<RuntimeAnimatorController>(AssetDatabase.GUIDToAssetPath(SdkHands))); int At(Animator a, string layer) { return Enumerable.Range(0, a.layerCount).Single(i => a.GetLayerName(i).Contains(layer)); } int Now(Animator a, string layer) { return a.GetCurrentAnimatorStateInfo(At(a, layer)).shortNameHash; }
            foreach (var hold in new[] { 0, 1, 0 })
                for (var g = 0; g < 8; g++)
                {
                    foreach (var a in new[] { ours, plain }) foreach (var side in new[] { "Left", "Right" }) if (!Put(a, "Gesture" + side, g) || !Put(a, "Gesture" + side + "Weight", g == 0 ? 0 : 1)) throw new Exception("手の合図の設定が無い"); if (!Put(ours, BladeLine.Steps[0].name, hold)) throw new Exception("手の合図の動きに、薙刀の設定が無い"); var seen = d.hands.Select(h => new HashSet<int>()).ToArray(); for (var i = 0; i < 30; i++) { foreach (var a in new[] { ours, plain }) a.Update(1 / 60f); if (i >= 18) for (var k = 0; k < seen.Length; k++) seen[k].Add(Now(ours, d.hands[k].layer)); } // 段の移り変わりは 0.1 秒。0.3 秒より後は動かないはず（条件が抜けると、2つの段を行ったり来たりする）
                    for (var k = 0; k < seen.Length; k++)
                    {
                        var h = d.hands[k]; bool grip = Now(ours, h.layer) == Animator.StringToHash(h.state), same = grip || Now(ours, h.layer) == Now(plain, h.layer), still = seen[k].Count == 1; var want = BladeLine.Grips(hold == 1, h.clip == "R", g);
                        T(grip == want && same && still, (hold == 1 ? "持って" : "しまって") + "、手の合図 " + g + ": " + (h.clip == "R" ? "右手は「握る」" : "左手は「添える」") + (grip ? "になる" : "にならない") + (grip != want ? "（決まりと逆）" : same ? "" : "が、いつもの合図とも違う") + (still ? "" : "（行ったり来たりして、落ち着かない）"));
                    }
                }
            // 指の場所（知らせるだけ）: 両手がグーで薙刀を持った時の、表の場所との差
            foreach (var side in new[] { "Left", "Right" }) Put(ours, "Gesture" + side, 1); Put(ours, BladeLine.Steps[0].name, 1); Run(ours); var far = new List<string>();
            foreach (var h in d.hands)
            {
                var side = h.clip == "R" ? "Right" : "Left"; var palm = ours.GetBoneTransform(side == "Right" ? HumanBodyBones.RightHand : HumanBodyBones.LeftHand); var still = back * Rest(prefab, palm.name).rotation; float worst = 0; var where = "";
                foreach (var j in form.joints.Where(j => j.h.StartsWith(side, StringComparison.Ordinal) && !j.h.EndsWith("Tip", StringComparison.Ordinal))) { var t = ours.GetBoneTransform((HumanBodyBones)Enum.Parse(typeof(HumanBodyBones), j.h)); var away = t == null ? 999 : (still * (Quaternion.Inverse(palm.rotation) * (t.position - palm.position)) - V(j.p)).magnitude * 1000; if (away > worst) { worst = away; where = j.h; } }
                far.Add((side == "Right" ? "右手" : "左手") + " " + worst.ToString("0.0", CultureInfo.InvariantCulture) + "mm（" + where + "）");
            }
            text.AppendLine("参考\t握った時の指の節と、表の場所との差のいちばん大きい所: " + string.Join("、", far)); Say("薙刀を握った時の指の節と、表の場所との差のいちばん大きい所（知らせるだけ）: " + string.Join("、", far));
        }
        catch (Exception e) { off.Add("途中で止まった " + Why(e)); text.AppendLine("途中で止まった " + Why(e)); }
        finally { foreach (var o in made) UnityEngine.Object.DestroyImmediate(o); }
        File.WriteAllText(Out("naginata.txt"), text.ToString()); Say("薙刀の場所・出し入れ・刃の向き・手の合図: " + count + "項目のうち、決まりと違う物 " + off.Count + "項目"); return string.Join(" / ", off.Take(5));
    }
    static Transform Rest(GameObject prefab, string bone) { return prefab.GetComponentsInChildren<Transform>(true).First(t => t.name == bone && !t.IsChildOf(prefab.transform.Find(Navi))); } // 書き出した物そのまま（立ち姿）の骨。ちびコハコにも、同じ名前の骨がある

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
            var lost = go.GetComponentsInChildren<Component>(true).Count(c => c == null) + skins.Sum(s => s.bones.Count(b => b == null) + s.sharedMaterials.Count(m => m == null || m.shader == null)); var triangles = skins.Sum(s => Triangles(s.sharedMesh)) + go.GetComponentsInChildren<MeshFilter>(true).Sum(m => Triangles(m.sharedMesh));
            var fx = d.baseAnimationLayers.First(l => l.type == VRCAvatarDescriptor.AnimLayerType.FX).animatorController; var sync = d.expressionParameters; var own = Kit.HitohakoData.Load(); var table = own.ft;
            Func<string, bool, bool, bool> off = (n, save, send) => sync != null && sync.parameters.Count(p => p.name == n) == 1 && sync.parameters.Any(p => p.name == n && p.valueType == VRC.SDK3.Avatars.ScriptableObjects.VRCExpressionParameters.ValueType.Bool && p.defaultValue == 0 && p.saved == save && p.networkSynced == send); // はじめは切の入切が、1つだけある
            var parts = new[] { ("人型", human != null && human.isValid && human.isHuman), ("口の形", d.VisemeSkinnedMesh != null && d.VisemeBlendShapes.Length == 15 && d.VisemeBlendShapes.All(s => d.VisemeSkinnedMesh.sharedMesh.GetBlendShapeIndex(s) >= 0)), ("表情の切り替え", fx != null), ("メニュー", d.expressionsMenu != null && sync != null), ("壊れた部品なし", lost == 0),
                ("追従の形", table.shapes.Concat(table.own).All(s => d.VisemeSkinnedMesh.sharedMesh.GetBlendShapeIndex(s) >= 0)), ("追従の入り切り", new[] { "EyeTrackingActive", "LipTrackingActive", "FT/v2/JawOpen", "HitohakoFace" }.All(n => sync != null && sync.parameters.Any(p => p.name == n))), ("同期する量", sync != null && sync.CalcTotalCost() <= 256), ("ちびコハコ", skins.Count(s => s.sharedMesh.name.StartsWith(Navi, StringComparison.Ordinal)) == 1), ("ちびコハコの設定", NaviNames.All(n => sync != null && sync.parameters.Any(p => p.name == n))),
                ("ぐるぐる目と頬の赤みの形", own.extras.Length == cur.Extras && own.extras.All(e => d.VisemeSkinnedMesh.sharedMesh.GetBlendShapeIndex(e.shape) >= 0)), ("ぐるぐる目と頬の赤みの入切（はじめは切・保存しない）", own.extras.All(e => off(e.param, false, true) && off(e.auto, false, true))), ("合図の顔で自動の入切（はじめは切・同期しない）", off(own.auto.param, true, false)) };
            var missing = parts.Where(p => !p.Item2).Select(p => p.Item1).ToArray(); if (missing.Length != 0) throw new Exception("書き出した物に足りない: " + string.Join("、", missing));
            Say("書き出した物を開き直した: 形 " + skins.Length + "、三角形 " + triangles + "、揺れ " + go.GetComponentsInChildren<VRCPhysBone>(true).Length + "、" + string.Join("・", parts.Select(p => p.Item1)) + "。同期 " + sync.CalcTotalCost() + " / 256、動き " + fx.animationClips.Length); Follow(go); Auto(go); Kohako(go);
            var odd = new[] { ("ふれる", Touch(go)), ("薙刀", Armed ? Naginata(go) : "") }.Where(p => p.Item2 != "").Select(p => p.Item1 + ": " + p.Item2).ToArray(); if (odd.Length != 0) throw new Exception("書き出した物が決まりと違う: " + string.Join(" / ", odd));
        }
        finally { bundle.Unload(true); }
    }

    // ---- 送る前の書き出しの試し（通信なし。だめなら、VRChat に何も作らずに止まる）
    // SDK は書き出しの途中で、開いている場面をファイルへ保存する。だから、道具と一緒に消える写しの場面を開いて、その中の一時的な複製で試す
    // 複製に付ける ID はサーバーに無い。画面のある段では、SDK の窓がそれを引きに行き、「無い」と返ると、窓の中で例外が1つ出る（SDK 3.10.1）。前は毎回、書き出しの中の台本の組み立てに重なっていて、2026-12-29 に1回、そのせいで書き出しごと失敗した。
    // だから、窓が引き終えて例外が出るまで待ってから書き出す。それでも止まった時は、3回まで試す（何も送っていないので、やり直してよい）
    static async Task<string> DryRun(IVRCSdkAvatarBuilderApi builder)
    {
        for (var n = 1; ; n++)
            try { return await DryOnce(builder); }
            catch (Exception e) when (n < 3) { Say("書き出しの試しが止まったので、もう一度試します（" + n + "回目。" + Why(e) + "）"); await Task.Delay(3000); }
    }
    static async Task Quiet(PipelineManager pipe) // SDK の窓は、引いた ID がサーバーに無いと、複製からその ID を消す。消えたら引き終わり。20秒待っても消えなければ、そのまま進む
    {
        for (var n = 0; n < 40 && !string.IsNullOrEmpty(pipe.blueprintId); n++) await Task.Delay(500);
        await Task.Delay(1000); if (string.IsNullOrEmpty(pipe.blueprintId)) pipe.AssignId(PipelineManager.ContentType.avatar);
    }
    static async Task<string> DryOnce(IVRCSdkAvatarBuilderApi builder)
    {
        File.Copy(Scene, Dry, true); AssetDatabase.ImportAsset(Dry); EditorSceneManager.OpenScene(Dry); var target = Only().gameObject; var dry = UnityEngine.Object.Instantiate(target); dry.name = target.name + "_書き出し"; target.SetActive(false);
        try { var pipe = dry.GetComponent<PipelineManager>(); pipe.AssignId(PipelineManager.ContentType.avatar); if (!Application.isBatchMode) await Quiet(pipe); VRC_SdkBuilder.ActiveBuildType = VRC_SdkBuilder.BuildType.Publish; var path = await builder.Build(dry); Say("書き出しの試しは合格 " + (new FileInfo(path).Length / 1048576f).ToString("0.0", CultureInfo.InvariantCulture) + "MB"); return path; }
        finally { if (dry != null) UnityEngine.Object.DestroyImmediate(dry); EditorSceneManager.OpenScene(Scene); }
    }

    // ---- 更新と、読むだけ（画面あり）
    static void TickPanel(bool verify)
    {
        if (phase == 0) { if (!told) { told = true; HitohakoUpdate.Hold(true); NotBegun(); } if (Since < 10) return; Say("Unity が開きました。描画=" + SystemInfo.graphicsDeviceName); EditorSceneManager.OpenScene(Scene); Only(); OpenPanel(); Next(); } // 押す所は、窓を開く前に閉じておく。途中で Unity が読み直しをした時は、待たずに止まる（見張りの無い間に押されないように）
        else if (phase == 1)
        {
            if (!APIUser.IsLoggedIn || APIUser.CurrentUser == null) { if (Since > 60 && !told) { told = true; Say("本人の操作待ち: VRChat のログインが切れています。Unity の「VRChat SDK」の窓でログインしてください"); } return; }
            Say("本人のログインで開けました"); Next();
        }
        else if (phase == 2) { if (Since < 15) return; Begun(); task = verify ? ReadAll() : UpdateAll(); Next(); } // パネルが Builder の画面を作り終えるまで少し待つ
        else Finished();
    }
    [Serializable] class PlanFile { public UpdatePlan[] plans = null; }
    // 計画は、続きの回でも全部（着の一覧の順）を渡す。済んだ体も、案内に「済み」で出すため。頼まれた着（outfits）は、まだ済んでいない物だけ。
    // 置き場所・場面・名前が着の一覧と違う時と、頼まれた着が、印から見た残りと違う時は、始めない
    static UpdatePlan[] Every() { return JsonUtility.FromJson<PlanFile>(File.ReadAllText(Env("PLANS"))).plans; }
    static HitohakoLine.Row[] Plans(bool verify)
    {
        var all = Every(); Func<UpdatePlan, string, bool> has = (p, mark) => File.Exists(Path.Combine(p.state, p.planId, mark));
        if (!all.Where(p => !has(p, "result") && (!verify || has(p, "sending"))).Select(p => p.folder).SequenceEqual(outfits.Select(o => "Assets/" + o.Folder))) throw new Exception("頼まれた着が、送信の印から見た残りと合わない");
        return all.Select(p => { Take(p); return new HitohakoLine.Row { Plan = p, Memo = cur.Memo, Cover = State("thumb.png"), Built = State("built") }; }).ToArray();
    }
    static void Take(UpdatePlan p) { cur = table.Single(o => "Assets/" + o.Folder == p.folder); if (p.scene != Scene || p.names.Last() != cur.Name || p.checker != cur.Folder + ".HitohakoChecker") throw new Exception("計画が、着の一覧と合わない: " + cur.Id); }
    static async Task Heat() { Warm(); for (var n = 0; !Warmed(n); n++) await Task.Delay(1000); }
    static async Task UpdateAll() { End(await HitohakoLine.Run(Plans(false), Heat, p => { Take(p); return DryRun(Builder()); }, () => File.Exists(Out("stop")), Say, Out("gate.png"))); }
    static async Task ReadAll() { End(await HitohakoLine.Read(Plans(true), Say)); }
}
