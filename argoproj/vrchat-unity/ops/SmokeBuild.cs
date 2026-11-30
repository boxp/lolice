// BOXP-865 段階 1.5: 公開サンプル（VRChat SDK 同梱の Robot Avatar）だけの空プロジェクトで、
// SDK コントロールパネルを開き、公式 Builder API の Build（ビルドだけ）を 1 回呼ぶ。
// - アップロード API（BuildAndUpload）は呼ばない。SDK は改変しない。
// - 結果は環境変数 BOXP_SMOKE_RESULT のパスへ JSON で書き、Editor を終了する。
// - 購入素材は含まない（lolice argoproj/vrchat-unity/ops/ に写しがある）。
using System;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Threading.Tasks;
using UnityEditor;
using UnityEditor.SceneManagement;
using UnityEngine;
using VRC.SDK3.Avatars.Components;
using VRC.SDK3A.Editor;

namespace Boxp.VrchatUnity
{
    public static class SmokeBuild
    {
        const string ScenePath =
            "Packages/com.vrchat.avatars/Samples/Dynamics/Robot Avatar/Avatar Dynamics Robot Avatar PC.unity";

        static string _resultPath;
        static DateTime _started;
        static double _deadline;
        static double _nextPanelTry;
        static bool _building;

        // Unity の -executeMethod から呼ぶ。Editor の更新ループで少しずつ進める。
        public static void Run()
        {
            _resultPath = Environment.GetEnvironmentVariable("BOXP_SMOKE_RESULT") ?? "/tmp/boxp-smoke-result.json";
            _started = DateTime.UtcNow;
            var timeoutSec = 3600;
            int.TryParse(Environment.GetEnvironmentVariable("BOXP_SMOKE_TIMEOUT_SEC"), out timeoutSec);
            if (timeoutSec <= 0) timeoutSec = 3600;
            _deadline = EditorApplication.timeSinceStartup + timeoutSec;
            Log($"start target={EditorUserBuildSettings.activeBuildTarget} scene={ScenePath}");

            if (EditorUserBuildSettings.activeBuildTarget != BuildTarget.StandaloneWindows64)
            {
                Finish(false, "active build target is not StandaloneWindows64", null);
                return;
            }

            EditorSceneManager.OpenScene(ScenePath, OpenSceneMode.Single);
            EditorApplication.ExecuteMenuItem("VRChat SDK/Show Control Panel");
            _nextPanelTry = EditorApplication.timeSinceStartup + 10;
            EditorApplication.update += Tick;
        }

        static void Tick()
        {
            if (EditorApplication.timeSinceStartup > _deadline)
            {
                Finish(false, "timeout", null);
                return;
            }
            if (_building || EditorApplication.isCompiling || EditorApplication.isUpdating) return;
            if (EditorApplication.timeSinceStartup < _nextPanelTry) return;

            if (!VRCSdkControlPanel.TryGetBuilder<IVRCSdkAvatarBuilderApi>(out var builder))
            {
                Log("SDK panel builder is not ready yet; retrying");
                EditorApplication.ExecuteMenuItem("VRChat SDK/Show Control Panel");
                _nextPanelTry = EditorApplication.timeSinceStartup + 15;
                return;
            }

            var avatar = UnityEngine.Object.FindObjectsOfType<VRCAvatarDescriptor>()
                .Select(d => d.gameObject)
                .FirstOrDefault(go => go.activeInHierarchy);
            if (avatar == null)
            {
                Finish(false, "no active VRCAvatarDescriptor in the sample scene", null);
                return;
            }

            _building = true;
            Log($"build start avatar={avatar.name}");
            _ = BuildAsync(builder, avatar);
        }

        static async Task BuildAsync(IVRCSdkAvatarBuilderApi builder, GameObject avatar)
        {
            try
            {
                var bundlePath = await builder.Build(avatar);
                Finish(!string.IsNullOrEmpty(bundlePath), string.IsNullOrEmpty(bundlePath) ? "empty bundle path" : "ok", bundlePath);
            }
            catch (Exception e)
            {
                Finish(false, e.GetType().Name + ": " + e.Message, null);
            }
        }

        static void Finish(bool ok, string message, string bundlePath)
        {
            EditorApplication.update -= Tick;
            long size = -1;
            string sha256 = null;
            if (!string.IsNullOrEmpty(bundlePath) && File.Exists(bundlePath))
            {
                size = new FileInfo(bundlePath).Length;
                using (var s = File.OpenRead(bundlePath))
                using (var h = SHA256.Create())
                {
                    sha256 = BitConverter.ToString(h.ComputeHash(s)).Replace("-", "").ToLowerInvariant();
                }
            }

            bool loggedIn = false;
            try { loggedIn = VRC.Core.APIUser.IsLoggedIn; } catch (Exception) { }

            var json = "{"
                + $"\"ok\":{(ok ? "true" : "false")},"
                + $"\"message\":{Quote(message)},"
                + $"\"bundlePath\":{Quote(bundlePath)},"
                + $"\"bundleBytes\":{size},"
                + $"\"bundleSha256\":{Quote(sha256)},"
                + $"\"vrchatLoggedIn\":{(loggedIn ? "true" : "false")},"
                + $"\"buildTarget\":{Quote(EditorUserBuildSettings.activeBuildTarget.ToString())},"
                + $"\"unityVersion\":{Quote(Application.unityVersion)},"
                + $"\"elapsedSec\":{(int)(DateTime.UtcNow - _started).TotalSeconds}"
                + "}";
            Directory.CreateDirectory(Path.GetDirectoryName(_resultPath));
            File.WriteAllText(_resultPath, json + "\n");
            Log("result " + json);
            EditorApplication.Exit(ok ? 0 : 1);
        }

        static string Quote(string s)
        {
            if (s == null) return "null";
            return "\"" + s.Replace("\\", "\\\\").Replace("\"", "\\\"").Replace("\n", " ") + "\"";
        }

        static void Log(string m) => Debug.Log("[boxp-smoke] " + m);
    }
}
