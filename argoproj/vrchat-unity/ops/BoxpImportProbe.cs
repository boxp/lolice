// BOXP-884 段階 2: 実プロジェクトの初回取り込みを確かめる Editor スクリプト。ops/project-import.sh が、コピーの
// 埋め込みパッケージ Packages/jp.boxp.ops-probe/Editor/ に一時的に置き、確認が終わったら消す。
//
// - Batch(): batch mode（unity run）。コンパイル結果、SDK の型、シェーダーコンパイラプラグインの設定、代表アバター
//   prefab（一覧ファイル -boxpPrefabList の各行）を開けるか・アバター記述子・missing script の数を書く。
// - 画面付き（unity open）: プロジェクト直下に BoxpImportProbeGui.request（key=value の行）があると、起動後に 1 回だけ
//   動く（依頼ファイルはすぐ消す）。未保存の空シーンに代表 prefab を 1 体置き、SDK パネルを開いて窓が出るか・未ログインかを
//   書き、hold 秒待ってから Editor を閉じる（シーンは保存しない）。
// - Build / BuildAndUpload は呼ばない（段階 3 はしない）。ログイン・アップロード・著作権同意の操作もしない。
// - SDK は改変しない。SDK の型は名前で探す（SDK の版にこのファイルのコンパイルが左右されないように）。
using System;
using System.IO;
using System.Linq;
using System.Reflection;
using UnityEditor;
using UnityEditor.SceneManagement;
using UnityEngine;

[InitializeOnLoad]
public static class BoxpImportProbe
{
    const string GuiRequest = "BoxpImportProbeGui.request";

    static string outPath = "boxp-import-probe.txt";
    static string guiPrefab;
    static int holdSeconds = 600;
    static int phase;
    static double t0;

    static BoxpImportProbe()
    {
        if (Application.isBatchMode || !File.Exists(GuiRequest)) return;
        try
        {
            foreach (var line in File.ReadAllLines(GuiRequest))
            {
                var i = line.IndexOf('=');
                if (i <= 0) continue;
                var k = line.Substring(0, i).Trim();
                var v = line.Substring(i + 1).Trim();
                if (k == "out") outPath = v;
                else if (k == "prefab") guiPrefab = v;
                else if (k == "hold")
                {
                    int h;
                    if (int.TryParse(v, out h)) holdSeconds = Math.Max(0, Math.Min(h, 3600));
                }
            }
            File.Delete(GuiRequest);
        }
        catch (Exception e)
        {
            Debug.LogError("[BoxpImportProbe] request: " + Short(e));
            return;
        }
        EditorApplication.delayCall += Gui;
    }

    static void W(string key, object value)
    {
        var line = key + ": " + value;
        Debug.Log("[BoxpImportProbe] " + line);
        try { File.AppendAllText(outPath, line + "\n"); } catch (Exception) { }
    }

