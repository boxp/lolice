// BOXP-920（plan.md 段階 4 の準備）: Owner 立ち会いの初回アップロードの前に、現用アバター 1 体を照合し、PC 版の
// パフォーマンスランクを SDK 公開の計算で記録し、対象を選んで VRChat SDK パネルを開いた状態で Editor を残す。
// ops/upload-prep.sh がコピーの埋め込みパッケージ Packages/jp.boxp.ops-probe/Editor/ に一時的に置き、準備が終わったら消す。
// 仕様: vault Projects/vrchat-avatar-on-lolice/upload-prep-spec.md
//
// - 画面付き（unity open）で、プロジェクト直下に BoxpUploadPrep.request（key=value の行）があると起動後に 1 回だけ動く
//   （依頼ファイルはすぐ消す）。
// - ビルド・アップロード・ログイン・著作権同意・公開設定や名前の変更は一切しない（それらの API を呼ぶ行を置かない）。
//   シーンは保存しない。SDK は改変しない。SDK の型は名前で探す。
// - 合格なら ready を書いて Editor を終了しない（Owner が noVNC で操作する）。合格しなければ not-ready を書き、保存せずに終了する。
// - build guard（BoxpUploadGuard、SDK 公開のビルド前フック）: blueprintId が依頼の接頭辞で始まらないアバターのビルドを止める（ビルドは始めない）。
// - 引き渡しの後、Owner のログインで Builder が作られたら、SDK 公開の SelectAvatar で Builder の選択を対象にし、結果を builder-selected に書く。
using System;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using UnityEditor;
using UnityEditor.SceneManagement;
using UnityEngine;

[InitializeOnLoad]
public static class BoxpUploadPrep
{
    const string Request = "BoxpUploadPrep.request";

    static string outPath = "boxp-upload-prep.txt";
    static string progressPath, scenePath, targetName, blueprintPrefix, pluginPath;
    static double t0;
    static GameObject target;

    static BoxpUploadPrep()
    {
        if (Application.isBatchMode || !File.Exists(Request)) return;
        try
        {
            foreach (var line in File.ReadAllLines(Request))
            {
                var i = line.IndexOf('=');
                if (i <= 0) continue;
                var k = line.Substring(0, i).Trim();
                var v = line.Substring(i + 1).Trim();
                if (k == "out") outPath = v;
                else if (k == "progress") progressPath = v;
                else if (k == "scene") scenePath = v;
                else if (k == "name") targetName = v;
                else if (k == "blueprint") blueprintPrefix = v;
                else if (k == "plugin") pluginPath = v;
            }
            File.Delete(Request);
        }
        catch (Exception e)
        {
            Debug.LogError("[BoxpUploadPrep] request: " + Short(e));
            return;
        }
        EditorApplication.delayCall += Start;
    }

    static void W(string key, object value)
    {
        var line = key + ": " + value;
        Debug.Log("[BoxpUploadPrep] " + line);
        try { File.AppendAllText(outPath, line + "\n"); } catch (Exception) { }
    }

    // 結果ファイルに加えて進行表示（xterm が tail している）にも書く。引き渡しの後の行に使う。
    static void WP(string key, object value)
    {
        W(key, value);
        if (string.IsNullOrEmpty(progressPath)) return;
        try { File.AppendAllText(progressPath, key + ": " + value + "\n"); } catch (Exception) { }
    }

    internal static string Short(Exception e)
    {
        if (e == null) return "null";
        while ((e is TargetInvocationException || e is AggregateException) && e.InnerException != null) e = e.InnerException;
        var msg = (e.Message ?? "").Replace("\n", " ").Replace("\r", " ");
        if (msg.Length > 300) msg = msg.Substring(0, 300);
        return e.GetType().FullName + ": " + msg;
    }

    internal static Type FindType(string fullName)
    {
        foreach (var asm in AppDomain.CurrentDomain.GetAssemblies())
        {
            Type t = null;
            try { t = asm.GetType(fullName, false); } catch (Exception) { }
            if (t != null) return t;
        }
        return null;
    }

    // 読むだけ（ログイン状態を変えない）。
    static object LoggedIn()
    {
        var t = FindType("VRC.Core.APIUser");
        var p = t == null ? null : t.GetProperty("IsLoggedIn", BindingFlags.Public | BindingFlags.Static);
        if (p == null) return "unknown";
        try { return p.GetValue(null); } catch (Exception e) { return "error " + Short(e); }
    }

    [DllImport("libdl.so.2")] static extern IntPtr dlopen(string file, int mode);
    [DllImport("libdl.so.2")] static extern IntPtr dlerror();

