// BOXP-1409 CD-11（追加の1回だけ）: 「おかえりの一室」を、本人のログインのまま新規・非公開で送る。oneshot/run.sh が一時的にプロジェクトへ置き、終わったら消す。
// 仕様: Obsidian vault Projects/kohako-vrchat-companion/okaeri-room-upload-spec.md
// - ログイン・権利の確認の窓・公開設定の操作はしない（SDK の公開 API BuildAndUpload が出す窓を、本人が画面で判断する）。
// - 送信を始める直前に「sending」を残す。それがある間、この道具は二度と送らない（Verify は読むだけ）。
// - 書き出すのは決めた文だけ。作者の名前・メール・認証情報は書かない。
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Reflection; using System.Text; using System.Text.RegularExpressions; using System.Threading.Tasks;
using UnityEditor; using UnityEditor.SceneManagement; using UnityEngine;
using VRC.Core; using VRC.SDK3.Editor; using VRC.SDKBase.Editor.Api;

public static class OkaeriUpload
{
    const string K = "okaeri.", Scene = "Assets/KohakoRoom/KohakoRoom.unity", WorldName = "おかえりの一室";
    const BindingFlags Any = BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Static | BindingFlags.Instance;
    static double t0; static int phase; static bool over, told; static Task task; static EditorWindow panel;

    static string Env(string n) { return Environment.GetEnvironmentVariable("OKAERI_" + n); }
    static void Say(string s) { File.AppendAllText(Path.Combine(Env("OUT"), "ui.txt"), s.Replace("\n", " ") + "\n"); }
    static string Why(Exception e)
    {
        while (e is AggregateException && e.InnerException != null) e = e.InnerException;
        var text = e.Message ?? ""; var checks = e as VRC.SDKBase.Editor.ValidationException; if (checks != null && checks.Errors != null) text += ": " + string.Join(" / ", checks.Errors); // SDK の検査で止まった時は、どの検査か
        var m = Regex.Replace(text, @"[\w.+-]+@[\w.-]+|authcookie\S*|https?://\S+|[A-Za-z0-9+/=_]{40,}", "<…>").Replace("\n", " ");
        return e.GetType().Name + ": " + (m.Length > 200 ? m.Substring(0, 200) : m);
    }
    static Type Find(string n)
    {
        return AppDomain.CurrentDomain.GetAssemblies().Select(a => a.GetType(n)).FirstOrDefault(x => x != null)
            ?? AppDomain.CurrentDomain.GetAssemblies().Where(a => a.GetName().Name.StartsWith("VRC")).SelectMany(a => { try { return a.GetTypes(); } catch (ReflectionTypeLoadException e) { return e.Types.Where(t => t != null); } }).FirstOrDefault(t => t.Name == n);
    }
    // 途中で落ちても残るよう、ディスクまで書き切る
    static void Mark(string name, string text)
    {
        using (var f = new FileStream(Path.Combine(Env("STATE"), name), FileMode.CreateNew)) { var b = Encoding.UTF8.GetBytes(text + "\n"); f.Write(b, 0, b.Length); f.Flush(true); }
    }