    static string Arg(string name)
    {
        var a = Environment.GetCommandLineArgs();
        for (int i = 0; i < a.Length - 1; i++)
        {
            if (a[i] == name) return a[i + 1];
        }
        return null;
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

    static object LoggedIn()
    {
        var t = FindType("VRC.Core.APIUser");
        var p = t == null ? null : t.GetProperty("IsLoggedIn", BindingFlags.Public | BindingFlags.Static);
        if (p == null) return "unknown";
        try { return p.GetValue(null); } catch (Exception e) { return "error " + Short(e); }
    }

    static void Common(string mode)
    {
        W("mode", mode);
        W("unity", Application.unityVersion + " platform=" + Application.platform + " batchmode=" + Application.isBatchMode);
        W("active-build-target", EditorUserBuildSettings.activeBuildTarget);
        W("compile-failed", EditorUtility.scriptCompilationFailed);
        var vrc = AppDomain.CurrentDomain.GetAssemblies().Select(a => a.GetName().Name)
            .Where(n => n.StartsWith("VRC", StringComparison.Ordinal)).OrderBy(n => n).ToArray();
        W("vrc-assemblies", vrc.Length);
        foreach (var n in new[]
                 {
                     "VRCSdkControlPanel", "VRC.SDK3A.Editor.IVRCSdkAvatarBuilderApi",
                     "VRC.SDK3.Avatars.Components.VRCAvatarDescriptor", "VRC.SDKBase.VRC_AvatarDescriptor",
                     "VRC.Core.PipelineManager", "VRC.Core.APIUser"
                 })
        {
            W("type " + n, FindType(n) != null ? "found" : "MISSING");
        }
        W("logged-in", LoggedIn());
        foreach (var imp in PluginImporter.GetAllImporters()
                     .Where(p => p.assetPath.IndexOf("vrc_shader_compiler_plugin", StringComparison.Ordinal) >= 0)
                     .OrderBy(p => p.assetPath))
        {
            W("plugin " + imp.assetPath.Replace("Packages/com.vrchat.base/Editor/VRCSDK/ShaderCompilerPlugin/Plugins/", ""),
                "editor=" + imp.GetCompatibleWithEditor() + " os=" + imp.GetEditorData("OS") + " cpu=" +
                imp.GetEditorData("CPU") + " exists=" + File.Exists(imp.assetPath));
        }
    }

    static int MissingScripts(GameObject root)
    {
        int n = 0;
        foreach (var t in root.GetComponentsInChildren<Transform>(true))
        {
            n += GameObjectUtility.GetMonoBehavioursWithMissingScriptCount(t.gameObject);
        }
        return n;
    }

    static void Prefabs(string listPath)
    {
        var descType = FindType("VRC.SDKBase.VRC_AvatarDescriptor");
        var lines = File.Exists(listPath) ? File.ReadAllLines(listPath).Where(l => l.Trim().Length > 0).ToArray() : new string[0];
        W("prefab-count", lines.Length);
        for (int i = 0; i < lines.Length; i++)
        {
            var path = lines[i].Trim();
            var name = Path.GetFileNameWithoutExtension(path);
            if (name.Length > 40) name = name.Substring(0, 40);
            GameObject root = null;
            try
            {
                root = PrefabUtility.LoadPrefabContents(path);
                var d = descType == null ? null : root.GetComponentInChildren(descType, true);
                W("prefab " + (i + 1), "opened=True descriptor=" + (d != null ? d.GetType().Name : "none") +
                    " missing-scripts=" + MissingScripts(root) + " name=" + name);
            }
            catch (Exception e)
            {
                W("prefab " + (i + 1), "opened=False name=" + name);
                W("prefab-exception " + (i + 1), Short(e));
            }
            finally
            {
                if (root != null) PrefabUtility.UnloadPrefabContents(root);
            }
        }
    }

    // unity run（batch mode）から呼ぶ。
    public static void Batch()
    {
        outPath = Arg("-boxpProbeOut") ?? outPath;
        int code = 0;
        try
        {
            Common("batch");
            Prefabs(Arg("-boxpPrefabList") ?? "");
        }
        catch (Exception e)
        {
            W("exception", Short(e));
            code = 1;
        }
        W("done", DateTime.UtcNow.ToString("o"));
        EditorApplication.Exit(code);
    }

    static void Gui()
    {
        try
        {
            Common("gui");
            EditorSceneManager.NewScene(NewSceneSetup.DefaultGameObjects, NewSceneMode.Single);
            var prefab = string.IsNullOrEmpty(guiPrefab) ? null : AssetDatabase.LoadAssetAtPath<GameObject>(guiPrefab);
            if (prefab != null)
            {
                var go = (GameObject)PrefabUtility.InstantiatePrefab(prefab);
                W("gui-avatar", "placed name=" + (go.name.Length > 40 ? go.name.Substring(0, 40) : go.name) + " (未保存のシーン)");
            }
            else
            {
                W("gui-avatar", "not placed");
            }
        }
        catch (Exception e)
        {
            W("exception", Short(e));
        }
        bool menu = false;
        try
        {
            menu = EditorApplication.ExecuteMenuItem("VRChat SDK/Show Control Panel");
        }
        catch (Exception e)
        {
            W("menu-exception", Short(e));
        }
        W("menu-show-control-panel", menu);
        phase = 0;
        t0 = EditorApplication.timeSinceStartup;
        EditorApplication.update += Tick;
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
            if (phase == 0)
            {
                var win = PanelWindow();
                if (win == null && now - t0 < 180) return;
                W("panel-window", win != null
                    ? "open title=" + win.titleContent.text + " size=" + (int)win.position.width + "x" + (int)win.position.height
                    : "not open after 180s");
                phase = 1;
                t0 = now;
                return;
            }
            if (phase == 1)
            {
                if (now - t0 < 20) return;
                W("logged-in", LoggedIn());
                phase = 2;
                t0 = now;
                return;
            }
            if (now - t0 < holdSeconds) return;
            W("logged-in", LoggedIn());
            W("done", DateTime.UtcNow.ToString("o"));
            EditorApplication.update -= Tick;
            EditorApplication.Exit(0);
        }
        catch (Exception e)
        {
            W("tick-exception phase=" + phase, Short(e));
            phase = 2;
            t0 = now;
        }
    }
}
