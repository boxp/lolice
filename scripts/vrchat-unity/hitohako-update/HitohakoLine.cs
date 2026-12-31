// BOXP-1493: 同じ ID の更新を、何体か続けて行う時の進行役と案内の窓。用意・見張り・読み直しは HitohakoUpdate.cs の物をそのまま使う。
// 仕様: Obsidian vault Projects/hitohako-3d/vrchat-update-spec.md の8節。
// - 送信を始めるのは本人（公式 SDK の画面の Build & Publish）。権利の確認の窓も本人。この道具は、どちらも押さない。
// - 本人を呼ぶ前に、全部の体の確かめと、書き出しだけの試しを済ませる。1体でも合わなければ、何も送らずに終わる。
// - 1体ずつ。前の体が「更新できた」と読めてから、次の体を用意する。それ以外なら、そこで全部止める。
// - 案内の窓には、送信を始める物を置かない。押せるのは「閉じて、あとにする」だけで、2回押して初めて効く（2026-12-28 に、二度押しで何も送らずに終わった事があるため）。
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Security.Cryptography; using System.Text; using System.Threading.Tasks;
using UnityEditor; using UnityEngine; using VRC.SDKBase.Editor;

public static class HitohakoLine
{
    public class Row { public UpdatePlan Plan; public string Memo, Cover, Built; public string Name { get { return Plan.names.Last(); } } } // Memo: この版で変えた所。Cover: この版の検査で撮った表紙の絵。Built: 検査した時の控えのファイル（中身は、下の Made と同じ数え方の sha256）
    static Row now; static HitohakoGuide guide; static bool exporting; static string folder, scene, saved; // folder・scene: いまの体の、本人を呼ぶ前の確かめが済んだ時の控え。saved: SDK が書き出しの始めに保存した場面の控え

