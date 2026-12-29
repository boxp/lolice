// 何体かを続けて更新する道具の、通しの試験の代役と場面（BOXP-1493）。期待値は vault の Projects/hitohako-3d/vrchat-update-spec.md の8節から決めた。流し方は hitohako-line-test.sh
// 1本の流れの上で、仮の時計を進めながら動かす。本人の役（World.Owner）は、案内が「この体の番です」と出し、押す所が押せる時だけ、決めた1手をする。
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Net; using System.Security.Cryptography; using System.Text; using System.Threading; using System.Threading.Tasks;
using UnityEditor; using UnityEditor.SceneManagement; using UnityEngine; using UnityEngine.UIElements; using VRC.Core; using VRC.SDK3A.Editor; using VRC.SDK3A.Editor.Elements; using VRC.SDK3.Avatars.Components; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api; using VRC.SDKBase.Editor.Elements;

// ---- 仮の時計と、1本の流れ
public static class Clock
{
    class Ctx : SynchronizationContext { // 受け手のいない例外は、Unity と同じく、記録して続ける
        public override void Post(SendOrPostCallback d, object s) { posted.Enqueue(() => { try { d(s); } catch (Exception e) { Debug.LogException(e); } }); } public override void Send(SendOrPostCallback d, object s) { d(s); } }
    public static double Now; static long count; static readonly Queue<Action> posted = new Queue<Action>(); static readonly SortedDictionary<(double, long), Action> timers = new SortedDictionary<(double, long), Action>();
    public static void Reset() { Now = 100; posted.Clear(); timers.Clear(); SynchronizationContext.SetSynchronizationContext(new Ctx()); }
    public static void After(double s, Action f) { timers.Add((Now + s, count++), f); }
    public static Task Delay(int ms) { return Delay(ms, default); }
    public static Task Delay(int ms, CancellationToken c) { var t = new TaskCompletionSource<bool>(); if (c.IsCancellationRequested) t.TrySetCanceled(); else { After(ms / 1000.0, () => t.TrySetResult(true)); if (c.CanBeCanceled) c.Register(() => t.TrySetCanceled()); } return t.Task; }
    static void Drain() { while (posted.Count > 0) posted.Dequeue()(); }
    public static void Run(Func<bool> done, double limit, Action frame) // 画面の1コマは 0.1 秒（並びの試験では 0.25 秒）。書き出しの間は、書き出しの代役が時計を進める
    {
        var end = Now + limit; var next = Now; Drain();
        while (!done() && Now < end) { var t = timers.Count == 0 ? next : Math.Min(next, timers.First().Key.Item1); Now = Math.Max(Now, t); while (timers.Count > 0 && timers.First().Key.Item1 <= Now) { var k = timers.First(); timers.Remove(k.Key); k.Value(); Drain(); } if (Now >= next) { frame(); Drain(); next = Now + (World.Fast ? .25 : .1); } }
    }
}

