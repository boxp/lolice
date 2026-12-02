// BOXP-915（plan.md 段階 3）: 現用アバター 1 体を VRChat SDK 公式の公開 API Build(GameObject) で Windows 向けにビルドする
// Editor スクリプト。ops/avatar-build.sh がコピーの埋め込みパッケージ Packages/jp.boxp.ops-probe/Editor/ に一時的に置き、
// 終わったら消す。仕様: vault Projects/vrchat-avatar-on-lolice/avatar-build-spec.md
//
// - 画面付き（unity open）で、プロジェクト直下に BoxpAvatarBuild.request（key=value の行）があると起動後に 1 回だけ動く
//   （依頼ファイルはすぐ消す）。指定シーンを開き、名前が完全一致する GameObject がちょうど 1 つで、記述子・PipelineManager・
//   blueprintId の接頭辞が合い、Build 直前に SDK が未ログイン（APIUser.IsLoggedIn が false）と確認できたときだけ、
//   SDK パネルを開いて TryGetBuilder → Build(target) を呼ぶ。ログイン済み・不明ならビルドしない（未ログインのビルドに限る）。
//   SDK がログインを求めたら回避せず login-required を書き、Editor を終了せずに残す（Owner が noVNC でログインする直前の状態）。
// - ビルドだけ。アップロード・ログイン・著作権同意の操作は一切しない。シーンは保存しない（終了時も保存しない）。
// - SDK は改変しない。SDK の型は名前で探す。
using System;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Threading.Tasks;
using UnityEditor;
using UnityEditor.SceneManagement;
using UnityEngine;

[InitializeOnLoad]
public static class BoxpAvatarBuild
{
    const string Request = "BoxpAvatarBuild.request";

    static string outPath = "boxp-avatar-build.txt";
    static string scenePath, targetName, blueprintPrefix, artifactDir;
    static int holdSeconds = 300;
    static int phase;
    static double t0, buildStart;
    static GameObject target;
    static Task buildTask;
    static bool holdOnStart;