    // warm: シェーダーの組み立て役を起こす。dry: その体の書き出しだけを試す（通信なし）。off: 設定が外されたか。picture: 案内と SDK の窓の写しの置き場
    // 返す文の頭: ok（全部できた）・later（残りを送らずに終えた）・要確認（成否が分からない）・failed:
    public static async Task<string> Run(IList<Row> rows, Func<Task> warm, Func<UpdatePlan, Task> dry, Func<bool> off, Action<string> say, string picture)
    {
        HitohakoUpdate.Hold(true); var bad = UpdateLine.Bad(rows.Select(r => r.Plan).ToArray()); if (bad != null) return "failed: " + bad; var ids = rows.Select(r => r.Plan.id).ToArray(); var before = new Dictionary<Row, string[]>(); var kept = new Dictionary<Row, byte[]>();
        if (rows.Any(r => Marks(r).Has("sending") && !Marks(r).Has("result"))) return "failed: 前の送信の結果が分からない体がある。先に、読むだけの段で確かめる";
        var left = rows.Where(r => !Marks(r).Has("result")).ToArray(); if (left.Length == 0) return "failed: 送れる計画が無い"; HitohakoUpdate.Echo = say; Func<string> same = () => Prints(now).SequenceEqual(new[] { folder, scene }) ? null : "検査の後に、場面か形・材質が変わっている";
        foreach (var r in left)
        {
            if (off()) return "failed: 設定が外された。何も送っていない"; say("ご本人を呼ぶ前の確かめ: " + r.Name); now = r; HitohakoUpdate.Use(r.Plan, r.Cover, ids, null); if (!File.Exists(r.Cover)) return "failed: 表紙の絵が無い: " + r.Name; if (!File.Exists(r.Built)) return "failed: " + r.Name + " の、検査した時の控えが無い。何も送っていない"; await warm();
            var was = Inspected(r); if (was == null) return "failed: " + r.Name + " の場面か形・材質が、検査した時と違う。何も送っていない"; // Unity を開く前に確かめてあっても、開いてから今まで（ログインを待つ間など）に直された物を、検査した物と取り違えない
            string odd = null; Action<string, string> look = (when, how) => { if (!Prints(r).SequenceEqual(was)) odd = when + "、" + r.Name + " の場面か形・材質が" + how; };
            try { await HitohakoUpdate.Try(async () => { look("検査をやり直すと", "変わる"); if (odd != null) return; await dry(r.Plan); look("書き出しを試している間に", "変わった"); }); } catch (Exception e) { return "failed: " + r.Name + " を送れない（" + HitohakoUpdate.Clean(e.Message) + "）。何も送っていない"; }
            if (odd != null) return "failed: " + odd + "。何も送っていない"; before[r] = Prints(r); kept[r] = File.ReadAllBytes(r.Plan.scene); // Try は、終わりに場面へ更新先の ID を入れる。ここからは、その場面が元
        }
        foreach (var r in left) // 本人の番の前にも同じ検査をする。その時に控えが変わらない事と、誰も触っていないのに「直された」と出ない事を、先に見ておく（何体か送った後で止まらないように）
        {
            now = r; HitohakoUpdate.Use(r.Plan, r.Cover, ids, null); string odd = null;
            for (var n = 0; n == 0 || odd != null; n++)
            {
                if (n == 3) return "failed: " + r.Name + " は、場面を開くだけで「" + odd + "」と出る。何も送っていない"; if (n > 0) say("もう一度開いて確かめます: " + r.Name + "（" + odd + "）");
                try { await HitohakoUpdate.Try(null); } catch (Exception e) { return "failed: " + r.Name + " を送れない（" + HitohakoUpdate.Clean(e.Message) + "）。何も送っていない"; } await Task.Delay(3000); odd = HitohakoUpdate.Gone() ? HitohakoUpdate.Edited : null;
            }
            if (!Prints(r).SequenceEqual(before[r])) return "failed: 検査をやり直すと、" + r.Name + " の場面か形・材質が変わる。何も送っていない";
        }
        guide = HitohakoGuide.Open(rows, r => Marks(r).Has("result")); HitohakoUpdate.Moved = Moved; saved = null;
        Func<int, Task> ready = async i =>
        {
            now = left[i]; folder = before[now][0]; scene = before[now][1]; Show(g => g.Take(now, HitohakoGuide.Phase.Prepare)); say("用意しています: " + now.Name);
            await warm(); HitohakoUpdate.Use(now.Plan, now.Cover, ids, same);
            if (saved != null && Print(now.Plan.scene, now.Plan.scene + ".meta") == saved) HitohakoUpdate.Restore(kept[now]); saved = null; // SDK が保存した場面には、書き出しの前に本人が直した物が入っている事がある。その後で本人が保存した物なら、戻さない（検査した物と違うので、送らずに終わる）
            await HitohakoUpdate.Ready();
        };
        var how = await UpdateLine.Run(left.Select(r => r.Name).ToArray(), ready, i => Wait(off, say, i == 0 ? picture : null), async i => { Show(g => g.Now(HitohakoGuide.Phase.Reading)); var r = await HitohakoUpdate.Read(); say(now.Name + ": " + r.Verdict + " " + r.Text); if (r.Verdict == "ok") Show(g => g.Done(now)); return r; }, HitohakoUpdate.Clean);
        Show(g => g.End(how)); await Task.Delay(how.StartsWith("ok", StringComparison.Ordinal) ? 20000 : 40000); return how; // 本人が終わりを読めるように、少し待つ
    }
    // 前の送信の結果が分からない体を、読むだけ
    public static async Task<string> Read(IList<Row> rows, Action<string> say)
    {
        HitohakoUpdate.Hold(true); var bad = UpdateLine.Bad(rows.Select(r => r.Plan).ToArray()); if (bad != null) return "failed: " + bad; HitohakoUpdate.Echo = say; var text = new List<string>(); var all = true; var ids = rows.Select(r => r.Plan.id).ToArray();
        foreach (var r in rows.Where(r => Marks(r).Has("sending") && !Marks(r).Has("result"))) { HitohakoUpdate.Use(r.Plan, null, ids, null); var got = await HitohakoUpdate.Read(); all &= got.Verdict != "check"; text.Add(r.Name + ": " + got.Verdict + " " + got.Text); }
        return (all ? "ok 読んで確かめた。" : "要確認 ") + string.Join(" / ", text);
    }