// ---- 画面の部品と Unity の代役
namespace UnityEngine
{
    public class Object { public bool Dead; public string name = ""; static bool No(Object o) { return o is null || o.Dead; } public static bool operator ==(Object a, Object b) { return No(a) || No(b) ? No(a) && No(b) : ReferenceEquals(a, b); } public static bool operator !=(Object a, Object b) { return !(a == b); } public override bool Equals(object o) { return ReferenceEquals(this, o); } public override int GetHashCode() { return System.Runtime.CompilerServices.RuntimeHelpers.GetHashCode(this); } }
    public class Component : Object { public GameObject gameObject; public T GetComponent<T>() where T : class { return gameObject.GetComponent<T>(); } public bool TryGetComponent<T>(out T c) where T : class { return gameObject.TryGetComponent(out c); } }
    public class GameObject : Object { public GameObject gameObject { get { return this; } } public List<Component> Parts = new List<Component>(); public UnityEditor.SceneManagement.Scene scene; public T Put<T>(T c) where T : Component { c.gameObject = this; Parts.Add(c); return c; } public T GetComponent<T>() where T : class { return Parts.OfType<T>().FirstOrDefault(); } public bool TryGetComponent<T>(out T c) where T : class { if (Dead) throw new Exception("消えた物に触った"); c = GetComponent<T>(); return c != null; } public T[] GetComponentsInChildren<T>(bool all) where T : class { return Parts.OfType<T>().ToArray(); } }
    public static class SystemInfo { public static string graphicsDeviceName = "代役"; } public class Material : Object { } public class Mesh : Object { public string Path; } public class SkinnedMeshRenderer : Component { public Mesh sharedMesh; }
    public static class Debug { public static List<string> Errors = new List<string>(); public static void Log(object s) { } public static void LogWarning(object s) { } public static void LogError(object s) { Errors.Add("" + s); } public static void LogException(Exception e) { Errors.Add(e.GetType().Name + ": " + e.Message); } }
    public static class Resources { public static T[] FindObjectsOfTypeAll<T>() where T : class { return EditorSceneManager.Open == null ? new T[0] : EditorSceneManager.Open.Parts.OfType<T>().ToArray(); } }
    public static class JsonUtility { static System.Runtime.Serialization.Json.DataContractJsonSerializer J(Type t) { return new System.Runtime.Serialization.Json.DataContractJsonSerializer(t); } public static string ToJson(object o) { using (var m = new MemoryStream()) { J(o.GetType()).WriteObject(m, o); return Encoding.UTF8.GetString(m.ToArray()); } } public static T FromJson<T>(string s) { using (var m = new MemoryStream(Encoding.UTF8.GetBytes(s))) return (T)J(typeof(T)).ReadObject(m); } }
    public struct Vector2 { public float x, y; public Vector2(float a, float b) { x = a; y = b; } } public struct Rect { public float x, y, width, height; public Rect(float a, float b, float c, float d) { x = a; y = b; width = c; height = d; } public Vector2 min { get { return new Vector2(x, y); } } public Vector2 max { get { return new Vector2(x + width, y + height); } } public bool Contains(Vector2 p) { return p.x >= x && p.x <= x + width && p.y >= y && p.y <= y + height; } }
}
namespace UnityEngine.UIElements
{
    public enum DisplayStyle { Flex, None } public class Style { public DisplayStyle display; public object height; } public class ChangeEvent<T> { public T newValue, previousValue; }
    public class Item { public Action Do; public double Step, Next; public bool Off; public Item Every(int ms) { Step = ms / 1000.0; Next = Clock.Now + Step; return this; } public void Pause() { Off = true; } }
    public class Schedule { public List<Item> Items = new List<Item>(); public Item Execute(Action f) { var i = new Item { Do = f }; Items.Add(i); return i; } public void Tick() { foreach (var i in Items.ToArray()) if (!i.Off && i.Step > 0 && Clock.Now >= i.Next) { i.Next = Clock.Now + i.Step; i.Do(); } } }
    public class VisualElement
    {
        public string name; public readonly List<VisualElement> Kids = new List<VisualElement>(); public VisualElement parent; readonly HashSet<string> classes = new HashSet<string>(); public Style style = new Style(); public bool enabledSelf = true, Loading; public Rect worldBound = new Rect(0, 0, 640, 780); public Schedule schedule = new Schedule();
        public bool enabledInHierarchy { get { return enabledSelf && (parent == null || parent.enabledInHierarchy); } } public void SetEnabled(bool b) { enabledSelf = b; } public T Put<T>(T e, string n = null) where T : VisualElement { e.name = n; e.parent = this; Kids.Add(e); return e; } public void Add(VisualElement e) { e.parent = this; Kids.Add(e); } public void Clear() { Kids.Clear(); } public void RemoveFromHierarchy() { parent.Kids.Remove(this); parent = null; }
        public void AddToClassList(string s) { classes.Add(s); } public void RemoveFromClassList(string s) { classes.Remove(s); } public bool ClassListContains(string s) { return classes.Contains(s); }
        public IEnumerable<VisualElement> All() { return new[] { this }.Concat(Kids.ToArray().SelectMany(k => k.All())); } public T Q<T>(string n = null) where T : VisualElement { return All().OfType<T>().FirstOrDefault(e => n == null || e.name == n); } public VisualElement Q(string n) { return Q<VisualElement>(n); } public Found<T> Query<T>() where T : VisualElement { return new Found<T> { E = All().OfType<T>().ToList() }; } public class Found<T> { public List<T> E; public List<T> ToList() { return E; } }
    }
    public class Label : VisualElement { public string text; public Label(string s = null) { text = s; } } public class Foldout : VisualElement { public bool value; }
    public class Button : VisualElement { public string text; public event Action clicked; public bool Click() { if (!enabledInHierarchy) return false; clicked?.Invoke(); return true; } }
    public class Field<T> : VisualElement { T v; public List<Action<ChangeEvent<T>>> On = new List<Action<ChangeEvent<T>>>(); public T value { get { return v; } set { if (EqualityComparer<T>.Default.Equals(v, value)) return; var e = new ChangeEvent<T> { previousValue = v, newValue = value }; v = value; foreach (var f in On.ToArray()) f(e); } } public void Reset() { v = default; } public void SetValue(T x) { v = x; } public void RegisterValueChangedCallback(Action<ChangeEvent<T>> f) { if (!On.Contains(f)) On.Add(f); } public void UnregisterCallback<E>(Action<ChangeEvent<T>> f) { On.Remove(f); } public string GetStyleId(string s) { return s; } }
}
namespace UnityEditor
{
    public enum BuildTarget { StandaloneWindows64, Android } public class MenuItem : Attribute { public MenuItem(string s, bool v, int n) { } } public class InitializeOnLoadMethod : Attribute { }
    public static class EditorApplication { public static bool isCompiling, isUpdating; public static event Action update; public static bool Exited; public static void Exit(int n) { Exited = true; } public static void Clear() { update = null; Exited = false; } public static void Tick() { update?.Invoke(); } public static double timeSinceStartup { get { return Clock.Now; } } }
    public static class SessionState { public static Dictionary<string, string> D = new Dictionary<string, string>(); public static string GetString(string k, string d) { return D.TryGetValue(k, out var v) ? v : d; } public static void SetString(string k, string v) { D[k] = v; } public static void EraseString(string k) { D.Remove(k); } public static bool GetBool(string k, bool d) { return D.ContainsKey(k) ? D[k] == "1" : d; } public static void SetBool(string k, bool v) { D[k] = v ? "1" : ""; } }
    public static class EditorPrefs { public static void SetBool(string k, bool v) { } } public static class Undo { public static void RecordObject(object o, string s) { } } public static class PrefabUtility { public static void RecordPrefabInstancePropertyModifications(object o) { } }
    public static class EditorUtility { public static bool IsPersistent(object o) { return false; } public static void SetDirty(object o) { } public static bool DisplayDialog(string a, string b, string c, string d = null) { World.Dialogs.Add(b); return false; } }
    public static class AssetDatabase { public static void SaveAssets() { } public static string GetAssetPath(Mesh m) { return m.Path; } }
    public class EditorWindow : UnityEngine.Object { public VisualElement rootVisualElement; public static EditorWindow GetWindow(Type t, bool b, string s) { if (VRCSdkControlPanel.window == null) World.OpenPanel(); return VRCSdkControlPanel.window; } public void Show() { } public void Focus() { } }
    public static class Progress { public enum Options { Synchronous } public enum Status { Failed } public static int Start(string a, string b, Options o, int p) { return 1; } public static bool Exists(int i) { return false; } public static void Finish(int i, Status s = 0) { } public static void Report(int i, int a, int b, string s) { } }
}
namespace UnityEditor.SceneManagement
{
    public class Scene { public string path; public bool isDirty; public bool IsValid() { return path != null; } } public class Opened { public Scene Scene; public List<object> Parts = new List<object>(); }
    public static class EditorSceneManager // 場面のファイルは「場所の名前」と「ID」の2行
    {
        public static Opened Open; public static event Action<Scene> sceneClosed; public static int sceneCount { get { return Open == null ? 0 : 1; } } public static Scene GetSceneAt(int i) { return Open.Scene; } public static Scene GetActiveScene() { return Open == null ? new Scene() : Open.Scene; } public static void Forget() { Open = null; sceneClosed = null; }
        public static void OpenScene(string path)
        {
            if (Open != null) { foreach (var o in Open.Parts.OfType<UnityEngine.Object>()) o.Dead = true; var old = Open.Scene; Open = null; sceneClosed?.Invoke(old); }
            var l = File.ReadAllLines(path); var s = new Scene { path = path }; var go = new GameObject { name = l[0], scene = s }; var pm = go.Put(new PipelineManager { blueprintId = l.Length > 1 ? l[1] : "" }); var d = go.Put(new VRCAvatarDescriptor()); go.Put(new SkinnedMeshRenderer { sharedMesh = new Mesh { Path = l[0] + "/a.fbx" } }); Open = new Opened { Scene = s, Parts = { go, pm, d } }; World.Touched = false; World.Kept = l.Contains("本人の直し");
        }
        public static void MarkSceneDirty(Scene s) { s.isDirty = true; } public static bool SaveScene(Scene s) { File.WriteAllText(s.path, Open.Parts.OfType<GameObject>().Single().name + "\n" + Open.Parts.OfType<PipelineManager>().Single().blueprintId + "\n" + (World.SceneGrows ? "書き出しで付いた行" + World.Exports + "\n" : "")); s.isDirty = false; return true; }
    }
}
namespace Newtonsoft.Json { public class JsonPropertyAttribute : Attribute { public JsonPropertyAttribute(string s) { } } }
namespace VRC { public static class Tools { public static string Platform = "standalonewindows"; } }
namespace VRC.Core
{
    public static class Logger { public static void Log(string s, string c = null) { } public static void LogError(string s, string c = null) { } public static void LogException(Exception e) { Debug.LogException(e); } } public static class API { public const string LOG_CATEGORY = ""; }
    public class PipelineManager : Component { public enum ContentType { avatar } public ContentType contentType; public void AssignId(ContentType t) { World.Violate("新しい ID を作った"); blueprintId = "avtr_" + Guid.NewGuid(); } public enum FallbackStatus { Valid, InvalidPerformance, InvalidRig } public string blueprintId = ""; public FallbackStatus fallbackStatus; } public static class ApiCache { public static void Clear() { } }
    public class APIUser { public static APIUser CurrentUser; public static bool IsLoggedIn { get { return CurrentUser != null; } } public string id, fallbackId; public bool canPublishAvatars = true, hasSuperPowers; }
    public class UnityVersion : IComparable<UnityVersion> { int n; public static UnityVersion Parse(string s) { return new UnityVersion { n = int.Parse(s.Split('.')[0]) }; } public int CompareTo(UnityVersion o) { return n.CompareTo(o.n); } }
    public class ApiAvatar
    {
        public enum Owner { Mine } public enum ReleaseStatus { All } public enum SortHeading { None } public enum SortOrder { Descending } public string id, releaseStatus, name; public int version; public DateTime updated_at;
        public static async void FetchList(Action<IEnumerable<ApiAvatar>, object> ok, Action<string> no, Owner o, ReleaseStatus r, string s, int n, int from, SortHeading h, SortOrder d, object a, object b, bool c, bool e, object f, bool g) { await Clock.Delay(200); if (World.Net("list")) no("通信"); else ok(World.Server.Values.Skip(from).Take(n).Select(x => new ApiAvatar { id = x.Id, name = x.Name, releaseStatus = x.Release, version = x.Version, updated_at = x.Updated }), null); }
    }
}
namespace VRC.SDK3.Avatars.Components { public class VRC_AvatarDescriptor : Component { } public class VRCAvatarDescriptor : VRC_AvatarDescriptor { } }
namespace VRC.SDK3A.Editor.Elements
{
    public class AvatarSelector : VisualElement { public bool PopupEnabled; VRC.SDK3.Avatars.Components.VRC_AvatarDescriptor v; Action<ChangeEvent<VRC.SDK3.Avatars.Components.VRC_AvatarDescriptor>> on; public VRC.SDK3.Avatars.Components.VRC_AvatarDescriptor SelectedAvatar { get { return v; } } public void RegisterValueChangedCallback(Action<ChangeEvent<VRC.SDK3.Avatars.Components.VRC_AvatarDescriptor>> f) { on = f; } public void SetAvatars(List<VRC.SDK3.Avatars.Components.VRC_AvatarDescriptor> l, int i) { v = i < 0 || i >= l.Count ? null : l[i]; } }
}
namespace VRC.SDKBase.Editor.Elements
{
    public class VRCTextField : Field<string> { } public class BuilderProgress : VisualElement { public class ProgressBarStateData { public bool Visible; public string Text; public float Progress; } public event EventHandler OnCancel; public BuilderProgress() { AddToClassList("d-none"); } public void SetProgress(ProgressBarStateData d) { if (d.Visible) RemoveFromClassList("d-none"); } public void HideProgress() { AddToClassList("d-none"); } public void SetCancelButtonVisibility(bool b) { } }
    public class Modal : VisualElement { public bool IsOpen; public void SetIcon(object o) { } public event EventHandler OnCancel; Action ok; public static Modal CreateAndShow(string t, string x, Action a, string b, VisualElement anchor) { var m = new Modal { IsOpen = true, ok = a }; anchor.Add(m); World.Windows++; return m; } public void Ok() { Close(); ok(); } public void Cancel() { Close(); OnCancel?.Invoke(this, EventArgs.Empty); } void Close() { IsOpen = false; RemoveFromHierarchy(); } }
}
namespace VRC.SDKBase.Editor
{
    public enum SdkBuildState { Idle, Building, Success, Failure } public enum SdkUploadState { Idle, Uploading, Success, Failure } public enum VRCSDKRequestedBuildType { Avatar } public enum ContentType { Avatar }
    public class BuilderException : Exception { public BuilderException(string m) : base(m) { } } public class ValidationException : Exception { public List<string> Errors; } public class BuildBlockedException : Exception { public BuildBlockedException(string m) : base(m) { } } public class UploadException : Exception { public UploadException(string m, Exception e = null) : base(m, e) { } } public class OwnershipException : Exception { public OwnershipException(string m) : base(m) { } }
    public static class VRCBuildPipelineCallbacks { public static bool OnVRCSDKBuildRequested(VRCSDKRequestedBuildType t) { return true; } } public static class VRCSettings { public static string SDKAvatarBuildType = "BuildAndPublish"; } public static class VRCAnalyticsTools { public static List<string> GetPackageList() { return new List<string>(); } } public static class AnalyticsSDK { public enum ProjectType { Avatar } public static void ProjectPublished(string[] a, string b, ProjectType c) { } public static void AvatarUploadFailed(string a, bool b) { } }
    public static class EnvConfig { public class FogSettings { public enum FogStrippingMode { Custom } public FogSettings(FogStrippingMode m, bool a, bool b, bool c) { } } public static FogSettings GetFogSettings() { return null; } public static void SetFogSettings(FogSettings f) { } } public class PerPlatformOverrides { public struct Option { public BuildTarget platform; public GameObject avatar; } public static List<Option> GetPlatformOverrides(GameObject g) { return new List<Option>(); } }
    public static class ValidationEditorHelpers { public static bool IsMobilePlatform() { return false; } public static bool CheckIfAssetBundleFileTooLarge(ContentType t, string p, out int n, bool m) { n = 1; return World.Take("大きすぎる"); } public static bool CheckIfUncompressedAssetBundleFileTooLarge(ContentType t, out int n, bool m) { n = 1; return false; } } public static class ValidationHelpers { public static int GetAssetBundleSizeLimit(ContentType t, bool m, bool c = true) { return 0; } public static string FormatFileSize(int n) { return "" + n; } }
    public static class VRC_EditorTools { public static bool DryRunState; public class M { public void Invoke(object o, object[] a) { } } public static M GetSetPanelBuildingMethod() { return new M(); } public static M GetSetPanelUploadingMethod() { return new M(); } public static M GetSetPanelIdleMethod() { return new M(); } public static BuildTarget GetCurrentBuildTargetEnum() { return BuildTarget.StandaloneWindows64; } public static string CropImage(string p, int w, int h) { return p; } public static void ToggleSdkTabsEnabled(object o, bool b) { } }
    public static class VRC_SdkBuilder
    {
        public enum BuildType { None, Test, Publish } public static BuildType ActiveBuildType; public static bool shouldBuildUnityPackage; static Action<object, object> done; static Action<object, string> no; static Action<object, (string, string)> ok; public static void ClearCallbacks() { done = null; no = null; ok = null; } public static void RegisterBuildProgressCallback(Action<object, string> f) { } public static void RegisterBuildContentProcessedCallback(Action<object, object> f) { done += f; } public static void RegisterBuildErrorCallback(Action<object, string> f) { no = f; } public static void RegisterBuildSuccessCallback(Action<object, (string, string)> f) { ok = f; } public static void RunExportAndTestAvatarBlueprint(GameObject g) { }
        public static void RunExportAvatarBlueprint(GameObject g) { Clock.Now += 30; var p = World.Export(g); done?.Invoke(null, g); if (p == null) no(null, "書き出せない"); else ok(null, (p, "")); } // 本物と同じく、終わるまで画面は止まる
    }
    public class VRCSdkControlPanel : EditorWindow
    {
        public static VRCSdkControlPanel window; public static readonly Dictionary<string, string> CONTENT_PLATFORMS_MAP = new Dictionary<string, string> { { "standalonewindows", "Windows" }, { "android", "Android" } }; public bool CheckedForIssues; public AvatarBuilder B; bool shown; internal enum PanelTab { Account, Builder, ContentManager, Settings } PanelTab tab = PanelTab.Builder; internal PanelTab CurrentTab => tab; private void SelectTab(PanelTab to) { if (tab == to) return; tab = to; if (to == PanelTab.Builder) B.Build(rootVisualElement); else rootVisualElement.Clear(); } public void Look(bool away) { SelectTab(away ? PanelTab.ContentManager : PanelTab.Builder); } /* 本物と同じく、別のタブの間は Builder の中身が無い */ public static void ShowContentPublishPermissionsDialog() { }
        public static bool TryGetBuilder<T>(out T b) where T : class { b = window == null ? null : window.B as T; if (window != null && window.B != null) window.B.FindAvatars(); return b != null; }
        public async Task ShowBuilderNotification(string t, VisualElement c, string color = null) { if (shown) await DismissNotification(); while (CurrentTab != PanelTab.Builder) await Clock.Delay(100); /* 本物と同じく、Builder に戻るまで出さない */ shown = true; rootVisualElement.Q("builder-notification").RemoveFromClassList("d-none"); } public async Task DismissNotification() { if (!shown) return; rootVisualElement.Q("builder-notification").AddToClassList("d-none"); shown = false; await Clock.Delay(500); }
    }
}
namespace VRC.SDK3A.Editor
{
    public interface IVRCSdkAvatarBuilderApi { event EventHandler<object> OnSdkBuildStart; event EventHandler<string> OnSdkBuildError, OnSdkBuildSuccess, OnSdkBuildFinish, OnSdkUploadError, OnSdkUploadSuccess, OnSdkUploadFinish; event EventHandler OnSdkUploadStart; SdkBuildState BuildState { get; } SdkUploadState UploadState { get; } Task<string> Build(GameObject g); }
    public static class AvatarBuilderSessionState { public static string AvatarName, AvatarDesc, AvatarThumbPath; public static void Clear() { AvatarName = AvatarDesc = AvatarThumbPath = ""; } } public static class VRCMultiPlatformBuild { public enum MultiPlatformBuildState { Idle, Building } public static MultiPlatformBuildState MPBState; public static int MPBProgress; }
    public class AvatarUploadSuccessNotification : VisualElement { public AvatarUploadSuccessNotification(string s) { } } public class AvatarUploadErrorNotification : VisualElement { public AvatarUploadErrorNotification(string s) { } }
    public class ThumbnailBlock : VisualElement { public event EventHandler<string> OnNewThumbnailSelected; } public class Thumbnail : VisualElement { public void ClearImage() { } public void SetImage(string p) { } public async Task SetImageUrl(string u, CancellationToken c) { await Clock.Delay(200, c); } } public class Warnings : VisualElement { public event EventHandler<string> OnToggleOption; public List<string> OriginalOptions, SelectedOptions; }
    public class TagsField : VisualElement { public Func<List<string>, List<string>> TagFilter; public int TagLimit; public Func<string, string> FormatTagDisplay; public Func<string, bool> IsProtectedTag; public List<string> tags; public event EventHandler<string> OnAddTag, OnRemoveTag; }
    public partial class AvatarBuilder : IVRCSdkAvatarBuilderApi // SDK の画面の持ち物。動きは、抜き出した本物
    {
        enum FallbackStatus { Incompatible, Compatible, Selectable, Selected } FallbackStatus CurrentFallbackStatus; enum SDKBuildActionType { BuildAndPublish, BuildAndTest } class SDKBuildAction { public SDKBuildActionType BuildActionType; public Action OnMainActionClicked; public Action<VisualElement> OnSetup; }
        VRCSdkControlPanel _builder; VRC.SDK3.Avatars.Components.VRC_AvatarDescriptor[] _avatars = new VRC.SDK3.Avatars.Components.VRC_AvatarDescriptor[0]; static VRC.SDK3.Avatars.Components.VRC_AvatarDescriptor _selectedAvatar; VRCAvatar _avatarData, _originalAvatarData; string _newThumbnailImagePath, _lastBlueprintId; bool _uiEnabled, IsNewAvatar, IsContentInfoDirty; bool IsAvatarAVM { get { return _avatarData.Lock; } } VisualElement _visualRoot, _fallbackInfo, _buildButtonsBlock; int _progressId, _platformProgressId;
        AvatarSelector _avatarSelector; VRCTextField _nameField, _descriptionField; Field<string> _primaryStyleField, _secondaryStyleField, _visibilityPopup; Foldout _infoFoldout; Button _saveChangesButton, _discardChangesButton, _buildAndTestButton, _buildAndUploadButton; Thumbnail _thumbnail; ThumbnailBlock _thumbnailBlock; Warnings _contentWarningsField; TagsField _tagsField; Label _lastUpdatedLabel, _versionLabel; BuilderProgress _builderProgress; List<SDKBuildAction> _sdkBuildActions; List<BuildTarget> _selectedBuildTargets = new List<BuildTarget> { BuildTarget.StandaloneWindows64 };
        static CancellationTokenSource _avatarSwitchCancellationToken = new CancellationTokenSource(), _avatarUploadCancellationTokenSource; CancellationToken _avatarUploadCancellationToken; SdkBuildState _buildState; SdkUploadState _uploadState; public SdkBuildState BuildState { get { return _buildState; } } public SdkUploadState UploadState { get { return _uploadState; } }
        public event EventHandler<object> OnSdkBuildStart, ContentInfoLoaded; public event EventHandler<string> OnSdkBuildProgress, OnSdkBuildFinish, OnSdkBuildSuccess, OnSdkBuildError, OnSdkUploadFinish, OnSdkUploadSuccess, OnSdkUploadError; public event EventHandler<SdkBuildState> OnSdkBuildStateChange; public event EventHandler<SdkUploadState> OnSdkUploadStateChange; public event EventHandler OnSdkUploadStart, OnContentChanged; public event EventHandler<(string status, float percentage)> OnSdkUploadProgress;
        void HandleVisibilityChange(ChangeEvent<string> e) { } void HandlePrimaryStyleChange(ChangeEvent<string> e) { } void HandleSecondaryStyleChange(ChangeEvent<string> e) { } void HandleToggleTag(object s, string t) { } void HandleAddTag(object s, string t) { } void HandleRemoveTag(object s, string t) { } void HandleDiscardChangesClick() { } void HandleSaveChangesClick() { World.Violate("Save Changes が押された"); } void SetupAvatarStylesForUpload(ref VRCAvatar a) { } bool PlatformSupportsBuildAndTest() { return true; } void ShowAVMUploadSuccessModal(object s, string i) { } void UploadProgress(object s, (string, float) p) { } async void StartMultiPlatformBuild(object s, object d) // 本物の順番の写し（今の機種から始める: 許可 → 権利の確認 → 書き出し → 送信 → 次の機種へ）
        {
            try { var (target, content, thumb) = ((GameObject, VRCAvatar, string))d; UiEnabled = false; _avatarUploadCancellationTokenSource = new CancellationTokenSource(); await Clock.Delay(200); await VerifyUploadPermissions(); var pM = target.GetComponent<PipelineManager>(); await CheckCopyrightAgreement(pM, content); var path = await Build(target, false, PerPlatformOverrides.GetPlatformOverrides(target)); World.Violate("機種を2つ選んで書き出した"); await Upload(target, content, false, path, thumb, _avatarUploadCancellationTokenSource.Token); }
            catch (Exception e) { Debug.LogException(e); }
        }
        void RestoreSessionState() { _avatarData.Name = AvatarBuilderSessionState.AvatarName ?? ""; _avatarData.Description = AvatarBuilderSessionState.AvatarDesc ?? ""; _avatarData.ReleaseStatus = "private"; _avatarData.Tags = new List<string>(); _newThumbnailImagePath = AvatarBuilderSessionState.AvatarThumbPath; }
        public void FindAvatars() { var n = Resources.FindObjectsOfTypeAll<VRC.SDK3.Avatars.Components.VRCAvatarDescriptor>().ToArray(); if (!n.SequenceEqual(_avatars)) _avatars = n; } public static void Forget() { _selectedAvatar = null; _avatarSwitchCancellationToken = new CancellationTokenSource(); _avatarUploadCancellationTokenSource = null; }
        public AvatarBuilder(VRCSdkControlPanel w) { _builder = w; }
        public void Build(VisualElement top) // 画面を作り直す（窓を開いた時と、タブを替えて戻った時。送る内容の持ち主は同じ物のまま）
        {
            EditorSceneManager.sceneClosed -= HandleSceneClosed; EditorSceneManager.sceneClosed += HandleSceneClosed; top.Clear(); var info = top.Put(new VisualElement(), "info"); var over = top.Put(new VisualElement(), "builder-notification"); over.AddToClassList("d-none"); var panel = top.Put(new VisualElement(), "builder-panel"); panel.Put(new VisualElement(), "section-3"); panel.Put(new VisualElement(), "platform-switcher-popup");
            _infoFoldout = info.Put(new Foldout(), "info-foldout"); _avatarSelector = info.Put(new AvatarSelector()); _nameField = info.Put(new VRCTextField(), "content-name"); _descriptionField = info.Put(new VRCTextField()); _primaryStyleField = info.Put(new Field<string>()); _secondaryStyleField = info.Put(new Field<string>()); _visibilityPopup = info.Put(new Field<string>()); _thumbnailBlock = info.Put(new ThumbnailBlock()); _thumbnail = info.Put(new Thumbnail()); _contentWarningsField = info.Put(new Warnings()); _tagsField = info.Put(new TagsField());
            Func<string, Label> label = s => info.Put(new VisualElement()).Put(new Label(), s); _lastUpdatedLabel = label("u"); _versionLabel = label("v"); label("content-platform-info"); _fallbackInfo = info.Put(new VisualElement()).Put(new VisualElement(), "f"); var save = top.Put(new VisualElement(), "save-changes-block"); _saveChangesButton = save.Put(new Button(), "save-changes-button"); _discardChangesButton = save.Put(new Button()); _saveChangesButton.clicked += HandleSaveChangesClick;
            _buildButtonsBlock = panel.Put(new Foldout(), "build-foldout").Put(new VisualElement()); _builderProgress = panel.Put(new BuilderProgress(), "progress-bar"); panel.Put(new VisualElement(), "main-action-disabled-block").AddToClassList("d-none"); var main = _buildButtonsBlock.Put(new Button { worldBound = new Rect(20, 700, 600, 40) }, "main-action-button");
            _sdkBuildActions = new List<SDKBuildAction> { new SDKBuildAction { BuildActionType = SDKBuildActionType.BuildAndPublish, OnMainActionClicked = OnBuildAndPublishAction, OnSetup = BuildAndPublishSetup } }; BuildAndPublishSetup(top); main.clicked += OnMainActionClicked; FindAvatars(); Mount(info);
        }
    }
}
namespace VRC.SDKBase.Editor.Api
{
    public class RequestFailedException : Exception { } public class ApiErrorException : Exception { public HttpStatusCode StatusCode; public string ErrorMessage; public ApiErrorException(HttpStatusCode c, string m) : base(m) { StatusCode = c; ErrorMessage = m; } }
    public static class VRCApi // VRChat の代役。1つずつ、少し待ってから返す
    {
        public const string AVATAR_FALLBACK_TAG = "fallback"; static ApiErrorException No(string s, HttpStatusCode c = HttpStatusCode.InternalServerError) { return new ApiErrorException(c, s); }
        public static async Task<VRCAvatar> GetAvatar(string id, bool forceRefresh = false, CancellationToken cancellationToken = default) { await Clock.Delay(300, cancellationToken); if (World.Net("get")) throw No("通信"); if (!World.Server.TryGetValue(id, out var a)) throw No("無い", HttpStatusCode.NotFound); return a.Sheet(); }
        public static async Task<T> Get<T>(string url, Dictionary<string, string> q = null, bool forceRefresh = false, bool r = false, CancellationToken c = default) { await Clock.Delay(200); if (World.NoPrint) throw No("控えが読めない"); var a = World.Server.Values.Single(x => url == "file/" + x.FileId); return (T)(object)new VRCFile { ID = a.FileId, Versions = a.Files.Select((f, i) => new VRCFile.VersionEntry { Version = i, File = f == null ? null : new VRCFile.VersionEntry.FileDescriptor { MD5 = f } }).ToList() }; }
        public static async Task<VRCAgreementCheckResponse> CheckContentUploadConsent(VRCAgreementCheckRequest r) { await Clock.Delay(World.Take("窓が遅い") ? World.Slow : 200); return new VRCAgreementCheckResponse { Agreed = true }; } public static async Task<VRCAgreement> ContentUploadConsent(VRCAgreement a) { await Clock.Delay(200); World.Agreed++; return a; }
        public static async Task<VRCAvatar> CreateAvatarRecord(VRCAvatar a, Action<string, float> p, CancellationToken c) { if (!World.Quick) World.Violate("新しいアバターを予約した"); await Clock.Delay(100); World.Reserved++; var r = new Remote { Id = "avtr_" + Guid.NewGuid(), Name = a.Name, Pending = true, FileId = "" }; World.Server[r.Id] = r; return r.Sheet(); } public static Task<VRCAvatar> CreateNewAvatar(string id, VRCAvatar a, string b, string t, Action<string, float> p, CancellationToken c) { World.Violate("新しいアバターを作った"); throw No("作らない"); } public static async Task<VRCAvatar> DeleteAvatar(string id) { await Clock.Delay(100); var r = World.Server[id]; if (!r.Pending) World.Violate("アバターを消した " + id); World.Server.Remove(id); return r.Sheet(); }
        public static async Task<VRCAvatar> UpdateAvatarInfo(string id, VRCAvatar a, CancellationToken c) { await Clock.Delay(300, c); if (World.Take("断られる")) throw No("断られた"); var s = World.Server[id]; s.Name = a.Name; s.About = a.Description; s.Touch(); return s.Sheet(); }
        public static async Task<VRCAvatar> UpdateAvatarImage(string id, VRCAvatar a, string path, Action<string, float> p, CancellationToken c) { await Clock.Delay(2000, c); var s = World.Server[id]; s.Cover = File.ReadAllText(path); s.Touch(); return s.Sheet(); }
        public static async Task<VRCAvatar> UpdateAvatarBundle(string id, VRCAvatar a, string path, Action<string, float> p, CancellationToken c)
        {
            await Clock.Delay(20000, c); if (World.Take("名前だけ届く")) throw No("途中で切れた"); if (World.Take("返らない")) { if (World.Fast) Clock.After(5, () => Clock.Now += 1780); throw new TaskCanceledException(); } if (World.Take("成功と言うが届かない")) return a; var s = World.Server[id]; var bytes = File.ReadAllBytes(path); if (World.Take("違う物が届く")) bytes = new byte[] { 1 };
            World.Sent(id); World.Last = Clock.Now; if (World.Take("遅れて届く")) { Clock.After(50, () => s.Arrive(bytes)); return a; } s.Arrive(bytes); if (World.Take("ほかが動く")) World.Server[World.Others[0]].Touch(); if (World.Take("前の体が動く")) foreach (var o in World.Server.Values.Where(o => o != s && World.Plans.Any(q => q.id == o.Id))) o.Touch(); if (World.Take("返事が無い")) throw No("返事が無い"); if (World.Take("落ちる")) { World.Crash = true; await Clock.Delay(1000000); } return s.Sheet();
        }
    }
}