    static BoxpAvatarBuild()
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
                else if (k == "scene") scenePath = v;
                else if (k == "name") targetName = v;
                else if (k == "blueprint") blueprintPrefix = v;
                else if (k == "artifacts") artifactDir = v;
                else if (k == "hold")
                {
                    int h;
                    if (int.TryParse(v, out h)) holdSeconds = Math.Max(0, Math.Min(h, 3600));
                }
            }
            File.Delete(Request);
        }
        catch (Exception e)
        {
            Debug.LogError("[BoxpAvatarBuild] request: " + Short(e));
            return;
        }
        EditorApplication.delayCall += Start;
    }

    static void W(string key, object value)
    {
        var line = key + ": " + value;
        Debug.Log("[BoxpAvatarBuild] " + line);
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

    static object LoggedIn()
    {
        var t = FindType("VRC.Core.APIUser");
        var p = t == null ? null : t.GetProperty("IsLoggedIn", BindingFlags.Public | BindingFlags.Static);
        if (p == null) return "unknown";
        try { return p.GetValue(null); } catch (Exception e) { return "error " + Short(e); }
    }

    // 依頼は未ログインでのビルドに限る。SDK の IsLoggedIn が bool の false と読めたときだけ未ログインとみなす
    // （True・unknown・error は「未ログインと確認できない」としてビルドしない）。
    static bool NotLoggedIn(out object state)
    {
        state = LoggedIn();
        return state is bool && !(bool)state;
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
        bool menu = false;
        try { menu = EditorApplication.ExecuteMenuItem("VRChat SDK/Show Control Panel"); }
        catch (Exception e) { W("menu-exception", Short(e)); }
        W("menu-show-control-panel", menu);
        phase = 0;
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
                case 0: // パネルの窓が開くのを最大 180 秒待つ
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
                    if (holdOnStart) { HoldEditorForOwner(now); return; }
                    phase = 2;
                    t0 = now;
                    return;
                }
                case 2: // ビルドの完了を最大 3600 秒待つ
                {
                    if (buildTask == null) { phase = 3; t0 = now; return; }
                    if (!buildTask.IsCompleted)
                    {
                        if (now - t0 < 3600) return;
                        W("build", "timeout after 3600s");
                    }
                    else if (buildTask.IsFaulted || buildTask.IsCanceled)
                    {
                        var msg = Short(buildTask.Exception);
                        W("build", "failed " + msg);
                        if (LoginWording(msg)) { HoldEditorForOwner(now); return; }
                    }
                    else
                    {
                        var path = buildTask.GetType().GetProperty("Result").GetValue(buildTask) as string;
                        W("build", "ok");
                        ReportArtifact(path);
                    }
                    W("build-seconds", (int)(now - buildStart));
                    W("logged-in", LoggedIn());
                    phase = 3;
                    t0 = now;
                    return;
                }
                case 3: // 画面確認のために待ってから、保存せずに Editor を閉じる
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
            if (phase <= 2 && LoginWording(Short(e))) { W("build", "failed " + Short(e)); HoldEditorForOwner(now); return; }
            phase = 3;
            t0 = now;
        }
    }

    // avatar-build.sh の judge_result と同じ判定（login / logged in / sign in / authenticat、大小無視）。
    static bool LoginWording(string msg)
    {
        return System.Text.RegularExpressions.Regex.IsMatch(msg ?? "", "log(ged)? ?in|sign ?in|authenticat",
            System.Text.RegularExpressions.RegexOptions.IgnoreCase);
    }

    // SDK がビルドにログインを求めたときは回避しない。Editor を終了せず（hold も打ち切りもしない）、
    // SDK パネルを開いたまま Owner が noVNC でログインする直前の状態で止める。
    static void HoldEditorForOwner(double now)
    {
        W("build-seconds", (int)(now - buildStart));
        W("logged-in", LoggedIn());
        EditorApplication.update -= Tick;
        try { EditorApplication.ExecuteMenuItem("VRChat SDK/Show Control Panel"); } catch (Exception) { }
        W("login-required", "editor left open for owner login");
    }

    static void StartBuild()
    {
        var apiType = FindType("VRC.SDK3A.Editor.IVRCSdkAvatarBuilderApi");
        var panelType = FindType("VRCSdkControlPanel");
        if (apiType == null || panelType == null) { W("try-get-builder", "type missing"); return; }
        var m = panelType.GetMethod("TryGetBuilder", BindingFlags.Public | BindingFlags.Static);
        if (m == null) { W("try-get-builder", "method missing"); return; }
        var args = new object[] { null };
        var ok = (bool)m.MakeGenericMethod(apiType).Invoke(null, args);
        W("try-get-builder", ok);
        if (!ok || args[0] == null) return;
        if (target == null) { W("build", "skipped (target not confirmed)"); return; }
        var build = apiType.GetMethod("Build", new[] { typeof(GameObject) });
        if (build == null) { W("build", "Build(GameObject) missing"); return; }
        // Build を呼ぶ直前に未ログインを確かめる。ログイン済み（または不明）なら Build を呼ばずに終える。
        object state;
        if (!NotLoggedIn(out state))
        {
            W("build", "skipped (not a confirmed no-login state: logged-in=" + state + ")");
            return;
        }
        buildStart = EditorApplication.timeSinceStartup;
        W("build-start", DateTime.UtcNow.ToString("o"));
        try
        {
            buildTask = (Task)build.Invoke(args[0], new object[] { target });
        }
        catch (Exception e)
        {
            var msg = Short(e);
            W("build", "failed to start " + msg);
            if (LoginWording(msg)) holdOnStart = true;
        }
    }

    static string Rel(string path)
    {
        var proj = Path.GetDirectoryName(Application.dataPath) ?? "";
        var home = Environment.GetEnvironmentVariable("HOME") ?? "";
        if (proj.Length > 0 && path.StartsWith(proj + "/", StringComparison.Ordinal)) return "<project>/" + path.Substring(proj.Length + 1);
        if (home.Length > 0 && path.StartsWith(home + "/", StringComparison.Ordinal)) return "~/" + path.Substring(home.Length + 1);
        return path;
    }

    static void ReportArtifact(string path)
    {
        if (string.IsNullOrEmpty(path) || !File.Exists(path))
        {
            W("build-artifact", "missing path=" + (path == null ? "null" : Rel(path)));
            return;
        }
        var fi = new FileInfo(path);
        W("build-artifact", Rel(path) + " " + fi.Length + " bytes");
        if (string.IsNullOrEmpty(artifactDir)) { W("build-artifact-copied", "no (no dir)"); return; }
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
