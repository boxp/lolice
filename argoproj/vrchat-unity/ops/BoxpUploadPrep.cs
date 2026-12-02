// BOXP-920（plan.md 段階 4 の事前確認）: Owner 立ち会いの初回アップロードの前に、現用アバター 1 体を照合し、PC 版の
// パフォーマンスランク・Per-Platform Override の有無・シェーダーコンパイラプラグインの読み込みを記録して、保存せずに必ず終了する。
// ops/upload-prep.sh がコピーの埋め込みパッケージ Packages/jp.boxp.ops-probe/Editor/ に一時的に置き、確認が終わったら消す。
// 仕様: vault Projects/vrchat-avatar-on-lolice/upload-prep-spec.md（BOXP-921 案 B: 読み取りの確認だけ）
//
// - 画面付き（unity open）で、プロジェクト直下に BoxpUploadPrep.request（key=value の行）があり、かつ自分のコマンドライン引数の
//   -logFile が依頼の log= と同じときだけ、起動後に 1 回だけ動く。違う Editor（Owner が開いたもの）では何もしない（依頼も消さず、終了もしない）。
// - SDK パネルを開かない。ビルド・アップロード・ログイン・著作権同意・公開設定や名前の変更は一切しない（それらの API を呼ぶ行を置かない）。
//   シーンは保存しない。SDK は改変しない。SDK の型は名前で探す。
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
    const string PluginName = "libvrc_shader_compiler_plugin.so";

    static string outPath, logPath, scenePath, targetName, blueprintPrefix, pluginPath;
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
                else if (k == "log") logPath = v;
                else if (k == "scene") scenePath = v;
                else if (k == "name") targetName = v;
                else if (k == "blueprint") blueprintPrefix = v;
                else if (k == "plugin") pluginPath = v;
            }
            // 今回 upload-prep.sh が起動した Editor（-logFile が依頼の log=）でなければ何もしない。
            if (string.IsNullOrEmpty(outPath) || string.IsNullOrEmpty(logPath) || !IsOurEditor(logPath)) return;
            File.Delete(Request);
        }
        catch (Exception e)
        {
            Debug.LogError("[BoxpUploadPrep] request: " + Short(e));
            return;
        }
        EditorApplication.delayCall += Run;
    }

    static bool IsOurEditor(string log)
    {
        // unity-cli が "-logFile <path>" を 1 つの引数のまま渡す場合も受ける（シェル側 our_editor_pids と同じ見方）。
        var a = Environment.GetCommandLineArgs();
        for (int i = 0; i < a.Length; i++)
        {
            if (i + 1 < a.Length && string.Equals(a[i], "-logFile", StringComparison.OrdinalIgnoreCase) && a[i + 1] == log) return true;
            if (a[i] == "-logFile " + log) return true;
        }
        return false;
    }

    static void W(string key, object value)
    {
        var line = key + ": " + value;
        Debug.Log("[BoxpUploadPrep] " + line);
        try { File.AppendAllText(outPath, line + "\n"); } catch (Exception) { }
    }

    static string Short(Exception e)
    {
        if (e == null) return "null";
        while ((e is TargetInvocationException || e is AggregateException) && e.InnerException != null) e = e.InnerException;
        var msg = (e.Message ?? "").Replace("\n", " ").Replace("\r", " ");
        if (msg.Length > 300) msg = msg.Substring(0, 300);
        return e.GetType().FullName + ": " + msg;
    }

    static Type FindType(string fullName)
    {
        foreach (var asm in AppDomain.CurrentDomain.GetAssemblies())
        {
            Type t = null;
            try { t = asm.GetType(fullName, false); } catch (Exception) { }
            if (t != null) return t;
        }
        return null;
    }

    // 読むだけ（ログイン状態を変えない。SDK パネルを開かないので、保存済みセッションの再開も起こさない）。
    static object LoggedIn()
    {
        var t = FindType("VRC.Core.APIUser");
        var p = t == null ? null : t.GetProperty("IsLoggedIn", BindingFlags.Public | BindingFlags.Static);
        if (p == null) return "unknown";
        try { return p.GetValue(null); } catch (Exception e) { return "error " + Short(e); }
    }

    [DllImport("libdl.so.2")] static extern IntPtr dlopen(string file, int mode);
    [DllImport("libdl.so.2")] static extern IntPtr dlerror();

    static bool MapsHasPlugin()
    {
        try { return File.ReadAllText("/proc/self/maps").Contains(PluginName); } catch (Exception) { return false; }
    }

    // シェーダーコンパイラプラグインがこの Editor のプロセスで読み込めるかだけを確かめる（RTLD_NOW で依存も解決させる）。
    // プラグインの関数は呼ばない。読み込む前に Unity 自身が載せていたかは記録だけ。
    static void PluginSelfCheck()
    {
        W("shader-plugin-preloaded", MapsHasPlugin());
        string dl = "failed", err = "";
        try
        {
            if (string.IsNullOrEmpty(pluginPath) || !File.Exists(pluginPath)) err = "plugin path missing";
            else if (dlopen(pluginPath, 2) != IntPtr.Zero) dl = "ok";
            else { var p = dlerror(); err = p == IntPtr.Zero ? "dlopen null" : Marshal.PtrToStringAnsi(p); }
        }
        catch (Exception e) { err = Short(e); }
        W("shader-plugin-self", "dlopen=" + dl + " mapped=" + MapsHasPlugin() + (err.Length > 0 ? " err=" + err.Replace("\n", " ") : ""));
    }

    static int MissingScripts(GameObject root)
    {
        int n = 0;
        foreach (var t in root.GetComponentsInChildren<Transform>(true))
            n += GameObjectUtility.GetMonoBehavioursWithMissingScriptCount(t.gameObject);
        return n;
    }

    static void Run()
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
            if (target != null)
            {
                Perf(target);
                PlatformOverrides(target);
            }
            PluginSelfCheck();
        }
        catch (Exception e)
        {
            W("scene-exception", Short(e));
        }
        // 合否に関係なく、保存せずに必ず終了する（Editor を Owner の前に残さない）。
        W("done", DateTime.UtcNow.ToString("o"));
        EditorApplication.Exit(0);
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

    // SDK 公開の PerPlatformOverrides.GetPlatformOverrides（読むだけ）。null か空なら none。1 件でもあれば present（合否で止める）。
    static void PlatformOverrides(GameObject g)
    {
        try
        {
            var t = FindType("VRC.SDK3A.Editor.PerPlatformOverrides");
            var m = t == null ? null : t.GetMethod("GetPlatformOverrides", BindingFlags.Public | BindingFlags.Static, null, new[] { typeof(GameObject) }, null);
            if (m == null) { W("platform-overrides", "unknown GetPlatformOverrides missing"); return; }
            var list = m.Invoke(null, new object[] { g }) as System.Collections.IList;
            if (list == null || list.Count == 0) { W("platform-overrides", "none"); return; }
            var parts = new System.Collections.Generic.List<string>();
            foreach (var o in list)
            {
                var ot = o.GetType();
                var av = ot.GetField("avatar") == null ? null : ot.GetField("avatar").GetValue(o) as Component;
                var pf = ot.GetField("platform") == null ? null : ot.GetField("platform").GetValue(o);
                parts.Add((pf == null ? "?" : pf.ToString()) + "=" + (av == null ? "none" : av.gameObject.name));
            }
            W("platform-overrides", "present count=" + list.Count + " " + string.Join(" ", parts));
        }
        catch (Exception e) { W("platform-overrides", "unknown " + Short(e)); }
    }
}