    // シェーダーコンパイラプラグインがこの Editor のプロセスで読み込めるかだけを確かめる（RTLD_NOW で依存も解決させる）。
    // プラグインの関数は呼ばない。読み込んだあと自分の /proc/self/maps に載ったかを書く。
    static void PluginSelfCheck()
    {
        string dl = "failed", err = "";
        try
        {
            if (string.IsNullOrEmpty(pluginPath) || !File.Exists(pluginPath)) err = "plugin path missing";
            else if (dlopen(pluginPath, 2) != IntPtr.Zero) dl = "ok";
            else { var p = dlerror(); err = p == IntPtr.Zero ? "dlopen null" : Marshal.PtrToStringAnsi(p); }
        }
        catch (Exception e) { err = Short(e); }
        bool mapped = false;
        try { mapped = File.ReadAllText("/proc/self/maps").Contains("libvrc_shader_compiler_plugin.so"); } catch (Exception) { }
        W("shader-plugin-self", "dlopen=" + dl + " mapped=" + mapped + (err.Length > 0 ? " err=" + err.Replace("\n", " ") : ""));
    }

    // build guard が効く状態か: 設定が読めて接頭辞が依頼と同じで、guard の型が SDK のビルド前フックの型を実装していること。
    static void GuardCheck()
    {
        try
        {
            var hook = FindType("VRC.SDKBase.Editor.BuildPipeline.IVRCSDKPreprocessAvatarCallback");
            var p = BoxpUploadGuard.ReadPrefix();
            if (hook == null || !hook.IsAssignableFrom(typeof(BoxpUploadGuard))) W("build-guard", "inactive hook type missing");
            else if (string.IsNullOrEmpty(p)) W("build-guard", "inactive guard file unreadable");
            else if (p != blueprintPrefix) W("build-guard", "inactive prefix differs from request");
            else W("build-guard", "active prefix=" + p);
        }
        catch (Exception e) { W("build-guard", "inactive " + Short(e)); }
    }

    static int MissingScripts(GameObject root)
    {
        int n = 0;
        foreach (var t in root.GetComponentsInChildren<Transform>(true))
            n += GameObjectUtility.GetMonoBehavioursWithMissingScriptCount(t.gameObject);
        return n;
    }

    static void Start()
    {
        try
        {
            W("mode", "gui");
            W("unity", Application.unityVersion + " platform=" + Application.platform);
            W("active-build-target", EditorUserBuildSettings.activeBuildTarget);
            W("compile-failed", EditorUtility.scriptCompilationFailed);
            W("logged-in", LoggedIn());
            var scene = EditorSceneManager.OpenScene(scenePath, OpenSceneMode.Single);
            W("scene-opened", scene.IsValid() + " path=" + scene.path);
            var matches = scene.GetRootGameObjects()
                .SelectMany(r => r.GetComponentsInChildren<Transform>(true))
                .Select(t => t.gameObject)
                .Where(g => g.name == targetName)
                .ToArray();
            W("target-matches", matches.Length);
            if (matches.Length == 1) CheckTarget(matches[0]);
        }
        catch (Exception e)
        {
            W("scene-exception", Short(e));
            target = null;
        }
        if (target == null) { NotReady("target not confirmed"); return; }
        Perf(target);
        try
        {
            Selection.activeGameObject = target;
            EditorGUIUtility.PingObject(target);
            W("selected", Selection.activeGameObject == target);
        }
        catch (Exception e) { W("select-exception", Short(e)); }
        PluginSelfCheck();
        GuardCheck();
        bool menu = false;
        try { menu = EditorApplication.ExecuteMenuItem("VRChat SDK/Show Control Panel"); }
        catch (Exception e) { W("menu-exception", Short(e)); }
        W("menu-show-control-panel", menu);
        t0 = EditorApplication.timeSinceStartup;
        EditorApplication.update += Tick;
    }

    static void CheckTarget(GameObject g)
    {
        var descType = FindType("VRC.SDKBase.VRC_AvatarDescriptor");
        var pmType = FindType("VRC.Core.PipelineManager");
        var d = descType == null ? null : g.GetComponent(descType);
        var pm = pmType == null ? null : g.GetComponent(pmType);
        string bp = null;
        if (pm != null)
        {
            var f = pmType.GetField("blueprintId", BindingFlags.Public | BindingFlags.Instance);
            bp = f == null ? null : f.GetValue(pm) as string;
        }
        var match = !string.IsNullOrEmpty(blueprintPrefix) && bp != null && bp.StartsWith(blueprintPrefix, StringComparison.Ordinal);
        W("target", "active=" + g.activeInHierarchy + " descriptor=" + (d != null ? d.GetType().Name : "none") +
            " pipeline=" + (pm != null) + " blueprint-match=" + match + " missing-scripts=" + MissingScripts(g) +
            " root=" + (g.transform.parent == null));
        if (d != null && pm != null && match) target = g;
    }

