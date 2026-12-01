// BOXP-884: VRChat SDK の前提をログイン無しで確かめる Editor スクリプト（ops/sdk-probe.sh が、公開サンプルだけの
// 確認用プロジェクトの Assets/Editor/ に置く）。購入素材のプロジェクトには置かない。
//
// - Batch(): batch mode（unity run）。SDK の型が読み込めたか（= スクリプトのコンパイルが通ったか）、
//   シェーダーコンパイラプラグインの設定、公開サンプルのアバター（Robot Avatar PC）のシーンが開けるかを書く。
// - Gui(): 画面付き（unity open）。プロジェクト直下に BoxpSdkProbeGui.request（key=value の行）があると、
//   起動後に [InitializeOnLoad] から 1 回だけ呼ばれる（依頼ファイルはすぐ消す）。SDK パネルを開き、ログインしていない状態でパネルが出るか、
//   公開 API の TryGetBuilder<IVRCSdkAvatarBuilderApi> と Build(GameObject)（ビルドだけ。アップロードはしない）が
//   通るかを書き、画面確認のためにしばらく待ってから Editor を閉じる。
// - SDK は改変しない。SDK の型は名前で探して呼ぶ（このファイルが SDK の版に依存してコンパイルできなくなるのを避ける）。
// - ログイン・アップロード・著作権同意の操作は一切しない（BuildAndUpload は呼ばない）。
using System;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Threading.Tasks;
using UnityEditor;
using UnityEditor.SceneManagement;
using UnityEngine;

[InitializeOnLoad]
public static class BoxpSdkProbe
{
    const string GuiRequest = "BoxpSdkProbeGui.request";