    public static void Room() { Begin("room"); }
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
        if (over) return; over = true; var job = SessionState.GetString(K + "job", ""); SessionState.SetString(K + "job", "");
        File.WriteAllText(Path.Combine(Env("OUT"), job == "room" ? "room.end" : "gui.end"), result + "\n"); EditorApplication.Exit(0);
    }
    static void Tick()
    {
        if (over || EditorApplication.isCompiling || EditorApplication.isUpdating) return;
        try { if (SessionState.GetString(K + "job", "") == "room") TickRoom(); else TickPanel(SessionState.GetString(K + "job", "") == "verify"); }
        catch (Exception e) { End("failed: " + Why(e)); }
    }

    // ---- 組み立て（画面なし）。本人と同じメニューを押し、欠けた所が無いことを見る（BOXP-1401 の検査と同じ見方）
    static void TickRoom()
    {
        if (phase == 0)
        {
            if (Since < 3) return;
            if (File.Exists(Scene)) AssetDatabase.DeleteAsset(Scene); // 前の回の作りかけ（送る前だけ通る）
            if (!EditorApplication.ExecuteMenuItem("Kohako/おかえりの一室を作る") || !File.Exists(Scene)) { End("failed: 部屋ができない"); return; }
            Next(); return;
        }
        if (Since < 5) return;
        EditorSceneManager.OpenScene(Scene); var bad = 0; var udon = 0;
        foreach (var g in Resources.FindObjectsOfTypeAll<GameObject>().Where(g => g.scene.IsValid())) bad += GameObjectUtility.GetMonoBehavioursWithMissingScriptCount(g);
        foreach (var u in UnityEngine.Object.FindObjectsOfType<VRC.Udon.UdonBehaviour>(true)) { udon++; if (u.programSource == null || u.programSource.SerializedProgramAsset == null || u.programSource.SerializedProgramAsset.RetrieveProgram() == null) bad++; }
        foreach (var r in UnityEngine.Object.FindObjectsOfType<Renderer>(true)) foreach (var m in r.sharedMaterials) if (m != null && (m.name.StartsWith("Kohako_") || m.name.StartsWith("Sign_")) && m.mainTexture == null) bad++;
        Say("部屋を組み立てました。動く部品 " + udon + "、欠けた所 " + bad); End(bad == 0 && udon > 0 ? "ok" : "failed: 欠けた所がある");
    }

    // ---- 画面あり
    static void TickPanel(bool verify)
    {
        if (phase == 0)
        {
            if (Since < 5) return;
            if (SessionState.GetBool(K + "called", false)) { End("failed: 途中で Unity が読み直しをした"); return; }
            Say("Unity が開きました。描画=" + SystemInfo.graphicsDeviceName);
            EditorSceneManager.OpenScene(Scene); Pipeline();
            var L = Find("UpdateLayers"); // SDK の「Setup Layers」「Setup Collision Matrix」と同じ
            if (!(bool)L.GetMethod("AreLayersSetup", Any).Invoke(null, null)) L.GetMethod("SetupEditorLayers", Any).Invoke(null, null);
            if (!(bool)L.GetMethod("IsCollisionLayerMatrixSetup", Any).Invoke(null, null)) L.GetMethod("SetupCollisionLayerMatrix", Any).Invoke(null, null);
            panel = EditorWindow.GetWindow(typeof(VRCSdkControlPanel), false, "VRChat SDK"); panel.Show(); panel.position = new Rect(80, 50, 640, 780); panel.Focus(); Next();
        }
        else if (phase == 1)
        {
            if (!APIUser.IsLoggedIn || APIUser.CurrentUser == null) { if (Since > 60 && !told) { told = true; Say("本人の操作待ち: VRChat のログインが切れています。Unity の「VRChat SDK」の窓でログインしてください"); } return; }
            if (!told) { told = true; t0 = EditorApplication.timeSinceStartup; } // パネルが Builder の画面を作り終えるまで少し待つ
            if (Since < 15) return;
            Say("本人のログインで開けました"); task = verify ? Reread(File.ReadAllText(Path.Combine(Env("STATE"), "sending")).Trim()) : Send(); Next();
        }
        else if (task.IsCompleted) { if (task.IsFaulted || task.IsCanceled) End("failed: " + (task.Exception == null ? "取り消し" : Why(task.Exception))); }
    }

    static PipelineManager Pipeline()
    {
        var all = Resources.FindObjectsOfTypeAll<PipelineManager>().Where(p => p.gameObject.scene.IsValid()).ToArray();
        if (all.Length != 1) throw new Exception("PipelineManager が1つでない"); return all[0];
    }
    static async Task<List<ApiWorld>> Mine()
    {
        var found = new Dictionary<string, ApiWorld>(); ApiCache.Clear();
        for (int page = 0, offset = 0; page < 50; page++)
        {
            var got = new TaskCompletionSource<List<ApiWorld>>();
            ApiWorld.FetchList(o => got.TrySetResult(o.ToList()), e => got.TrySetException(new Exception("自分のワールドの一覧を読めない")), "updated", ApiWorld.SortOwnership.Mine, ApiWorld.SortOrder.Descending, offset, 20, "", null, null, null, null, "", ApiWorld.ReleaseStatus.All, null, null, true, false);
            if (await Task.WhenAny(got.Task, Task.Delay(60000)) != got.Task) throw new Exception("自分のワールドの一覧が返らない");
            var list = await got.Task; if (list.Count == 0) return found.Values.ToList();
            offset += list.Count; var before = found.Count; foreach (var w in list) found[w.id] = w;
            if (found.Count == before) throw new Exception("一覧の続きが進まない");
        }
        throw new Exception("一覧が長すぎる");
    }

    static async Task Send()
    {
        var me = APIUser.CurrentUser; var pipeline = Pipeline();
        if (File.Exists(Path.Combine(Env("STATE"), "sending")) || File.Exists(Path.Combine(Env("STATE"), "sent"))) { End("failed: 送信の印が残っている"); return; }
        if (!string.IsNullOrWhiteSpace(pipeline.blueprintId)) { End("failed: シーンに既存の ID がある"); return; }
        if (!me.canPublishWorlds) { End("failed: このアカウントはまだワールドを送れない"); return; }
        if ((await VRCApi.GetAvatar(Env("AVATAR"), true)).AuthorId != me.id) { End("failed: 本人のアバターと作者が違うアカウント"); return; }
        var mine = await Mine(); var same = mine.Count(w => w.name == WorldName);
        Say("照合: 本人のアカウント、送る権限あり、自分のワールド " + mine.Count + "件、同じ名前 " + same + "件"); if (same != 0) { End("failed: 同じ名前のワールドがもうある"); return; }
        if (!VRCSdkControlPanel.TryGetBuilder<IVRCSdkWorldBuilderApi>(out var builder)) { End("failed: SDK の送信の入口が取れない"); return; }

        var guard = new IdGuard(builder, () => pipeline.blueprintId);
        var agreed = false; var sending = false; AgreeWatch watch = null;
        builder.OnSdkBuildStart += (s, e) => { watch?.Stop(); guard.Check(); if (!agreed) Say("権利の確認が済みました。書き出しています"); agreed = true; };
        builder.OnSdkUploadStart += (s, e) => { guard.Check(); Mark("sending", pipeline.blueprintId); sending = true; Say("送信を始めました"); }; // 印を残せなければ例外で送信が止まる
        var world = new VRCWorld { Name = WorldName, Description = "", Tags = new List<string> { "ai_assets", "ai_code" }, Capacity = 32, RecommendedCapacity = 16 };
        panel.Focus(); SessionState.SetBool(K + "called", true);
        watch = AgreeWatch.Start(me.id, me.displayName, me.username);
        try
        {
            await guard.Hold(() => { VRC.SDKBase.Editor.VRC_SdkBuilder.ActiveBuildType = VRC.SDKBase.Editor.VRC_SdkBuilder.BuildType.Publish; return builder.BuildAndUpload(world, thumbnailPath: Env("THUMB")); }, () => agreed, // 送る種類の指定も公式のボタンと同じ
                () => Say("新しい ID が付いたままなのを確かめました。本人の操作待ち: 「Copyright ownership agreement」の窓を読んで、よければ OK を押してください"));
        }
        catch (Exception e)
        {
            var why = watch.Stop(); if (!sending) { End("failed: 送信の前に止まった（" + Why(e) + "）" + (e is VRC.SDKBase.Editor.OwnershipException && e.Message.StartsWith("Failed to agree") ? "。" + why : "")); return; }
            Say("送信中に止まりました（" + Why(e) + "）。サーバーを読みます");
        }
        watch.Stop(); if (!sending) { End("failed: 送信が始まらなかった"); return; }
        await Reread(pipeline.blueprintId);
    }

    // 読むだけ。あれば「送信済み」にし、無いと言い切れる時だけ「送信中」の印を外す
    static async Task Reread(string id)
    {
        if (!Regex.IsMatch(id, "^wrld_[0-9a-f-]{36}$")) { End("failed: 印の ID が読めない"); return; }
        var world = new VRCWorld(); var exists = true;
        try { world = await VRCApi.GetWorld(id, true); } catch (ApiErrorException e) when (e.StatusCode == System.Net.HttpStatusCode.NotFound) { exists = false; }
        var mine = await Mine(); var same = mine.Count(w => w.name == WorldName);
        if (!exists)
        {
            if (same != 0 || mine.Any(w => w.id == id)) { End("failed: ID は無いが、同じ名前のワールドがある"); return; }
            File.Move(Path.Combine(Env("STATE"), "sending"), Path.Combine(Env("OUT"), "sending.absent")); End("failed: サーバーに無い（送信は成立していない）"); return;
        }
        var author = world.AuthorId == APIUser.CurrentUser.id; var line = id + " 作者=" + (author ? "本人" : "違う") + " 公開設定=" + world.ReleaseStatus + " 同じ名前=" + same + "件 版=" + world.Version;
        Mark("sent", line); var p = Pipeline(); p.blueprintId = id; EditorUtility.SetDirty(p); EditorSceneManager.MarkSceneDirty(p.gameObject.scene); EditorSceneManager.SaveScene(p.gameObject.scene);
        End((author && world.ReleaseStatus == "private" && same == 1 ? "ok " : "要確認 ") + line);
    }
}