    // SDK パネルの Builder タブと同じ計算（AvatarPerformance.CalculatePerformanceStats、PC は isMobile=false）。
    // 総合評価と、Good より悪いカテゴリだけを書く。値を変える操作はしない。
    static void Perf(GameObject g)
    {
        try
        {
            var statsType = FindType("VRC.SDKBase.Validation.Performance.Stats.AvatarPerformanceStats");
            var perfType = FindType("VRC.SDKBase.Validation.Performance.AvatarPerformance");
            var catType = FindType("VRC.SDKBase.Validation.Performance.AvatarPerformanceCategory");
            if (statsType == null || perfType == null || catType == null) { W("perf-overall", "error type missing"); return; }
            var stats = Activator.CreateInstance(statsType, new object[] { false });
            var calc = perfType.GetMethods(BindingFlags.Public | BindingFlags.Static)
                .FirstOrDefault(m => m.Name == "CalculatePerformanceStats" && m.GetParameters().Length == 4);
            if (calc == null) { W("perf-overall", "error CalculatePerformanceStats missing"); return; }
            calc.Invoke(null, new object[] { g.name, g, stats, false });
            var rate = statsType.GetMethod("GetPerformanceRatingForCategory", new[] { catType });
            if (rate == null) { W("perf-overall", "error GetPerformanceRatingForCategory missing"); return; }
            W("perf-overall", rate.Invoke(stats, new[] { Enum.Parse(catType, "Overall") }));
            foreach (var c in Enum.GetValues(catType))
            {
                var n = c.ToString();
                if (n == "Overall" || n == "None" || n == "AvatarPerformanceCategoryCount") continue;
                object r;
                try { r = rate.Invoke(stats, new[] { c }); } catch (Exception) { continue; }
                var rs = r == null ? "" : r.ToString();
                if (rs == "Medium" || rs == "Poor" || rs == "VeryPoor") W("perf", n + "=" + rs);
            }
            try
            {
                var poly = statsType.GetField("polyCount", BindingFlags.Public | BindingFlags.Instance);
                if (poly != null) W("perf-poly-count", poly.GetValue(stats));
            }
            catch (Exception e) { W("perf-poly-count", "unknown " + Short(e)); }
        }
        catch (Exception e)
        {
            W("perf-overall", "error " + Short(e));
        }
    }

    static EditorWindow PanelWindow()
    {
        var panelType = FindType("VRCSdkControlPanel");
        var f = panelType == null ? null : panelType.GetField("window", BindingFlags.Public | BindingFlags.Static);
        return f == null ? null : f.GetValue(null) as EditorWindow;
    }

    static void Tick()
    {
        var now = EditorApplication.timeSinceStartup;
        try
        {
            // パネルの窓が開くのを最大 180 秒待つ
            var win = PanelWindow();
            if (win == null && now - t0 < 180) return;
            EditorApplication.update -= Tick;
            if (win == null) { W("panel-window", "not open after 180s"); NotReady("panel window not open"); return; }
            W("panel-window", "open title=" + win.titleContent.text + " size=" + (int)win.position.width + "x" + (int)win.position.height);
            Ready();
        }
        catch (Exception e)
        {
            EditorApplication.update -= Tick;
            W("tick-exception phase=0", Short(e));
            NotReady("exception");
        }
    }

    // 合格: Editor を終了しない。対象を選んだまま、Owner が noVNC で SDK パネルからログイン・照合・アップロードする。
    static void Ready()
    {
        bool sel = false;
        try { Selection.activeGameObject = target; sel = target != null && Selection.activeGameObject == target; } catch (Exception) { }
        W("selected-at-ready", sel);
        if (!sel) { NotReady("target not selected at ready"); return; }
        W("logged-in", LoggedIn());
        W("ready", "editor left open for owner (no build, no upload)");
        tw = 0;
        EditorApplication.update += Watch;
    }