    static BoxpSdkProbe()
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
                else if (k == "artifacts") artifactDir = v;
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
            Debug.LogError("[BoxpSdkProbe] request: " + Short(e));
            return;
        }
        fromRequest = true;
        EditorApplication.delayCall += Gui;
    }

    static bool fromRequest;

    const string SampleScene =
        "Packages/com.vrchat.avatars/Samples/Dynamics/Robot Avatar/Avatar Dynamics Robot Avatar PC.unity";

    static string outPath = "boxp-sdk-probe.txt";
    static string artifactDir;
    static int holdSeconds = 600;

    static int phase;
    static double t0;
    static double buildStart;
    static Task buildTask;
    static GameObject target;

    static void W(string key, object value)
    {
        var line = key + ": " + value;
        Debug.Log("[BoxpSdkProbe] " + line);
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

    static void ReadArgs()
    {
        outPath = Arg("-boxpProbeOut") ?? outPath;
        artifactDir = Arg("-boxpProbeArtifacts");
        int h;
        if (int.TryParse(Arg("-boxpProbeHold") ?? "", out h)) holdSeconds = Math.Max(0, Math.Min(h, 3600));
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

        // ここまで来た = このプロジェクトのスクリプト（SDK を含む）のコンパイルが通った。
        var vrc = AppDomain.CurrentDomain.GetAssemblies().Select(a => a.GetName().Name)
            .Where(n => n.StartsWith("VRC", StringComparison.Ordinal)).OrderBy(n => n).ToArray();
        W("vrc-assemblies", vrc.Length + " " + string.Join(",", vrc.Take(40)));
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

        // シェーダーコンパイラプラグイン（Linux 用 .so を含む）の import 設定。
        foreach (var imp in PluginImporter.GetAllImporters()
                     .Where(p => p.assetPath.IndexOf("vrc_shader_compiler_plugin", StringComparison.Ordinal) >= 0)
                     .OrderBy(p => p.assetPath))
        {
            W("plugin " + imp.assetPath.Replace("Packages/com.vrchat.base/Editor/VRCSDK/ShaderCompilerPlugin/Plugins/", ""),
                "editor=" + imp.GetCompatibleWithEditor() + " os=" + imp.GetEditorData("OS") + " cpu=" +
                imp.GetEditorData("CPU") + " exists=" + File.Exists(imp.assetPath));
        }

        // 公開サンプルのアバター（SDK 同梱の Robot Avatar）のシーンを開き、アバターを探す。
        if (!File.Exists(SampleScene))
        {
            W("sample-scene", "MISSING " + SampleScene);
            return;
        }
        var scene = EditorSceneManager.OpenScene(SampleScene, OpenSceneMode.Single);
        W("sample-scene", "opened=" + scene.IsValid() + " roots=" + scene.rootCount);
        var descType = FindType("VRC.SDKBase.VRC_AvatarDescriptor");
        var pmType = FindType("VRC.Core.PipelineManager");
        if (descType == null)
        {
            W("sample-avatar", "descriptor type missing");
            return;
        }
        var descs = UnityEngine.Object.FindObjectsOfType(descType);
        foreach (var d in descs)
        {
            var go = ((Component)d).gameObject;
            W("sample-avatar " + go.name,
                "descriptor=" + d.GetType().Name + " pipeline-manager=" +
                (pmType != null && go.GetComponent(pmType) != null) + " active=" + go.activeInHierarchy);
            if (target == null && go.activeInHierarchy) target = go;
        }
        if (descs.Length == 0) W("sample-avatar", "none found");
    }

    // unity run（batch mode）から呼ぶ。
    public static void Batch()
    {
        ReadArgs();
        int code = 0;
        try
        {
            Common("batch");
        }
        catch (Exception e)
        {
            W("exception", Short(e));
            code = 1;
        }
        W("done", DateTime.UtcNow.ToString("o"));
        EditorApplication.Exit(code);
    }

    // unity open（画面付き）から呼ぶ。
    public static void Gui()
    {
        if (!fromRequest) ReadArgs();
        try
        {
            Common("gui");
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
            switch (phase)
            {
                case 0: // パネルの窓が開くのを最大 180 秒待つ（RemoteConfig の取得を含む）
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
                case 1: // 20 秒描画を待ってから、公開 API でビルドだけを試す
                {
                    if (now - t0 < 20) return;
                    W("logged-in", LoggedIn());
                    StartBuild();
                    phase = 2;
                    t0 = now;
                    return;
                }
                case 2: // ビルドの完了を最大 1800 秒待つ
                {
                    if (buildTask == null)
                    {
                        phase = 3;
                        t0 = now;
                        return;
                    }
                    if (!buildTask.IsCompleted)
                    {
                        if (now - t0 < 1800) return;
                        W("build", "timeout after 1800s");
                    }
                    else if (buildTask.IsFaulted || buildTask.IsCanceled)
                    {
                        W("build", "failed " + Short(buildTask.Exception));
                    }
                    else
                    {
                        var path = buildTask.GetType().GetProperty("Result").GetValue(buildTask) as string;
                        W("build", "ok");
                        ReportArtifact(path);
                    }
                    W("build-seconds", (int)(now - buildStart));
                    W("logged-in", LoggedIn()); // ビルド後も未ログインのままか（sdk-probe.sh が判定する）
                    phase = 3;
                    t0 = now;
                    return;
                }
                case 3: // 画面確認のために待ってから Editor を閉じる
                {
                    if (now - t0 < holdSeconds) return;
                    W("done", DateTime.UtcNow.ToString("o"));
                    EditorApplication.update -= Tick;
                    EditorApplication.Exit(0);
                    return;
                }
            }
        }
        catch (Exception e)
        {
            W("tick-exception phase=" + phase, Short(e));
            phase = 3;
            t0 = now;
        }
    }

    static void StartBuild()
    {
        var apiType = FindType("VRC.SDK3A.Editor.IVRCSdkAvatarBuilderApi");
        var panelType = FindType("VRCSdkControlPanel");
        if (apiType == null || panelType == null)
        {
            W("try-get-builder", "type missing");
            return;
        }
        var m = panelType.GetMethod("TryGetBuilder", BindingFlags.Public | BindingFlags.Static);
        if (m == null)
        {
            W("try-get-builder", "method missing");
            return;
        }
        var args = new object[] { null };
        var ok = (bool)m.MakeGenericMethod(apiType).Invoke(null, args);
        W("try-get-builder", ok);
        if (!ok || args[0] == null) return;
        if (target == null)
        {
            W("build", "skipped (no sample avatar)");
            return;
        }
        var build = apiType.GetMethod("Build", new[] { typeof(GameObject) });
        if (build == null)
        {
            W("build", "Build(GameObject) missing");
            return;
        }
        W("build-target-avatar", target.name);
        buildStart = EditorApplication.timeSinceStartup;
        try
        {
            buildTask = (Task)build.Invoke(args[0], new object[] { target });
        }
        catch (Exception e)
        {
            W("build", "failed to start " + Short(e));
        }
    }

    static void ReportArtifact(string path)
    {
        if (string.IsNullOrEmpty(path) || !File.Exists(path))
        {
            W("build-artifact", "missing path=" + (path ?? "null"));
            return;
        }
        var fi = new FileInfo(path);
        W("build-artifact", Path.GetFileName(path) + " " + fi.Length + " bytes");
        if (string.IsNullOrEmpty(artifactDir)) return;
        try
        {
            Directory.CreateDirectory(artifactDir);
            File.Copy(path, Path.Combine(artifactDir, Path.GetFileName(path)), true);
            W("build-artifact-copied", "yes");
        }
        catch (Exception e)
        {
            W("build-artifact-copied", "no " + Short(e));
        }
    }
}