    // 思わぬ所で止まった時（Unity が台本を読み直した・この進行役の外で例外が出た）の、結びの文。どこまで進んでいたかは分からないので、送信の印だけで決める。呼ぶのは、この道具を動かす側
    public static string Cut(IList<UpdatePlan> plans, string why)
    {
        Func<UpdatePlan, FileMarks> marks = p => new FileMarks(Path.Combine(p.state, p.planId)); Func<UpdatePlan[], string> names = s => string.Join("、", s.Select(p => p.names.Last())), count = s => s.Length + "体" + (s.Length == 0 ? "" : "（" + names(s) + "）");
        var good = plans.Where(p => marks(p).Has("result") && marks(p).Read("result").StartsWith("ok\t", StringComparison.Ordinal)).ToArray(); var unsure = plans.Where(p => marks(p).Has("sending") && !marks(p).Has("result")).ToArray();
        return (unsure.Length != 0 ? "要確認 " + why + "。送信の成否が分からない体がある: " + names(unsure) + "。印は残した。もう一度送らない" : good.Length == plans.Count ? "ok 全部の体の更新は済んでいる（" + why + "）" : "failed: " + why) + "。済んだ " + count(good) + "、まだの " + count(plans.Except(good).ToArray());
    }

    static void Moved(string to)
    {
        if (to != "書き出しの後") { if (to == "書き出し") exporting = true; Show(g => g.Now(to == "送信" ? HitohakoGuide.Phase.Sending : HitohakoGuide.Phase.Building)); return; }
        if (!exporting) return; exporting = false; // SDK は、書き出しの始めに場面を保存する。書き出した直後に1回だけ控えを取り、用意し直す時に、SDK が保存した物か、その後で本人が保存した物かを見分ける
        try { saved = Print(now.Plan.scene, now.Plan.scene + ".meta"); } catch (Exception e) { saved = null; Debug.LogException(e); }
    }
    static FileMarks Marks(Row r) { return new FileMarks(Path.Combine(r.Plan.state, r.Plan.planId)); }
    static void Show(Action<HitohakoGuide> f) { try { if (guide != null) f(guide); } catch (Exception e) { Debug.LogException(e); } } // 案内が出せなくても、送信の見張りは続ける
    static string[] Inspected(Row r) // 検査した時のままなら、いまの控え。違えば null（消えているファイルがある時も）
    {
        try { var p = Prints(r); return File.ReadAllText(r.Built).Trim() == Made(r.Plan) ? p : null; } catch (IOException) { return null; }
    }
    static string Made(UpdatePlan p) // 場面と着のファイル全部の控え。検査した側（起動の台本 run.sh の made）と同じ数え方: sha256sum の行を名前の順に並べた物の sha256。検査をやり直すと結果の文が書き換わるので、その前に数える
    {
        using (var h = SHA256.Create()) { Func<byte[], string> hex = b => BitConverter.ToString(h.ComputeHash(b)).Replace("-", "").ToLowerInvariant(); return hex(Encoding.UTF8.GetBytes(string.Concat(Directory.GetFiles(p.folder, "*", SearchOption.AllDirectories).Concat(new[] { p.scene, p.scene + ".meta", p.folder + ".meta" }).OrderBy(f => f, StringComparer.Ordinal).Select(f => hex(File.ReadAllBytes(f)) + "  " + f + "\n")))); }
    }
    static string[] Prints(Row r) { AssetDatabase.SaveAssets(); return new[] { Print(r.Plan.folder, r.Plan.folder + ".meta"), Print(r.Plan.scene, r.Plan.scene + ".meta") }; }
    static string Print(params string[] places) // ファイル全部の控え（保存していない直しは、Prints が先に書く）。検査のたびに書き直される結果の文だけは除く
    {
        using (var h = SHA256.Create()) return string.Join("\n", places.SelectMany(p => Directory.Exists(p) ? Directory.GetFiles(p, "*", SearchOption.AllDirectories) : new[] { p }).Where(f => !Path.GetFileName(f).StartsWith("検査結果.txt", StringComparison.Ordinal)).OrderBy(f => f, StringComparer.Ordinal).Select(f => f + " " + BitConverter.ToString(h.ComputeHash(File.ReadAllBytes(f)))));
    }