// TD-09: SDK の画面は1秒ごとにシーンの ID を見て、VRChat に無い ID なら消す。新しい ID はまだ VRChat に無いので、窓を待つ間に消され、空の ID で同意を登録して断られていた。
// 公式の Build & Publish ボタンと同じく、送る前に画面を止める（UiEnabled = false）。それでも ID が変わったら、送らずに止める。
public class IdGuard
{
    public static double Second = 1; // 試験では縮める
    readonly object builder; readonly Func<string> read; readonly PropertyInfo ui; string id;
    public IdGuard(object builder, Func<string> read)
    {
        this.builder = builder; this.read = read;
        for (var t = builder.GetType(); t != null && ui == null; t = t.BaseType) ui = t.GetProperty("UiEnabled", BindingFlags.NonPublic | BindingFlags.Instance | BindingFlags.DeclaredOnly);
        if (ui == null || ui.PropertyType != typeof(bool)) throw new Exception("SDK の画面を止める所が見つからない");
    }
    bool Live { get { return (bool)ui.GetValue(builder); } }
    static Task Wait(double s) { return Task.Delay(TimeSpan.FromSeconds(s * Second)); }
    public void Check() { if (id == null || read() != id) throw new Exception("新しい ID が途中で変わった"); }
    // send を始め、本人が OK を押す（agreed）まで ID を見張る。20秒残っていたら ready を1回呼ぶ
    public async Task Hold(Func<Task> send, Func<bool> agreed, Action ready)
    {
        for (var n = 0; !Live; n++) { if (n >= 60) throw new Exception("SDK の画面の用意が終わらない"); await Wait(1); } // 読み込みの途中で止めると、後で動き出してしまう
        if (!string.IsNullOrWhiteSpace(read())) throw new Exception("送る前のシーンに ID がある");
        ui.SetValue(builder, false); if (Live) throw new Exception("SDK の画面が止まらない");
        var up = send(); if (up.IsFaulted) await up;
        id = read(); if (!Regex.IsMatch(id ?? "", "^wrld_[0-9a-f-]{36}$")) throw new Exception("新しい ID が付かない");
        for (var n = 1; !up.IsCompleted && !agreed(); n++)
        {
            await Task.WhenAny(up, Wait(1)); if (up.IsCompleted || agreed()) break;
            Check(); if (n == 20) ready();
        }
        await up;
    }
}

