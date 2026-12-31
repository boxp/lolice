// BOXP-1530: 新しいアバターを1体だけ足す時の、案内の窓。次に何をすればよいかだけを大きく出す。日本語の字が出ない時のために、英語も短く添える。
// 仕様: Obsidian vault Projects/hitohako-3d/vrchat-upload-spec.md の12節。中身は HitohakoAdd.cs が出す。作りは、6体と3着を更新した時の窓（scripts/vrchat-unity/hitohako-update/HitohakoLine.cs の HitohakoGuide）と同じ。
// - 送信を始める物を置かない。押せるのは「閉じて、あとにする」だけで、2回押して初めて効く（2026-12-28 に、二度押しで何も送らずに終わった事があるため）。
using System; using System.Collections.Generic; using System.IO; using System.Linq;
using UnityEditor; using UnityEngine; using VRC.SDKBase.Editor;

public class HitohakoAddGuide : EditorWindow
{
    public enum Phase { Prepare, Yours, Pressed, Asking, Building, Sending, Reading, Over }
    string title2, memo; int keep; Texture2D image; Phase phase; string hint, over; double armed; GUIStyle head, big, text, small, button; Font font; bool whole; readonly List<Font> fonts = new List<Font>(); public bool Later { get; private set; } public string Last; // Last: 前の1回が送られなかった理由

    public static HitohakoAddGuide Open(string name, string memo, string cover, int keep)
    {
        CloseAll(); var w = CreateInstance<HitohakoAddGuide>(); w.titleContent = new GUIContent("ひとはこの追加の案内 / Hitohako add guide"); w.title2 = name; w.memo = memo; w.keep = keep;
        try { w.image = new Texture2D(2, 2) { hideFlags = HideFlags.HideAndDontSave }; w.image.LoadImage(File.ReadAllBytes(cover)); } catch (Exception) { w.image = null; }
        w.minSize = new Vector2(700, 520); w.ShowUtility(); w.position = new Rect(745, 30, 800, 700); return w; // 画面は 1600×900。左は SDK の窓
    }
    public static void CloseAll() { foreach (var w in Resources.FindObjectsOfTypeAll<HitohakoAddGuide>()) try { w.Close(); } catch (Exception) { DestroyImmediate(w); } }
    public void Now(Phase p) { if (phase == p && p != Phase.Prepare) return; phase = p; hint = null; armed = 0; Fresh(); Repaint(); }
    public void Hint(string s) { if (hint == s) return; hint = s; Repaint(); }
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

    void OnDestroy() { if (image != null) DestroyImmediate(image); Fresh(); }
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
        var how = over ?? "";
        switch (phase)
        {
            case Phase.Prepare: return new[] { "用意しています。押さずにお待ちください", "1〜2分です。左の Build & Publish は、番が来るまで押せません。\nPreparing. Please wait; Build & Publish stays locked until it is your turn." };
            case Phase.Yours: return new[] { "あなたの番です。左の「VRChat SDK」の窓の下にある Build & Publish を、1回押してください", "名前と表紙は、入れてあります。押すと、次に権利の確認の窓が出ます。\nYour turn: press Build & Publish once in the VRChat SDK window on the left." };
            case Phase.Pressed: return new[] { "押されました。権利の確認の窓を待っています", "数秒かかります。もう一度押す必要はありません。\nPressed. Waiting for the agreement window." };
            case Phase.Asking: return new[] { "左の窓の権利の確認（Copyright ownership agreement）を読んで、よければ OK を押してください", "× で閉じると、何も送らずに、もう一度あなたの番へ戻ります。急がなくて大丈夫です。\nRead the agreement and press OK if it is fine. Closing it with × sends nothing." };
            case Phase.Building: return new[] { "書き出しています", "1分ほど、画面が止まって見えます。\nBuilding. The screen may freeze for about a minute." };
            case Phase.Sending: return new[] { "送っています", "1〜2分です。左の窓の Cancel は押さないでください（中身の無い、空の予約が残ります）。\nUploading. Please do not press Cancel." };
            case Phase.Reading: return new[] { "VRChat に届いた物を確かめています", "1〜2分です。\nChecking what arrived on VRChat." };
            default: return new[] { how.StartsWith("ok", StringComparison.Ordinal) ? "非公開の新しいアバターを、1体追加できました。ありがとうございました" : how.StartsWith("later", StringComparison.Ordinal) ? "ここで終わります。何も送っていません" : how.StartsWith("failed", StringComparison.Ordinal) ? "止まりました。何も増えていません。続きは、担当が確かめてからご連絡します" : "止まりました。続きは、担当が確かめてからご連絡します。もう一度送る必要はありません", how + "\nこの Unity は、自分で閉じます。 / This Unity closes by itself." };
        }
    }
    void OnGUI()
    {
        if (title2 == null) { Close(); GUIUtility.ExitGUI(); } // Unity が読み直しをした後の、中身の無い窓
        Styles(); GUILayout.Space(6); var words = Words(); var turn = phase == Phase.Yours || phase == Phase.Asking; var back = GUI.backgroundColor; if (turn) GUI.backgroundColor = new Color(1f, .85f, .3f);
        GUILayout.BeginVertical(EditorStyles.helpBox); GUI.backgroundColor = back; GUILayout.Label(words[0], big); GUILayout.Label(words[1], text); if (phase == Phase.Yours && hint != null) GUILayout.Label("（" + hint + "。見えない時は、左の窓を下まで動かしてください）", text); if (Last != null && phase != Phase.Over) GUILayout.Label("さきほどの1回: " + Last, text); GUILayout.EndVertical();
        GUILayout.Label("2回押すだけです: ① Build & Publish　② 権利の確認の OK。非公開の新しいアバターが1体だけ増えます。いまある " + keep + "体は変わりません。\nTwo presses. One new private avatar is added; the " + keep + " existing avatars stay as they are.", small);
        GUILayout.BeginHorizontal(EditorStyles.helpBox, GUILayout.Height(170)); if (image != null) GUILayout.Label(image, GUILayout.Width(212), GUILayout.Height(160)); GUILayout.BeginVertical(); GUILayout.Label(title2, head); GUILayout.Label(memo, small); GUILayout.EndVertical(); GUILayout.EndHorizontal(); GUILayout.FlexibleSpace();
        GUILayout.BeginHorizontal(); GUILayout.Label("この Unity では編集をしないでください（終わる時に元へ戻ります）。\nPlease do not edit in this Unity; edits are undone when it closes.", small, GUILayout.Width(position.width * .6f)); GUILayout.FlexibleSpace();
        var t = EditorApplication.timeSinceStartup; if (armed > 0 && t - armed > 15) armed = 0; GUI.enabled = !Later && (phase == Phase.Prepare || phase == Phase.Yours) && (armed == 0 || t - armed > 1.5);
        if (GUILayout.Button(Later ? "ここで終わりにします\nStopping" : armed > 0 ? "もう一度押すと、送らずに終わります\nPress again to stop here" : "閉じて、あとにする\nNot now", button, GUILayout.Width(260))) { if (armed > 0) Later = true; else armed = t; } GUI.enabled = true;
        GUILayout.EndHorizontal(); GUILayout.Space(4);
    }
}