    static async Task<UpdateLine.Step> Wait(Func<bool> off, Action<string> say, string picture) // 本人の番。1回目だけ、画面の写しを取る（担当が、押す所が見えているかを確かめてから知らせる）
    {
        Func<string, UpdateLine.Step> redo = no => { say((HitohakoUpdate.Exported ? "送る" : "書き出しの") + "前に止めました: " + no + "。用意し直します"); Show(g => g.Last = no); return UpdateLine.Step.Retry; }; if (HitohakoUpdate.Edited != null) return redo(HitohakoUpdate.Edited); // 用意の間に、場面が直された。本人は呼ばない
        var marks = Marks(now); var from = HitohakoUpdate.Guard; var ends = from == null ? 0 : from.Ends; HitohakoUpdate.Turn(true); Show(g => g.Now(HitohakoGuide.Phase.Yours)); say("本人の操作待ち: 「" + now.Name + "」の番です。VRChat SDK の窓で Build & Publish を押してください");
        double start = Clock, pressed = -1, began = -1, over = -1, tick = 0; var asked = false; var step = UpdateLine.Step.Wait; string why = null;
        while (step == UpdateLine.Step.Wait)
        {
            await Task.Delay(200); var seen = new UpdateLine.Seen();
            try
            {
                var g = HitohakoUpdate.Guard; seen.Watched = g != null; seen.Sending = marks.Has("sending"); if (g != null) { seen.Busy = g.Busy; seen.Stopped = g.Stopped; seen.Spoiled = g.Lost ? "場面の ID が外れている" : HitohakoUpdate.Edited ?? (over >= 0 && Clock - over > UpdateLine.Stay ? HitohakoUpdate.Covered() : null); seen.Ended = g.Ends != ends; } seen.Asking = HitohakoUpdate.Asking(); seen.Panel = VRCSdkControlPanel.window != null; seen.Quit = off() || guide == null || guide.Later;
                seen.Pressed = HitohakoUpdate.Pressed; if (seen.Pressed && pressed < 0) { pressed = Clock; say("本人が Build & Publish を押しました: " + now.Name); } if (seen.Asking || seen.Busy) pressed = pressed < 0 ? pressed : Clock; if (!seen.Busy) began = -1; else if (began < 0) began = Clock;
                seen.Idle = pressed < 0 ? 0 : Clock - pressed; seen.Long = began < 0 ? 0 : Clock - began; if (seen.Asking && !asked) { asked = true; say("本人の操作待ち: 「" + now.Name + "」の権利の確認です。読んで、よければ OK を押してください"); }
            }
            catch (Exception e) { Debug.LogException(e); continue; } // 様子を読めない間は、決めない
            why = seen.Stopped ?? seen.Spoiled; step = UpdateLine.Next(seen); if (step != UpdateLine.Step.Wait) break; if (seen.Busy) continue;
            Show(g => g.Now(seen.Asking ? HitohakoGuide.Phase.Asking : HitohakoUpdate.Pressed ? HitohakoGuide.Phase.Pressed : HitohakoGuide.Phase.Yours)); if (Clock < tick) continue; tick = Clock + 1;
            if (!HitohakoUpdate.Pressed && !seen.Asking) { var no = HitohakoUpdate.Fill(); Show(g => g.Hint(no ?? HitohakoUpdate.Hidden())); over = HitohakoUpdate.Covered() == null ? -1 : over < 0 ? Clock : over; } if (picture != null && Clock > start + 4) { Show(g => g.Copy(picture)); picture = null; }
        }
        HitohakoUpdate.Turn(false); if (step == UpdateLine.Step.Retry && why != null) return redo(why); Show(g => g.Last = step == UpdateLine.Step.Again ? "送らずに戻りました（権利の確認を閉じたか、書き出しに失敗しました）" : null); return step;
    }
    static double Clock { get { return EditorApplication.timeSinceStartup; } }
}