// ---- 案内の窓の代役（絵は無い。進行役から見える所だけ同じ）
public class HitohakoGuide : UnityEngine.Object
{
    public enum Phase { Prepare, Yours, Pressed, Asking, Building, Sending, Reading, Over } public static HitohakoGuide Now_; public Phase P; public string Last, H, Over; public bool Later; public HitohakoLine.Row Row; public List<string> Finished = new List<string>();
    public static List<string> Shown = new List<string>(); public static void CloseAll() { }
    public static HitohakoGuide Open(IEnumerable<HitohakoLine.Row> r, Func<HitohakoLine.Row, bool> d) { Shown = r.Select(x => x.Plan.planId + (d(x) ? " 済み" : "") + " " + File.ReadAllText(x.Cover)).ToList(); return Now_ = new HitohakoGuide(); } public void Take(HitohakoLine.Row r, Phase p) { Row = r; P = p; } public void Now(Phase p) { P = p; } public void Hint(string s) { H = s; } public void Done(HitohakoLine.Row r) { Finished.Add(r.Plan.planId); } public void End(string s) { Over = s; P = Phase.Over; } public void Copy(string s) { World.Pictures++; }
}
namespace HitohakoAa1 { public static class HitohakoChecker { public static int Check(GameObject g) { return World.Bad == "Aa1" ? 1 : 0; } } } namespace HitohakoBb2 { public static class HitohakoChecker { public static int Check(GameObject g) { return World.Bad == "Bb2" ? 1 : 0; } } } namespace HitohakoCc3 { public static class HitohakoChecker { public static int Check(GameObject g) { if (World.Restless) File.AppendAllText("Assets/HitohakoCc3/a.mat", "x"); return World.Bad == "Cc3" ? 1 : 0; } } }