// TD-04・TD-05: 本人が OK を押した後、SDK が同意を VRChat へ登録する所で失敗した理由を、決めた分類と、伏せた理由の文だけにする（仕様「同意の登録が失敗した時の記録」）。
// SDK の公開の受け口で受けるだけで、窓と登録には手を加えない。受けた記録そのものと返事の全体は、ここで捨てる（Unity のログにも Loki にも出さない）。
public class AgreeWatch : ILoggerReceiver
{
    const string Done = "Request finished - result: ", Hidden = "\u0001"; enum From { Other, Request, Agree }
    static readonly FieldInfo Receiver = typeof(VRC.Core.Logger).GetField("_assignedLoggerReceiver", BindingFlags.NonPublic | BindingFlags.Static);
    readonly bool wasOn = VRC.Core.Logger.CategoryIsEnabled(API.LOG_CATEGORY); readonly ILoggerReceiver before = Receiver == null ? null : Receiver.GetValue(null) as ILoggerReceiver; readonly object gate = new object();
    DateTime asked; string sent, wrong = "", net = "", type, said; string[] hide; bool timeout, unsent, read, stopped; int status; string verdict;

    // hide: 本人の ID・名前（理由の文に出たら伏せる）
    public static AgreeWatch Start(params string[] hide) { var w = new AgreeWatch { hide = hide }; VRC.Core.Logger.AssignLoggerProvider(w); VRC.Core.Logger.EnableCategory(API.LOG_CATEGORY); return w; }
    public string Stop()
    {
        lock (gate)
        {
            if (stopped) return verdict; stopped = true; VRC.Core.Logger.AssignLoggerProvider(before); if (!wasOn) VRC.Core.Logger.DisableCategory(API.LOG_CATEGORY);
            return verdict = "同意の登録: " + Reason() + (said == null ? "" : "、理由の文" + said) + (sent == null ? "" : "、" + (int)(DateTime.UtcNow - asked).TotalSeconds + "秒");
        }
    }
    string Reason()
    {
        if (sent == null) return "登録の要求が出ていない";
        if (timeout) return "時間切れ";
        if (unsent) return "つながらない" + (net == "" ? "" : "（" + net + "）");
        if (status >= 300)
            return (status == 401 ? "ログインが無効" : status == 403 ? "許可されない" : status == 404 ? "対象が見つからない" : status == 422 ? "内容の審査で断られた" : status == 429 ? "回数の制限" : status >= 500 ? "VRChat 側の不調" : "要求が受け付けられない") + "（" + status + "）";
        if (status >= 200 && type != null) return "返事が読めない";
        if (wrong != "") return "返事が合わない（" + wrong + "）";
        return "分類できない（" + (type ?? "記録なし") + "）";
    }
    // 記録には要求の番号が無いので、書いた処理で見分ける。同意の型を送る要求と Agree だけを数え、同時に走る別の要求は混ぜない
    static From Who()
    {
        foreach (var f in new System.Diagnostics.StackTrace(false).GetFrames())
        {
            var m = f.GetMethod(); var t = m == null ? null : m.DeclaringType; if (t == null) continue;
            var outer = t.DeclaringType ?? t; if (outer == typeof(AgreeWatch) || outer == typeof(VRC.Core.Logger)) continue;
            if (outer.FullName == "VRC.SDKBase.VRCCopyrightAgreement" && t.Name.StartsWith("<Agree>")) return From.Agree;
            if (outer.FullName == "VRC.SDKBase.Editor.Api.VRCApi" && t.Name.StartsWith("<MakeRequestWithResponse>") && t.IsGenericType && t.GetGenericArguments()[0].FullName == "VRC.SDKBase.Editor.Api.VRCAgreement") return From.Request;
            return From.Other;
        }
        return From.Other;
    }
    static string Field(string json, string name) { var m = Regex.Match(json, "\"" + name + "\"\\s*:\\s*\"?([^\",}]*)"); return m.Success ? m.Groups[1].Value : null; }
    // 理由の文: 知っている秘密を伏せた後、英字の語・4桁までの数字・記号だけを通す。1行、160字まで
    string Clean(string s)
    {
        s = (s ?? "").Replace(Hidden, " ");
        foreach (var h in hide) if (!string.IsNullOrWhiteSpace(h)) s = Regex.Replace(s, Regex.Escape(h), Hidden, RegexOptions.IgnoreCase);
        s = Regex.Replace(s, @"[a-z]+://\S+|\S+@\S+|\bBearer\s+\S+|\w*(?:auth|cookie|token|secret|password)\w*\s*=\s*\S+|\b\d+(?:\.\d+){3}\b|\b[0-9a-f]*:[0-9a-f:]{6,}", Hidden, RegexOptions.IgnoreCase);
        s = Regex.Replace(s, @"[^\s\u0001""`.,:;!?()\[\]{}<>=/\\|]+", m => Regex.IsMatch(m.Value, @"^(?:'?(?:[A-Za-z]{1,24}(?:['-][A-Za-z]{1,24})*|\d{1,4})'?|-)$") ? m.Value : Hidden);
        s = Regex.Replace(s, @"\s+", " ").Trim(); if (s.Length > 160) s = s.Substring(0, 160) + "…";
        return s == "" ? "なし（空）" : "「" + s.Replace(Hidden, "<…>") + "」";
    }
    // SDK が error.message を読めなかった返事: 文の所だけを取り、無ければ形だけを言う
    string Pick(string body)
    {
        body = (body ?? "").Trim(); if (body == "") return "なし（空）"; var json = body[0] == '{' || body[0] == '['; var html = body[0] == '<';
        var m = json ? Regex.Match(body, "\"(?:message|error)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])+)\"") : html ? Regex.Match(body, "<title>([^<]+)</title>", RegexOptions.IgnoreCase) : Match.Empty;
        return m.Success ? Clean(Regex.Replace(m.Groups[1].Value.Replace("\\\"", "\""), @"\\(?:u[0-9a-fA-F]{4}|.)", " ")) : "なし（" + (json ? "JSON" : html ? "HTML" : "ほか") + "）";
    }
    void Take(string s, bool error)
    {
        lock (gate)
        {
            if (stopped) return; var who = Who();
            if (who == From.Agree && error && sent != null) { said = s == null ? "なし（JSON）" : Clean(s); return; } // Agree が書くのは error.message だけ
            if (who != From.Request || s == null) return;
            if (s.StartsWith("Request body - json: ")) { sent = s; asked = DateTime.UtcNow; }
            else if (s == "Request timeout") timeout = true;
            else if (s == "Failed to send request") unsent = true;
            else if (s.StartsWith(Done))
            {
                var m = Regex.Match(s, "^" + Done + @"StatusCode: (\d{3})\b"); if (status == 0 && m.Success) { status = int.Parse(m.Groups[1].Value); return; }
                if (read) return; read = true; wrong = string.Join("、", new[] { "contentId", "version", "agreementCode" }.Where(n => Field(s, n) != Field(sent, n)));
            }
        }
    }
    public void Log(string message, string category, UnityEngine.Object context) { Take(message, false); }
    public void LogWarning(string message, string category, UnityEngine.Object context) { }
    public void LogError(string message, string category, UnityEngine.Object context) { Take(message, true); }
    public void LogException(Exception exception, string category)
    {
        lock (gate)
        {
            if (stopped || sent == null || exception == null || Who() != From.Agree) return; type = exception.GetType().Name;
            var failed = exception as VRC.SDKBase.Editor.Api.RequestFailedException;
            if (failed != null)
            {
                var body = failed.HttpMessage == null || failed.HttpMessage.Content == null ? null : failed.HttpMessage.Content.ReadAsStringAsync(); // SDK が受け終えた返事
                said = body == null ? "なし（空）" : body.Status == TaskStatus.RanToCompletion ? Pick(body.Result) : "なし（読めない）";
            }
            for (var e = exception; e != null; e = e.InnerException) // 種類の名前（列挙の値）だけを取る
            {
                if (e is System.Net.WebException) net = ((System.Net.WebException)e).Status.ToString();
                else if (e is System.Net.Sockets.SocketException) net = ((System.Net.Sockets.SocketException)e).SocketErrorCode.ToString();
            }
        }
    }
    public void LogFormat(string category, UnityEngine.Object context, string format, params object[] args) { }
    public void LogWarningFormat(string category, UnityEngine.Object context, string format, params object[] args) { }
    public void LogErrorFormat(string category, UnityEngine.Object context, string format, params object[] args) { }
}