// 案内の窓。次に何をすればよいかだけを大きく出す。日本語の字が出ない時のために、英語も短く添える
public class HitohakoGuide : EditorWindow
{
    public enum Phase { Prepare, Yours, Pressed, Asking, Building, Sending, Reading, Over }
    class Line { public HitohakoLine.Row Row; public Texture2D Image; public bool Done; }
    List<Line> lines; HitohakoLine.Row now; Phase phase; string hint, over; double armed; Vector2 scroll; GUIStyle head, big, text, small, button; Font font; bool whole; readonly List<Font> fonts = new List<Font>(); public bool Later { get; private set; } public string Last; // Last: 前の1回が送られなかった理由

    public static HitohakoGuide Open(IEnumerable<HitohakoLine.Row> rows, Func<HitohakoLine.Row, bool> done)
    {
        CloseAll(); var w = CreateInstance<HitohakoGuide>(); w.titleContent = new GUIContent("ひとはこの更新の案内 / Hitohako update guide"); w.lines = rows.Select(r => new Line { Row = r, Done = done(r) }).ToList();
        foreach (var l in w.lines) try { l.Image = new Texture2D(2, 2) { hideFlags = HideFlags.HideAndDontSave }; l.Image.LoadImage(File.ReadAllBytes(l.Row.Cover)); } catch (Exception) { l.Image = null; }
        w.minSize = new Vector2(700, 520); w.ShowUtility(); w.position = new Rect(745, 30, 800, 700); return w; // 画面は 1600×900。左は SDK の窓
    }
    public static void CloseAll() { foreach (var w in Resources.FindObjectsOfTypeAll<HitohakoGuide>()) try { w.Close(); } catch (Exception) { DestroyImmediate(w); } }
    public void Take(HitohakoLine.Row row, Phase p) { if (now != row) Last = null; now = row; Now(p); }
    public void Now(Phase p) { if (phase == p && p != Phase.Prepare) return; phase = p; hint = null; armed = 0; Fresh(); Repaint(); }
    public void Hint(string s) { if (hint == s) return; hint = s; Repaint(); }
    public void Done(HitohakoLine.Row row) { lines.Single(l => l.Row == row).Done = true; Repaint(); }
    public void End(string how) { over = how; Now(Phase.Over); }
    public void Copy(string path) // 案内と、SDK の窓の下の方（送る内容と、押す所）の写し。担当が、字が読めて押す所が見えているかを見る。撮れなくても困らない
    {
        try
        {
            var sdk = VRCSdkControlPanel.window.position; var low = new Rect(sdk.x, sdk.y + sdk.height * .3f, sdk.width, sdk.height * .7f); var n = 0;
            foreach (var r in new[] { position, low }) { int w = (int)r.width, h = (int)r.height; var t = new Texture2D(w, h, TextureFormat.RGB24, false); t.SetPixels(UnityEditorInternal.InternalEditorUtility.ReadScreenPixel(r.position, w, h)); t.Apply(); var to = path + (n++ == 0 ? "" : ".sdk.png"); File.WriteAllBytes(to + ".part", t.EncodeToPNG()); DestroyImmediate(t); File.Move(to + ".part", to); }
        }
        catch (Exception) { }
    }