// VRChat にある1体
public class Remote { public string Id, Name, About, Author = "usr_me", Release = "private", Cover = "old", FileId; public int Version = 2; public DateTime Updated = new DateTime(2026, 12, 29, 0, 0, 0, DateTimeKind.Utc); public bool Pending; public string Variant; public List<string> Files = new List<string> { null, "old" }; public void Touch() { Version++; Updated = Updated.AddMinutes(1); } public void Arrive(byte[] b) { using (var h = MD5.Create()) Files.Add(Convert.ToBase64String(h.ComputeHash(b))); Touch(); }
    public VRCAvatar Sheet() { var p = new List<VRCUnityPackage>(); if (FileId != "") p.Add(new VRCUnityPackage { Platform = "standalonewindows", UnityVersion = "2022.3.22f1", AssetUrl = "https://api.vrchat.cloud/api/1/file/" + FileId + "/" + (Files.Count - 1) + "/file" }); if (Variant != null) p.Add(new VRCUnityPackage { Platform = "standalonewindows", UnityVersion = "2022.3.22f1", Variant = Variant, AssetUrl = "x" }); return new VRCAvatar { ID = Id, Name = Name, Description = About, Tags = new List<string>(), AuthorId = Author, ReleaseStatus = Release, ImageUrl = "i", ThumbnailImageUrl = "t", PendingUpload = Pending, Version = Version, UpdatedAt = Updated, UnityPackages = p }; } }