    // 引き渡しの後: Builder はログイン後にしか作られないので、作られたら 1 回だけ SDK 公開の SelectAvatar で対象を選ばせ、
    // Builder の選択が対象と同じかを書く。その後に外れたら 1 回書く（情報。対象以外のビルドを止めるのは build guard）。
    static double tw;
    static int builderState; // 0=未確認 1=対象 2=対象以外
    static bool selectRequested;
    static void Watch()
    {
        var now = EditorApplication.timeSinceStartup;
        if (now - tw < 2) return;
        tw = now;
        try
        {
            if (target == null) { EditorApplication.update -= Watch; WP("builder-selected", "False (target lost; stop and tell)"); return; }
            var bt = FindType("VRC.SDK3A.Editor.VRCSdkControlPanelAvatarBuilder");
            var descType = FindType("VRC.SDKBase.VRC_AvatarDescriptor");
            if (bt == null || descType == null) return;
            var inst = bt.GetField("_instance", BindingFlags.NonPublic | BindingFlags.Static);
            if (inst == null || inst.GetValue(null) == null) return; // まだログインしていない（Builder が無い）
            var desc = target.GetComponent(descType);
            if (!selectRequested)
            {
                selectRequested = true;
                var m = bt.GetMethod("SelectAvatar", BindingFlags.Public | BindingFlags.Static, null, new[] { descType }, null);
                if (m == null) { WP("builder-selected", "False (SelectAvatar missing; stop and tell)"); EditorApplication.update -= Watch; return; }
                m.Invoke(null, new object[] { desc });
            }
            var f = bt.GetField("_selectedAvatar", BindingFlags.NonPublic | BindingFlags.Static);
            if (f == null) { WP("builder-selected", "False (selection unreadable; stop and tell)"); EditorApplication.update -= Watch; return; }
            var sel = f.GetValue(null) as Component;
            var ok = desc != null && ReferenceEquals(sel, desc);
            var st = ok ? 1 : 2;
            if (st == builderState) return;
            builderState = st;
            WP("builder-selected", ok ? "True (Builder の選択は対象 1 体)"
                : "False (changed to " + (sel == null ? "none" : sel.gameObject.name) + "; 対象を選び直すか、止めて知らせる)");
        }
        catch (Exception e)
        {
            EditorApplication.update -= Watch;
            WP("builder-selected", "False (" + Short(e) + "; stop and tell)");
        }
    }

    // 不合格: 保存せずに Editor を終了する（違う対象を Owner の前に残さない）。
    static void NotReady(string why)
    {
        W("logged-in", LoggedIn());
        W("not-ready", why);
        EditorApplication.Exit(0);
    }
}

// build guard: SDK がビルドのたびに型から作って呼ぶ（静的な状態を持たないので、ドメインの再読み込みの後も効く）。
// ビルドされるアバターの PipelineManager の blueprintId が upload-guard の接頭辞で始まるときだけ true。
// それ以外・設定が読めない・例外は false（SDK がビルドを中止する）。ビルド・アップロードは始めない。
public class BoxpUploadGuard : VRC.SDKBase.Editor.BuildPipeline.IVRCSDKPreprocessAvatarCallback
{
    const string Config = "Packages/jp.boxp.ops-probe/upload-guard";

    public int callbackOrder { get { return int.MinValue; } }

    static string Read(string key)
    {
        try
        {
            foreach (var line in File.ReadAllLines(Config))
                if (line.StartsWith(key + "=", StringComparison.Ordinal)) return line.Substring(key.Length + 1).Trim();
        }
        catch (Exception) { }
        return null;
    }

    public static string ReadPrefix() { return Read("blueprint"); }

    public bool OnPreprocessAvatar(GameObject avatarGameObject)
    {
        string why;
        try
        {
            var prefix = ReadPrefix();
            var pmType = BoxpUploadPrep.FindType("VRC.Core.PipelineManager");
            if (string.IsNullOrEmpty(prefix)) why = "guard file unreadable";
            else if (avatarGameObject == null) why = "no avatar";
            else if (pmType == null) why = "PipelineManager type missing";
            else
            {
                var pm = avatarGameObject.GetComponent(pmType);
                var f = pmType.GetField("blueprintId", BindingFlags.Public | BindingFlags.Instance);
                var bp = pm == null || f == null ? null : f.GetValue(pm) as string;
                if (bp != null && bp.StartsWith(prefix, StringComparison.Ordinal))
                {
                    Debug.Log("[BoxpUploadGuard] build-guard: pass " + prefix + "…");
                    return true;
                }
                why = "blueprint mismatch (" + (string.IsNullOrEmpty(bp) ? "none" : bp.Substring(0, Math.Min(13, bp.Length))) + ")";
            }
        }
        catch (Exception e) { why = BoxpUploadPrep.Short(e); }
        var line = "build-guard: blocked " + why + " (対象 " + (ReadPrefix() ?? "?") + "… 以外はビルドしない。止めて知らせる)";
        Debug.LogError("[BoxpUploadGuard] " + line);
        var progress = Read("progress");
        if (!string.IsNullOrEmpty(progress)) { try { File.AppendAllText(progress, line + "\n"); } catch (Exception) { } }
        return false;
    }
}