    void OnDestroy() { if (lines != null) foreach (var l in lines) if (l.Image != null) DestroyImmediate(l.Image); Fresh(); }
    void OnInspectorUpdate() { Repaint(); }
    // 字の元。場面を開く時に、Unity は、印の無い字の材質と絵を片付ける。残った Font では字が1つも出ない（2026-12-29 の、本人の番の窓がそうなった）。印を付け、段が替わるたびに作り直し（番は、場面を開いた後に始まる）、途中で片付けられた時も作り直す
    void Fresh() { foreach (var f in fonts) if (f != null) DestroyImmediate(f); fonts.Clear(); font = null; text = null; } // 次に描く時に作り直す。描いている途中では呼ばない
    static UnityEngine.Object[] Parts(Font f) { var m = f == null ? null : f.material; return new UnityEngine.Object[] { f, m, m == null ? null : m.mainTexture }; }
    void Styles()
    {
        if (text != null && (!whole || Parts(font).All(o => o != null))) return;
        try { font = Font.CreateDynamicFontFromOSFont(new[] { "Noto Sans CJK JP", "Noto Sans Mono CJK JP" }, 13); fonts.Add(font); font.RequestCharactersInTexture("あ", 13); foreach (var o in Parts(font)) if (o != null) o.hideFlags = HideFlags.HideAndDontSave; } catch (Exception) { font = null; } whole = Parts(font).All(o => o != null); // 初めから無い時は、段が替わるまで作り直さない
        text = new GUIStyle(EditorStyles.label) { wordWrap = true, fontSize = 13 }; if (font != null) text.font = font; small = new GUIStyle(text) { fontSize = 11 }; head = new GUIStyle(text) { fontSize = 15, fontStyle = FontStyle.Bold }; big = new GUIStyle(head) { fontSize = 19 };
        button = new GUIStyle(GUI.skin.button) { fontSize = 13, wordWrap = true, fixedHeight = 44 }; if (font != null) button.font = font;
    }
    string[] Words() // 大きく出す文・その下の説明
    {
        var n = now == null ? 0 : lines.FindIndex(l => l.Row == now) + 1; var who = now == null ? "" : "「" + now.Name + "」（" + n + " / " + lines.Count + "）";
        switch (phase)
        {
            case Phase.Prepare: return new[] { "用意しています。押さずにお待ちください: " + who, "1分ほどです。左の Build & Publish は、番が来るまで押せません。\nPreparing. Please wait; Build & Publish stays locked until it is your turn." };
            case Phase.Yours: return new[] { who + "の番です。左の「VRChat SDK」の窓の下にある Build & Publish を、1回押してください", "名前と表紙は、入れてあります。押すと、次に権利の確認の窓が出ます。\nYour turn: press Build & Publish once in the VRChat SDK window on the left." };
            case Phase.Pressed: return new[] { "押されました。権利の確認の窓を待っています: " + who, "数秒かかります。もう一度押す必要はありません。\nPressed. Waiting for the agreement window." };
            case Phase.Asking: return new[] { "左の窓の権利の確認（Copyright ownership agreement）を読んで、よければ OK を押してください: " + who, "× で閉じると、送らずに、この体の番へ戻ります。\nRead the agreement and press OK if it is fine. Closing it with × sends nothing." };
            case Phase.Building: return new[] { "書き出しています: " + who, "1分ほど、画面が止まって見えます。\nBuilding. The screen may freeze for about a minute." };
            case Phase.Sending: return new[] { "送っています: " + who, "1〜2分です。左の窓の Cancel は押さないでください。\nUploading. Please do not press Cancel." };
            case Phase.Reading: return new[] { "届いた物を確かめています: " + who, "30秒ほどです。終わると、次の体の用意に進みます。\nChecking what arrived on VRChat." };
            default: var good = (over ?? "").StartsWith("ok", StringComparison.Ordinal); return new[] { good ? "全部、更新できました。ありがとうございました" : (over ?? "").StartsWith("later", StringComparison.Ordinal) ? "ここで終わります。残りは前のままです" : "止まりました。続きは、担当が確かめてからご連絡します", over + "\nこの Unity は、自分で閉じます。 / This Unity closes by itself." };
        }
    }
    void OnGUI()
    {
        if (lines == null) { Close(); GUIUtility.ExitGUI(); } // Unity が読み直しをした後の、中身の無い窓
        Styles(); GUILayout.Space(6); var words = Words(); var turn = phase == Phase.Yours || phase == Phase.Asking; var back = GUI.backgroundColor; if (turn) GUI.backgroundColor = new Color(1f, .85f, .3f);
        GUILayout.BeginVertical(EditorStyles.helpBox); GUI.backgroundColor = back; GUILayout.Label(words[0], big); GUILayout.Label(words[1], text); if (phase == Phase.Yours && hint != null) GUILayout.Label("（" + hint + "。見えない時は、左の窓を下まで動かしてください）", text); if (Last != null && phase != Phase.Over) GUILayout.Label("さきほどの1回: " + Last, text); GUILayout.EndVertical();
        GUILayout.Label("体ごとに2回押すだけです: ① Build & Publish　② 権利の確認の OK。新しいアバターは増えず、いまの非公開の " + lines.Count + "体の中身だけが替わります。\nTwo presses per avatar. No new avatars: the same private avatars get new contents.", small);
        scroll = GUILayout.BeginScrollView(scroll);
        foreach (var l in lines)
        {
            var mine = l.Row == now && !l.Done; if (mine) GUI.backgroundColor = new Color(1f, .85f, .3f); GUILayout.BeginHorizontal(EditorStyles.helpBox, GUILayout.Height(62)); GUI.backgroundColor = back; if (l.Image != null) GUILayout.Label(l.Image, GUILayout.Width(76), GUILayout.Height(57));
            GUILayout.BeginVertical(); GUILayout.Label(l.Row.Plan.name + "　→　" + l.Row.Name, head); GUILayout.Label(l.Row.Memo, small); GUILayout.EndVertical(); GUILayout.Label(l.Done ? "更新しました\nUpdated" : mine ? "いまこの体\nThis one" : "まだ\nNot yet", small, GUILayout.Width(100)); GUILayout.EndHorizontal();
        }
        GUILayout.EndScrollView();
        GUILayout.BeginHorizontal(); GUILayout.Label("この Unity では編集をしないでください（終わる時に元へ戻ります）。\nPlease do not edit in this Unity; edits are undone when it closes.", small, GUILayout.Width(position.width * .6f)); GUILayout.FlexibleSpace();
        var t = EditorApplication.timeSinceStartup; if (armed > 0 && t - armed > 15) armed = 0; GUI.enabled = !Later && (phase == Phase.Prepare || phase == Phase.Yours) && (armed == 0 || t - armed > 1.5);
        if (GUILayout.Button(Later ? "ここで終わりにします\nStopping" : armed > 0 ? "もう一度押すと、残りを送らずに終わります\nPress again to stop here" : "閉じて、あとにする\nNot now", button, GUILayout.Width(260))) { if (armed > 0) Later = true; else armed = t; } GUI.enabled = true;
        GUILayout.EndHorizontal(); GUILayout.Space(4);
    }
}