#if STAGE
public static partial class HitohakoStage // 抜き出した本物に足す代役: 組み立ての段・画面・シェーダー・書き出しの試し
{
    static void TickBuild() { throw new Exception("組み立ての段は流さない"); } static void OpenPanel() { World.OpenPanel(); } static IVRCSdkAvatarBuilderApi Builder() { return VRCSdkControlPanel.window.B; } static void Warm() { } static bool Warmed(double waited) { return waited >= 1; } static Task DryRun(IVRCSdkAvatarBuilderApi b) { return World.DryRun(World.Plans.Single(p => p.scene == Scene)); }
}
#endif
static class World
{
    public static Dictionary<string, Remote> Server; public static string[] Others; public static UpdatePlan[] Plans; public static List<string> Puts, Dialogs = new List<string>(), Wrongs = new List<string>(), Log; public static int Windows, Agreed, Exports, Presses, Pictures, Dry; public static int Reserved; public static bool Fast; public static bool Crash, NoPrint, SceneGrows, Restless, Touched, Kept, Quick; public static Dictionary<string, string[]> Allowed; static double since; public static string Bad, End; public static double Last; static readonly HashSet<string> faults = new HashSet<string>(); static readonly Queue<string> acts = new Queue<string>(); static string act; static double next; static int seen, free, netDown; static double stuck; static bool away; public static int Before, Slow, Slowly; static Modal reading; static double opened; // Slow: 権利の確認の窓が出るまでのミリ秒（「窓が遅い」の時）。Slowly: 本人が窓を読む秒
    public static string[] Asked; // 台本に渡す着を、残りと違う物にする
    public static string Own; // 本人が書いた説明の文。無ければ、説明は新しい名前になる
    public static void Violate(string s) { Wrongs.Add(s); } public static bool Take(string s) { return faults.Remove(s); } public static bool Net(string s) { if (netDown <= 0) return false; netDown--; return true; }
    static string Guid_(int n) { return n.ToString("x8") + "-0000-4000-8000-000000000000"; } static readonly string[] Names = { "Aa1", "Bb2", "Cc3" };
    public static void New()
    {
        Own = null; Server = new Dictionary<string, Remote>(); Puts = new List<string>(); Log = new List<string>(); Wrongs.Clear(); Dialogs.Clear(); Debug.Errors.Clear(); Windows = Agreed = Exports = Presses = Pictures = Dry = netDown = 0; Crash = NoPrint = SceneGrows = Restless = Quick = false; Reserved = Before = Slowly = 0; Slow = 185000; Bad = null; if (Directory.Exists("s")) Directory.Delete("s", true); foreach (var i in new[] { 1, 2, 3, 8, 9 }) { var id = "avtr_" + Guid_(i); Server[id] = new Remote { Id = id, FileId = "file_" + Guid_(i), Name = i < 8 ? "ひとはこ " + Names[i - 1] + " v1" : "ほか " + i, About = i < 8 ? "ひとはこ " + Names[i - 1] + " v1" : "" }; /* 初めて送った時、説明にも名前を入れてある */ } Others = Server.Keys.Skip(3).ToArray();
        Plans = Names.Select((n, i) => new UpdatePlan { planId = "p" + n.ToLowerInvariant(), series = "s" + n, set = "t" + n, revision = i + 2, id = "avtr_" + Guid_(i + 1), name = "ひとはこ " + n + " v1", names = new[] { "ひとはこ " + n + " v1", "ひとはこ " + n + " v2" }, folder = "Assets/Hitohako" + n, scene = "Assets/Scenes/Hitohako" + n + ".unity", checker = "Hitohako" + n + ".HitohakoChecker", state = Path.GetFullPath("s") }).ToArray(); Directory.CreateDirectory("Assets/Scenes"); Allowed = Plans.ToDictionary(p => p.id, p => p.names); Touched = false;
        foreach (var p in Plans) { Directory.CreateDirectory(p.folder); File.WriteAllText(p.folder + "/series.json", JsonUtility.ToJson(new UpdateLabel { series = p.series, set = p.set, revision = p.revision })); File.WriteAllText(p.folder + "/a.mat", p.folder); File.WriteAllText(p.folder + ".meta", ""); File.WriteAllText(p.scene, p.folder + "\n"); File.WriteAllText(p.scene + ".meta", ""); File.WriteAllText(p.planId + ".png", "cover " + p.planId); }
    }
    public static void OpenPanel() { var w = new VRCSdkControlPanel { rootVisualElement = new VisualElement() }; VRCSdkControlPanel.window = w; w.B = new AvatarBuilder(w); w.B.Build(w.rootVisualElement); }
    static void Wipe(Type t) { foreach (var f in t.GetFields(System.Reflection.BindingFlags.Static | System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Public)) if (!f.IsLiteral && !f.IsInitOnly) f.SetValue(null, f.FieldType == typeof(System.Collections.Generic.ICollection<string>) ? new string[0] : f.FieldType.IsValueType ? Activator.CreateInstance(f.FieldType) : null); } // Unity を開き直した
    public static string Export(GameObject g) { Exports++; if (g.scene != null && g.scene.path != null) EditorSceneManager.SaveScene(g.scene); if (dry) return Bundle("dry"); if (Touched) Violate("本人が直した場面を送った"); if (Kept) Violate("検査の後に本人が直して保存した場面を送った"); if (Take("書き出し失敗")) return null; if (Take("書き出し失敗の後に直して保存")) { var at = g.scene.path; Clock.After(.5, () => File.AppendAllText(at, "本人の直し\n")); return null; } return Bundle(File.ReadAllText(g.name + "/a.mat") + g.GetComponent<PipelineManager>().blueprintId); } static bool dry;
    static string Bundle(string s) { Directory.CreateDirectory("s"); var p = Path.GetFullPath("s/b" + Exports); File.WriteAllText(p, s + Exports); return p; } public static string Md5(string p) { using (var h = MD5.Create()) return Convert.ToBase64String(h.ComputeHash(File.ReadAllBytes(p))); }
    static HashSet<string> old; public static void Sent(string id) { foreach (var q in Plans.TakeWhile(q => q.id != id)) if (Result(q) != "ok" && !old.Contains(q.planId)) Violate("前の体が更新できたと読めないうちに、次の体を送った"); if (Plans.Any(q => Mark(q, "sending") && !Mark(q, "result") && q.id != id)) Violate("成否が分からない体があるのに送った"); Puts.Add(id); } // old: 前の回に結果が決まっていた体（前のままだった体は、担当が見た上で、残りへ進む）
    public static async Task DryRun(UpdatePlan p) { Dry++; dry = true; try { VRC_SdkBuilder.ActiveBuildType = VRC_SdkBuilder.BuildType.Publish; await VRCSdkControlPanel.window.B.Build(new GameObject { name = p.folder, scene = new Scene() }.With(new PipelineManager { blueprintId = "avtr_dry" })); } finally { dry = false; EditorSceneManager.OpenScene(p.scene); } }
    static GameObject With(this GameObject g, Component c) { g.Put(c); return g; }

    // 1回分: Unity を開き直して、流し終わるまで。script は、本人の番ごとの1手
    public static string Session(string[] script, bool read = false, bool[] off = null)
    {
        if (Before == 0) Before = Server.Count; old = new HashSet<string>(Plans.Where(p => Mark(p, "result")).Select(p => p.planId)); Clock.Reset(); EditorApplication.Clear(); EditorSceneManager.Forget(); AvatarBuilder.Forget(); SessionState.D.Clear(); faults.Clear(); acts.Clear(); foreach (var a in script) acts.Enqueue(a); act = null; away = false; seen = free = 0; next = since = stuck = 0; Touched = false; Crash = false; Windows = 0; HitohakoGuide.Now_ = null; VRCSdkControlPanel.window = null; Wipe(typeof(HitohakoUpdate)); Wipe(typeof(HitohakoLine)); VRC_SdkBuilder.ActiveBuildType = VRC_SdkBuilder.BuildType.None;
        APIUser.CurrentUser = new APIUser { id = "usr_me" }; typeof(HitohakoUpdate).GetMethod("Hook", System.Reflection.BindingFlags.Static | System.Reflection.BindingFlags.NonPublic).Invoke(null, null);
#if STAGE
        // 一回限りの台本の、本物の入口から流す。渡し方は run.sh と同じ: 計画はいつも全部、着は残り（読むだけの時は、成否が分からない着）だけ
        if (Directory.Exists("o")) Directory.Delete("o", true); foreach (var p in Plans) { Directory.CreateDirectory("o/m/" + p.set); File.Copy(p.planId + ".png", "o/m/" + p.set + "/thumb.png"); }
        File.WriteAllLines("o/sets.tsv", Plans.Select(p => string.Join("\t", p.set, p.folder.Substring(7), p.names.Last(), "Medium", "変えた所"))); File.WriteAllText("o/plans.json", "{\"plans\":[" + string.Join(",", Plans.Select(p => JsonUtility.ToJson(p))) + "]}"); var ids = Asked ?? Plans.Where(p => !Mark(p, "result") && (!read || Mark(p, "sending"))).Select(p => p.set).ToArray(); Asked = null;
        foreach (var (k, v) in new[] { ("IDS", string.Join(" ", ids)), ("SETS", "o/sets.tsv"), ("PLANS", "o/plans.json"), ("STATE", "o/m"), ("OUT", "o") }) Environment.SetEnvironmentVariable("HITOHAKO_" + k, v);
        Wipe(typeof(HitohakoStage)); if (read) HitohakoStage.Verify(); else HitohakoStage.Update(); Clock.Run(() => EditorApplication.Exited || Crash, 40000, () => { if (off != null && off[0]) File.WriteAllText("o/stop", ""); Frame(); }); if (File.Exists("o/ui.txt")) Log.AddRange(File.ReadAllLines("o/ui.txt"));
        return End = Crash ? "落ちた" : !EditorApplication.Exited ? "終わらない" : File.ReadAllText("o/end").Trim();
#else
        EditorSceneManager.OpenScene(Plans[0].scene); HitohakoUpdate.Hold(true); OpenPanel(); var rows = Plans.Select(p => new HitohakoLine.Row { Plan = p, Memo = "", Cover = p.planId + ".png" }).ToArray();
        var t = read ? HitohakoLine.Read(rows, Log.Add) : HitohakoLine.Run(rows, () => Clock.Delay(1000), DryRun, () => off != null && off[0], Log.Add, "gate.png"); Clock.Run(() => t.IsCompleted || Crash, 40000, Frame);
        return End = Crash ? "落ちた" : !t.IsCompleted ? "終わらない" : t.Exception != null ? "例外 " + t.Exception.InnerException.Message : t.Result;
#endif
    }
    static Button Main { get { var w = VRCSdkControlPanel.window; return w == null ? null : w.rootVisualElement.Q<Button>("main-action-button"); } }
    static void Frame()
    {
        EditorApplication.Tick(); var w = VRCSdkControlPanel.window; if (w != null) foreach (var e in w.rootVisualElement.All().ToArray()) e.schedule.Tick(); if (w != null) w.B.FindAvatars(); var g = HitohakoGuide.Now_; if (away && g.P == HitohakoGuide.Phase.Reading) { away = false; w.Look(true); } var m = Main;
        if (m != null && m.enabledInHierarchy && (g == null || g.P != HitohakoGuide.Phase.Yours) && ++seen > 2) Violate("本人の番でないのに押せる"); else if (m == null || !m.enabledInHierarchy) seen = 0; if (g == null || g.P != HitohakoGuide.Phase.Yours) since = Clock.Now; var kinds = w == null ? null : w.rootVisualElement.Q("platform-switcher-popup"); if (kinds == null || !kinds.enabledSelf) free = 0; else if (++free > 2) Violate("機種を選べる"); var modal = w == null ? null : w.rootVisualElement.Query<Modal>().ToList().FirstOrDefault(x => x.IsOpen);
        if (g == null || g.P != HitohakoGuide.Phase.Yours || modal != null || m != null && m.enabledInHierarchy && g.H == null) stuck = Clock.Now; else if (Clock.Now > stuck + 600) { Violate("本人の番なのに、10分たっても押せない（" + g.H + "）"); Crash = true; } if (g == null || w == null || Clock.Now < next) return; if (modal != null) { if (modal != reading) { reading = modal; opened = Clock.Now; } if (Clock.Now < opened + Slowly) return; next = Clock.Now + 2; if (act == "窓でやめる") { act = null; modal.Cancel(); } else modal.Ok(); return; }
        if (g.P == HitohakoGuide.Phase.Yours && m.enabledInHierarchy && g.H == null && (Clock.Now > since + 5 || acts.Count > 0 && acts.Peek() == "すぐ押す")) Owner(g, w, m);
    }
    static void Press(Button m) { if (m.Click()) Presses++; }
    static void Owner(HitohakoGuide g, VRCSdkControlPanel w, Button m)
    {
        act = acts.Count > 0 ? acts.Dequeue() : "押す"; next = Clock.Now + 3; var name = w.rootVisualElement.Q<VRCTextField>("content-name");
        switch (act)
        {
            case "押す": case "すぐ押す": case "窓でやめる": Press(m); break; case "場面を直して押す": EditorSceneManager.Open.Scene.isDirty = Touched = true; Press(m); break; case "場面を直す": EditorSceneManager.Open.Scene.isDirty = Touched = true; break;
            case "二度押し": Press(m); Press(m); next = Clock.Now + .1; Clock.After(.2, () => Press(m)); break;
            case "名前を書き換えて押す": name.value = "べつの名前"; Press(m); break;
            case "機種を足して押す": ((List<BuildTarget>)typeof(AvatarBuilder).GetField("_selectedBuildTargets", System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Instance).GetValue(w.B)).Add(BuildTarget.Android); Press(m); break;
            case "送った後に別のタブを見る": away = true; Press(m); break; case "別のタブを2分見てから押す": w.Look(true); next = Clock.Now + 121; Clock.After(120, () => { w.Look(false); }); break;
            case "あとにする": g.Later = true; break; case "案内を閉じる": g.Dead = true; break; case "SDK の窓を閉じる": w.Dead = true; VRCSdkControlPanel.window = null; break;
            case "タブを替えて押す": w.B.Build(w.rootVisualElement); next = Clock.Now; act = null; break; // 作り直された画面で、押せるようになった所で次の1手
            case "色を直して押す": File.AppendAllText(g.Row.Plan.folder + "/a.mat", "直した"); Press(m); break;
            case "1時間おいて押す": next = Clock.Now + 3600; acts.Enqueue("押す"); break;
            case "ID が消える": EditorSceneManager.Open.Parts.OfType<PipelineManager>().Single().blueprintId = ""; Clock.After(Quick ? .01 : .3, () => Press(m)); break;
            default: faults.Add(act); Press(m); break; // VRChat の側と、書き出しの出来事
        }
    }
    public static string Fresh(UpdatePlan p) { if (!Server.TryGetValue(p.id, out var s)) return "無い"; return s.Files.Count == 2 ? "前のまま" : s.Files.Count == 3 && s.Name == p.names.Last() && s.About == (Own ?? p.names.Last()) && s.Cover == "cover " + p.planId ? "新しい" : "おかしい"; } public static bool Mark(UpdatePlan p, string n) { return File.Exists(Path.Combine(p.state, p.planId, n)); } public static string Result(UpdatePlan p) { return Mark(p, "result") ? File.ReadAllText(Path.Combine(p.state, p.planId, "result")).Split('\t')[0] : ""; }
    public static string All() { return string.Join("、", Plans.Select(Fresh)); }
    public static void PutBack() { foreach (var p in Plans.Where(p => !Mark(p, "sending") || Result(p) == "unchanged")) File.WriteAllText(p.scene, p.folder + "\n"); } // 回と回の間に、起動の台本（run.sh）が、送っていない体の場面を検査した時の中身へ戻す
}
static class T
{
    static bool failed; static int count; static void Ok(string name, bool ok, string got = "") { count++; if (ok) Console.WriteLine("ok   " + name); else { failed = true; Console.WriteLine("FAIL " + name + " → " + got + " / 終わり=" + World.End + " / " + World.All() + " / 送った=" + World.Puts.Count + " / 押した=" + World.Presses + " / " + string.Join("、", World.Wrongs.Concat(Debug.Errors).Distinct().Take(5))); foreach (var l in World.Log.Skip(Math.Max(0, World.Log.Count - 14))) Console.WriteLine("       " + l); } }
    // どんな時も守る事
    static string Safe()
    {
        if (World.Wrongs.Count != 0) return World.Wrongs[0]; if (World.Server.Count != World.Before) return "アバターの数が変わった"; foreach (var p in World.Plans) if (World.Puts.Count(i => i == p.id) > 1) return "1つの計画で2回送った"; if (World.Puts.Any(i => World.Plans.All(p => p.id != i))) return "ほかのアバターへ送った"; if (World.Puts.Count > World.Presses) return "本人が押していないのに送った"; if (World.Agreed < World.Puts.Count) return "本人が OK していないのに送った";
        if (World.Dialogs.Count != 0) return "本人の画面に、知らない窓が出た: " + World.Dialogs[0];
        foreach (var a in World.Allowed) if (World.Server.TryGetValue(a.Key, out var at) && !a.Value.Contains(at.Name)) return "名前がおかしい " + at.Name; foreach (var p in World.Plans) { if (World.Result(p) == "ok" && World.Fresh(p) != "新しい") return "更新できたと言ったが、違う"; if (World.Result(p) == "unchanged" && World.Puts.Contains(p.id)) return "前のままと言ったが、送った"; } if (World.End == "終わらない" || World.End.StartsWith("例外")) return World.End;
        var unsure = World.Plans.Any(p => World.Mark(p, "sending") && !World.Mark(p, "result")); if (unsure != (World.End.StartsWith("要確認") || World.End == "落ちた") && !(unsure && World.End.StartsWith("failed: 前の送信の結果"))) return "成否が分からない体の知らせ方が違う"; return null;
    }
    static void Case(string name, string[] script, string end, string all, Func<bool> more = null, Action before = null) { World.New(); before?.Invoke(); var e = World.Session(script); var s = Safe(); Ok(name, e.StartsWith(end) && World.All() == all && s == null && (more == null || more()), s ?? "思った終わり方は " + end + " " + all); }
    static string[] A(params string[] s) { return s; }
    static void Examples()
    {
        const string N = "新しい", O = "前のまま"; string n3 = N + "、" + N + "、" + N, o3 = O + "、" + O + "、" + O, n1 = N + "、" + O + "、" + O; Func<string, bool> said = s => World.Log.Any(l => l.Contains(s));
        Case("6体とも2回ずつ押した（ここでは3体）: 同じ ID で中身だけ新しい。数は前と同じ", A(), "ok 更新した 3体", n3, () => World.Presses == 3 && World.Agreed == 3 && World.Dry == 3 && World.Pictures == 1 && World.Log.Count(l => l.Contains("中身は書き出した物と同じ")) == 3);
        Case("本人を呼ぶ前に、全部の体で書き出しの試しが済んでいる", A("あとにする"), "later", o3, () => World.Dry == 3 && World.Presses == 0 && World.Log.FindIndex(l => l.StartsWith("本人の操作待ち")) > World.Log.FindLastIndex(l => l.StartsWith("ご本人を呼ぶ前の確かめ")));
        Case("2体目の窓を × で閉じた: 何も送らない。2体目の番のまま、もう一度押せる", A("押す", "窓でやめる"), "ok", n3, () => World.Presses == 4 && World.Agreed == 3); Case("1体目の後に「閉じて、あとにする」: 1体目だけ新しい", A("押す", "あとにする"), "later", n1);
        World.New(); World.Session(A("押す", "あとにする")); World.Session(A()); Ok("次に開くと2体目から。案内には、済んだ体も「済み」で並ぶ", World.End.StartsWith("ok 更新した 2体") && World.All() == n3 && Safe() == null && World.Puts.Count == 3 && string.Join("、", HitohakoGuide.Shown) == "paa1 済み cover paa1、pbb2 cover pbb2、pcc3 cover pcc3", Safe() ?? string.Join("、", HitohakoGuide.Shown));
#if STAGE
        foreach (var asked in new[] { A("tAa1", "tBb2", "tCc3"), A("tCc3"), A("tBb2") }) { World.New(); World.Session(A("押す", "あとにする")); World.Asked = asked; World.Session(A()); Ok("頼まれた着（" + string.Join(" ", asked) + "）が、印から見た残りと違う: 始めない", World.End.StartsWith("failed: ") && World.End.Contains("頼まれた着が、送信の印から見た残りと合わない") && World.Puts.Count == 1 && Safe() == null, Safe()); }
#endif
        World.New(); World.Session(A("押す", "押す", "落ちる")); var died = Safe() == null && World.End == "落ちた"; World.Session(A()); var held = World.End.StartsWith("failed: 前の送信の結果") && World.Puts.Count == 3; World.Session(A(), true); Ok("3体目の送信中に Unity が落ちた: 次は読むだけ。言い切れたら済み", died && held && World.End.StartsWith("ok 読んで確かめた") && World.All() == n3 && World.Result(World.Plans[2]) == "ok" && World.Puts.Count == 3, World.End);
        Case("本人が説明を書き換えていた: その文のまま", A(), "ok", n3, () => World.Presses == 3, () => { World.Own = "自分で書いた説明"; foreach (var p in World.Plans) World.Server[p.id].About = World.Own; });
        Case("素早く2回押した: 2回目は効かない", A("二度押し"), "ok", n3, () => World.Presses == 3); Case("名前を別の物に書き換えて押した: 書き出しの前に止まり、用意し直す", A("名前を書き換えて押す"), "ok", n3, () => said("書き出しの前に止めました: 名前が、決めた物と違う") && World.Presses == 4);
        Case("1体目は更新できたが、2体目の間に26版の版が動いた: 2体目は要確認。3体目は送らない", A("押す", "ほかが動く"), "要確認", N + "、" + N + "、" + O); Case("1体目を更新した後、その時刻だけが動いた: 2体目の判定に響かない", A("押す", "前の体が動く"), "ok", n3, () => said("（この回に更新する物の、版か時刻だけの動き 2）"));
        Case("書き出した物と違う中身が VRChat にあった: 要確認。次は送らない", A("違う物が届く"), "要確認", n1, () => said("書き出した物と違う中身")); Case("計画の ID が取り違え: 名前が台帳と違うので、本人を呼ぶ前に止まる", A(), "failed: ひとはこ Aa1 v2 を送れない（更新先の名前が", o3, () => World.Presses == 0, () => { var a = World.Plans[0].id; World.Plans[0].id = World.Plans[1].id; World.Plans[1].id = a; });
        Case("途中で切れて、名前と表紙だけが変わった: 要確認で全部止まる", A("名前だけ届く"), "要確認", o3); Case("VRChat に断られて、何も変わっていない: 前のまま。全部止まる", A("断られる"), "failed: 「ひとはこ Aa1 v2」は更新されていない", o3); Case("届いたが返事が無い: 読んで、更新できたと決める", A("返事が無い"), "ok", n3); Case("成功と言ったが中身が前のまま: 要確認", A("成功と言うが届かない"), "要確認", o3);
        Case("遅れて届いた: 90秒まで読み直して、更新できたと決める", A("遅れて届く"), "ok", n3); Case("終わりの知らせが無い: 30分で全部止める", A("押す", "返らない"), "要確認 「ひとはこ Bb2 v2」が、30分たっても終わらない", n1); Case("書き出しに失敗: まだ送っていない。同じ体の番のまま", A("書き出し失敗"), "ok", n3, () => World.Presses == 4); Case("書き出せたが大きすぎて送れない: まだ送っていない。同じ体の番のまま", A("大きすぎる"), "ok", n3, () => World.Presses == 4);
        Case("書き出しが場面のファイルに書き足しても、失敗の後にもう一度押せる", A("書き出し失敗"), "ok", n3, null, () => World.SceneGrows = true); Case("待っている間に色を直して押した: 送らない。直したままなら、本人の番には戻さず終わる", A("色を直して押す"), "failed: 「ひとはこ Aa1 v2」を用意できない（検査の後に", o3); Case("何かの拍子に機種が2つになって押した: 書き出しの前に止まり、直らないので終わる", A("機種を足して押す"), "failed: 「ひとはこ Aa1 v2」を用意できない（機種が Windows だけでない）", o3, () => World.Presses == 1 && World.Exports == 3);
        foreach (var grows in new[] { false, true }) Case("書き出しに失敗した直後に、本人が場面を直して保存した" + (grows ? "（書き出しも場面に書き足す）" : "") + ": 検査した物ではないので、送らずに終わる", A("書き出し失敗の後に直して保存"), "failed: 「ひとはこ Aa1 v2」を用意できない（検査の後に", o3, () => World.Presses == 1, () => World.SceneGrows = grows);
        Case("待っている間に場面を直して押した: 送らずに、場面を元へ戻して用意し直す", A("場面を直して押す"), "ok", n3, () => said("書き出しの前に止めました: 用意した後に、場面が直されている") && World.Presses == 4); Case("待っている間に場面を直しただけ: 押す前に、用意し直す", A("押す", "場面を直す"), "ok", n3, () => said("書き出しの前に止めました: 用意した後に、場面が直されている") && World.Presses == 3); Case("番が来てすぐ押した", A("すぐ押す", "すぐ押す", "すぐ押す"), "ok", n3);
        Case("タブを替えて戻ってから押した: 名前と表紙は入れ直されている", A("タブを替えて押す"), "ok", n3); Case("1時間たってから押した", A("1時間おいて押す"), "ok", n3); Case("送った後に、SDK の別のタブを見たままだった: 次の体の用意で Builder に戻る", A("送った後に別のタブを見る"), "ok", n3); Case("番の間に、別のタブを2分見て戻った: 用意し直さず、そのまま押せる", A("別のタブを2分見てから押す"), "ok", n3, () => World.Presses == 3 && World.Log.Count(l => l.StartsWith("用意しています")) == 3); Case("案内を閉じた: 残りを送らずに終わる", A("押す", "案内を閉じる"), "later", n1); Case("SDK の窓を閉じた: 残りを送らずに終わる", A("SDK の窓を閉じる"), "later", o3);
        Case("場面の ID が消えた: 押せなくなり、用意し直す。新しい予約はしない", A("ID が消える"), "ok", n3, () => World.Presses == 3 && World.Reserved == 0 && said("書き出しの前に止めました: 場面の ID が外れている")); Case("場面の ID が消えたのと同時に押された: SDK が予約した物だけが消え、元の6体は減らない。用意し直す", A("ID が消える"), "ok", n3, () => World.Presses == 4 && World.Reserved == 1, () => World.Quick = true); Case("5回続けて使えなかった: 全部止める", Enumerable.Repeat("名前を書き換えて押す", 9).ToArray(), "failed: 「ひとはこ Aa1 v2」の用意が、5回続けて使えなかった", o3, () => World.Presses == 5);
        Case("控えの md5 が読めない: ファイルが新しい事だけで決めて、そう書く", A(), "ok", n3, () => World.Log.Count(l => l.Contains("md5 は比べられなかった")) == 3, () => World.NoPrint = true); Case("検査に落ちる体がある: 本人を呼ばない", A(), "failed: ひとはこ Bb2 v2 を送れない（この版の検査に不合格", o3, () => World.Presses == 0, () => World.Bad = "Bb2"); Case("検査のたびに中身が変わる体がある: 本人を呼ばない", A(), "failed: 検査をやり直すと、ひとはこ Cc3 v2", o3, () => World.Presses == 0, () => World.Restless = true);
        foreach (var (what, f) in new (string, Action<Remote>)[] { ("公開になっている", r => r.Release = "public"), ("作者が違う", r => r.Author = "usr_x"), ("予約だけ", r => r.Pending = true), ("SDK の知らない種類のファイルがある（送ると名前だけ変わって止まる）", r => r.Variant = "security"), ("ファイルが無い", r => r.FileId = "") }) Case("3体目の更新先が、" + what + ": 1体も送らない", A(), "failed: ひとはこ Cc3 v2 を送れない", o3, () => World.Presses == 0, () => f(World.Server[World.Plans[2].id])); Case("3体目を VRChat で消していた: 1体も送らない。新しくは作らない", A(), "failed: ひとはこ Cc3 v2 を送れない（更新先のアバターが VRChat に無い", O + "、" + O + "、無い", () => World.Presses == 0 && World.Reserved == 0, () => World.Server.Remove(World.Plans[2].id));
        Case("計画どうしで同じ番号: 始めない", A(), "failed: 計画どうしで、同じ物を指している", o3, null, () => World.Plans[1].planId = World.Plans[0].planId); var off = new[] { false }; World.New(); World.Session(A("押す", "あとにする"), false, null); Ok("本人の番は、着ごとに1回だけ数える", World.Log.Count(l => l.StartsWith("本人の操作待ち: 「") && l.Contains("の番です")) == 2);
    }
    // 押した後、権利の確認の窓が3分前後も遅れて出た（SDK の通信は30秒で切れるので、本物では起きない）: 用意し直している間に OK されても、番の外では書き出さない。二重にも送らない
    static void Late(int part, int parts)
    {
        for (var k = part; k < 3 * 41; k += parts) { World.New(); World.Slow = 172000 + k / 3 * 1000; World.Slowly = new[] { 0, 5, 40 }[k % 3]; World.Session(A("押す", "窓が遅い")); var bad = Safe() ?? (World.Slow >= 180000 || World.End.StartsWith("ok") && World.All() == "新しい、新しい、新しい" ? null : "終わり方が違う"); if (bad != null) { Ok("権利の確認の窓が " + World.Slow + " ミリ秒後に出て、読むのに " + World.Slowly + "秒", false, bad); return; } }
    }
    // 出来事の並び。どの順でも Safe() を守り、終わる
    static readonly string[] Acts = { "押す", "窓でやめる", "書き出し失敗", "名前を書き換えて押す", "断られる", "名前だけ届く", "返事が無い", "成功と言うが届かない", "返らない", "違う物が届く", "ほかが動く", "前の体が動く", "遅れて届く", "あとにする", "SDK の窓を閉じる", "タブを替えて押す", "二度押し", "落ちる", "ID が消える", "大きすぎる", "場面を直して押す", "場面を直す", "すぐ押す", "窓が遅い", "送った後に別のタブを見る", "書き出し失敗の後に直して保存" };
    static void Every(int part, int parts)
    {
        var depth = int.Parse(Environment.GetEnvironmentVariable("DEPTH") ?? "2"); var n = 0; var sent = 0; var spent = Environment.GetEnvironmentVariable("SPENT") == null ? null : new Dictionary<string, long>(); var watch = System.Diagnostics.Stopwatch.StartNew(); var total = (int)Math.Pow(Acts.Length, depth); string bad = null; var rest = new Random(part); var more = int.Parse(Environment.GetEnvironmentVariable("MORE") ?? "3000") / parts;
        for (var k = part; k < total + more * parts && bad == null; k += parts)
        {
            var s = new List<string>(); if (k < total) for (int i = 0, v = k; i < depth; i++, v /= Acts.Length) s.Add(Acts[v % Acts.Length]); else for (var i = 0; i < 7; i++) s.Add(Acts[rest.Next(3) == 0 ? rest.Next(Acts.Length) : rest.Next(5) == 0 ? 11 : rest.Next(4)]); // 長い並びは、進む物を多めに選ぶ
            World.New(); World.Session(s.ToArray()); bad = Safe(); n++; for (var again = 0; again < 2 && bad == null; again++) { var unsure = World.Plans.Any(p => World.Mark(p, "sending") && !World.Mark(p, "result")); var puts = World.Puts.Count; World.PutBack(); World.Session(s.Skip(again + 1).ToArray(), unsure); bad = Safe(); if (bad == null && unsure && World.Puts.Count != puts) bad = "成否が分からない間に送った"; } // 続けて2回、開き直す
            sent += World.Puts.Count; if (spent != null) { foreach (var x in s.Distinct()) { spent.TryGetValue(x, out var v0); spent[x] = v0 + watch.ElapsedMilliseconds; } watch.Restart(); } if (bad != null) { failed = true; Ok("並び " + string.Join(" → ", s), false, bad); }
        }
        if (spent != null) foreach (var x in spent.OrderByDescending(x => x.Value)) Console.WriteLine("  時間 " + x.Key + " " + x.Value + "ms"); Console.WriteLine("並び " + n + " 通り、送信 " + sent + " 回");
    }
    static int Main(string[] a) { var part = int.Parse(a[0]); if (part == 0) { Examples(); Console.WriteLine("例 " + count + " 件"); } World.Fast = true; Late(part, int.Parse(a[1])); Every(part, int.Parse(a[1])); return failed ? 1 : 0; }
}