// ==== ここから下は Unity に触らない（tests/vrchat-unity/hitohako-update-test.sh が、この部分だけを抜き出して試す）
public static class UpdateLine
{
    public enum Step { Wait, Sent, Again, Retry, Later, Stuck } // 待つ・送り終わった・同じ体をもう一度（本人がやめた、書き出しの失敗）・用意し直す（この道具が止めた。回数に限り）・残りを送らずに終わる・終わらない
    public const int Tries = 5; public const double Patience = 180, Limit = 1800, Stay = 20; // 用意し直す回数、押した後に何も起きない時に待つ秒、書き出しと送信に待つ秒、番なのに押せないままの時に待つ秒
    public class Seen { public bool Sending, Busy, Asking, Pressed, Ended, Quit, Panel = true, Watched = true; public string Stopped, Spoiled; public double Idle, Long; } // 「送信中」の印がある・書き出しか送信の途中・SDK の窓が出ている・本人が押した・SDK が終わりと知らせた・本人か設定が「やめる」・SDK の窓がある・見張りがある・見張りが止めた理由・用意した物が使えなくなった理由・押した後に何も起きない秒・途中のままの秒
    public static Step Next(Seen s)
    {
        if (s.Busy) return s.Long > Limit ? Step.Stuck : Step.Wait; // 途中では、ほかの事をしない
        if (s.Sending) return Step.Sent; // 届いたかは、読んで決める
        if (s.Asking) return Step.Wait; if (s.Quit || !s.Panel) return Step.Later; if (s.Stopped != null) return Step.Retry;
        if (s.Pressed && !s.Ended) return s.Idle > Patience ? Step.Retry : Step.Wait; // 押した後、権利の確認の窓が出るまでの数秒。ここで用意し直すと、その途中で窓が出る
        if (s.Spoiled != null || !s.Watched) return Step.Retry; return s.Ended ? Step.Again : Step.Wait;
    }
    public static string Bad(IList<UpdatePlan> plans) // 始めてよい計画の並びか。よければ null
    {
        if (plans == null || plans.Count == 0) return "計画が無い"; foreach (var p in plans) { var b = UpdateRules.BadPlan(p); if (b != null) return b; }
        foreach (var f in new Func<UpdatePlan, string>[] { p => p.planId, p => p.series, p => p.id, p => p.folder, p => p.scene }) if (plans.Select(f).Distinct().Count() != plans.Count) return "計画どうしで、同じ物を指している";
        return plans.Select(p => p.state).Distinct().Count() == 1 ? null : "印の置き場所がそろっていない";
    }
    // ready: i 番目の体の用意。wait: 本人の番。read: 届いたかの読み直し。clean: 知らせてよい文にする
    public static async Task<string> Run(IList<string> names, Func<int, Task> ready, Func<int, Task<Step>> wait, Func<int, Task<UpdateResult>> read, Func<string, string> clean)
    {
        for (var i = 0; i < names.Count; i++)
        {
            Func<string, string> tell = s => s + "。更新した " + i + "体（" + string.Join("、", names.Take(i)) + "）、まだの " + (names.Count - i) + "体（" + string.Join("、", names.Skip(i)) + "）"; var name = "「" + names[i] + "」"; var step = Step.Wait;
            for (var tries = 0; step != Step.Sent;)
            {
                try { await ready(i); } catch (Exception e) { return tell("failed: " + name + "を用意できない（" + clean(e.Message) + "）"); }
                step = await wait(i); if (step == Step.Later) return tell("later あとにする"); if (step == Step.Stuck) return tell("要確認 " + name + "が、30分たっても終わらない"); tries = step == Step.Retry ? tries + 1 : 0; if (tries >= Tries) return tell("failed: " + name + "の用意が、" + Tries + "回続けて使えなかった");
            }
            UpdateResult r; try { r = await read(i); } catch (Exception e) { return tell("要確認 " + name + "を読み直せない（" + clean(e.Message) + "）"); }
            if (r.Verdict != "ok") return tell((r.Verdict == "unchanged" ? "failed: " + name + "は更新されていない（前のまま）。" : "要確認 " + name + "。") + r.Text);
        }
        return "ok 更新した " + names.Count + "体（" + string.Join("、", names) + "）";
    }
}
