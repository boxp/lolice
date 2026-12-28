// BOXP-1493（本人の承認 CD-08）: 送る前に本人が見る、道具の窓。着ごとに、送る名前（版）・受けている指摘・表紙・「送る」の印を出す。仕様: vault の vrchat-upload-spec.md 11節
// - 印は、初めは1つも入っていない。印が無い間は「送り始める」を押せない。押すのを待つ間に期限は無い（取りやめの後だけ、道具の側で30分）。
// - 送っている間は、権利の確認の窓がどの着の事かを出す（SDK の窓には、どのアバターかが出ない）。
// - 「いまの着で終わりにする」は、「送り始める」を押した場所には出さず、押してから10秒は効かない（2026-12-28 に、同じ場所へすぐ出していて、6着とも送らずに終わった。二度押しで止まらないように）。何が押されて終わったのかは、記録に残す。
// - この窓は、押された事を覚えておくだけ。送る・読む・印を残すのは HitohakoUpload.cs。日本語の字が出ない時のために、英語も短く添える。
using System; using System.Collections.Generic; using System.IO; using System.Linq;
using UnityEditor; using UnityEngine;

public class HitohakoGate : EditorWindow
{
    // 受けている指摘（BOXP-1493 TD-06・TD-07）。着ごとの分は sets.tsv の5列目
    const string Before = "今回送るのは、ご指摘を直す前の版です。直した版は、改めて許可をいただいてから、別に送ります。\n① 簡易フォーム・スクール水着・体操服の布の質感\n② 上半身（胸まわり）の形\n③ ひとはこさんの左の三つ編みの編み始め（6着とも同じ髪で、花飾りの無い4着で特に目立つ）\nThese are the versions BEFORE the fixes you asked for: (1) fabric look of three outfits, (2) chest shape, (3) the start of her left braid. Fixed versions will be uploaded separately, only with your new approval.";
    public class Row { public string Id, Name, Memo, Picture, State = ""; public bool On, Open; public Texture2D Image; }
    public bool Later { get { return Why != ""; } } // 「閉じて、あとにする」か「いまの着で終わりにする」が押された
    public string Why { get; private set; } = ""; // 終わる理由になったボタンの名前
    const double Calm = 10; double started; // 「送り始める」を押した時。それから Calm 秒は「いまの着で終わりにする」を効かなくする
    List<Row> rows; bool busy, pressed; string now = "", doing = ""; int turn, turns; Vector2 scroll; GUIStyle head, text, small, memo, button; Font font;

    public static HitohakoGate Open(IEnumerable<Row> rows)
    {
        CloseAll(); var w = CreateInstance<HitohakoGate>(); w.titleContent = new GUIContent("ひとはこを VRChat へ送る / Upload Hitohako"); w.rows = rows.ToList();
        foreach (var r in w.rows) try { r.Image = new Texture2D(2, 2) { hideFlags = HideFlags.HideAndDontSave }; r.Image.LoadImage(File.ReadAllBytes(r.Picture)); } catch (Exception) { r.Image = null; }
        w.minSize = new Vector2(700, 520); w.ShowUtility(); w.position = new Rect(745, 30, 800, 700); return w; // 画面は 1600×900。左は SDK の窓
    }
    public static void CloseAll() { foreach (var w in Resources.FindObjectsOfTypeAll<HitohakoGate>()) try { w.Close(); } catch (Exception) { DestroyImmediate(w); } }

    public void Ask(string[] left, string[] ticks) { busy = pressed = false; now = doing = ""; foreach (var r in rows) { r.Open = left.Contains(r.Id); r.On = r.Open && ticks.Contains(r.Id); } Focus(); Repaint(); }
    public string[] Take() // 「送り始める」が押されていれば、印の入った着。1回だけ返す
    {
        if (!pressed) return null; pressed = false; var go = rows.Where(r => r.Open && r.On).Select(r => r.Id).ToArray(); turn = 0; turns = go.Length; return go;
    }
    public void Now(string id, string what) { var r = rows.Single(x => x.Id == id); if (now != r.Name) turn++; now = r.Name; doing = what; r.State = "いまこの着\nThis one"; Repaint(); }
    public void Mark(string id, string result) { var r = rows.Single(x => x.Id == id); r.State = result == "送信済み" ? "送信済み\nUploaded" : result == "取りやめ" ? "取りやめ\nCancelled" : "止まりました\nStopped"; if (result != "取りやめ") r.On = false; Repaint(); }
    public void Copy(string path) // この窓だけの写し。読めない字が無いかを、担当が後で見る。撮れなくても困らない
    {
        try
        {
            int w = (int)position.width, h = (int)position.height; var t = new Texture2D(w, h, TextureFormat.RGB24, false); t.SetPixels(UnityEditorInternal.InternalEditorUtility.ReadScreenPixel(position.position, w, h)); t.Apply();
            File.WriteAllBytes(path + ".part", t.EncodeToPNG()); DestroyImmediate(t); File.Move(path + ".part", path);
        }
        catch (Exception) { }
    }

    void OnDestroy() { if (rows != null) foreach (var r in rows) if (r.Image != null) DestroyImmediate(r.Image); if (font != null) DestroyImmediate(font); }
    void OnInspectorUpdate() { Repaint(); }
    void Styles()
    {
        if (text != null) return; try { font = Font.CreateDynamicFontFromOSFont(new[] { "Noto Sans CJK JP", "Noto Sans Mono CJK JP" }, 13); font.hideFlags = HideFlags.HideAndDontSave; } catch (Exception) { font = null; }
        text = new GUIStyle(EditorStyles.label) { wordWrap = true, fontSize = 13 }; if (font != null) text.font = font; small = new GUIStyle(text) { fontSize = 11 }; head = new GUIStyle(text) { fontSize = 15, fontStyle = FontStyle.Bold };
        memo = new GUIStyle(small); memo.normal.textColor = EditorGUIUtility.isProSkin ? new Color(1f, .75f, .45f) : new Color(.65f, .3f, 0f); button = new GUIStyle(GUI.skin.button) { fontSize = 13, wordWrap = true, fixedHeight = 44 }; if (font != null) button.font = font;
    }
    void OnGUI()
    {
        if (rows == null) { Close(); GUIUtility.ExitGUI(); } // Unity が読み直しをした後の、中身の無い窓
        Styles(); GUILayout.Space(4);
        if (!busy)
        {
            GUILayout.Label("送る着に印を入れて、「送り始める」を押してください / Tick the outfits to upload, then press Start", head);
            GUILayout.Label("印を入れた着だけを、1着ずつ、新しい非公開のアバターとして送ります。押すまで、VRChat には何も作りません。\nEach ticked outfit becomes a new private avatar. Nothing is created on VRChat until you press Start.", small);
            GUILayout.BeginVertical(EditorStyles.helpBox); GUILayout.Label(Before, memo); GUILayout.EndVertical();
        }
        else
        {
            GUILayout.Label("いま " + Mathf.Max(turn, 1) + " / " + turns + "着目: " + now + " — " + doing, head);
            GUILayout.Label("「VRChat SDK」の窓の権利の確認（Copyright ownership agreement）は、この着の物です。読んで、よければ OK を押してください。× で閉じると、この着だけを取りやめます。\nThe agreement in the VRChat SDK window is for this avatar. Press OK if it is fine; closing it with × skips only this one.", small);
        }
        scroll = GUILayout.BeginScrollView(scroll);
        foreach (var r in rows)
        {
            GUILayout.BeginHorizontal(EditorStyles.helpBox, GUILayout.Height(64)); GUILayout.BeginVertical(GUILayout.Width(24)); GUILayout.Space(21); GUI.enabled = !busy && r.Open; r.On = GUILayout.Toggle(r.On, GUIContent.none, GUILayout.Width(20)) && r.Open; GUI.enabled = true; GUILayout.EndVertical();
            if (r.Image != null) GUILayout.Label(r.Image, GUILayout.Width(76), GUILayout.Height(57)); GUILayout.BeginVertical(); GUILayout.Label(r.Name, head); GUILayout.Label(r.Memo, memo); GUILayout.EndVertical(); GUILayout.Label(r.State, small, GUILayout.Width(100)); GUILayout.EndHorizontal();
        }
        GUILayout.EndScrollView();
        GUILayout.Label("この Unity で直した物は、この道具が終わる時に元へ戻ります。編集はしないでください。 / Edits made in this Unity are undone when the tool finishes.", small);
        GUILayout.BeginHorizontal(); var n = rows.Count(r => r.Open && r.On);
        if (!busy)
        {
            if (GUILayout.Button("全部に印を入れる\nSelect all", button)) foreach (var r in rows) r.On = r.Open;
            GUI.enabled = n > 0; if (GUILayout.Button("送り始める（" + n + "着）\nStart (" + n + ")", button)) { pressed = busy = true; started = EditorApplication.timeSinceStartup; now = ""; doing = "一覧を読んでいます / Reading the list"; } GUI.enabled = true;
            if (GUILayout.Button("閉じて、あとにする\nNot now", button)) Why = "閉じて、あとにする";
        }
        else
        {
            GUILayout.Label(Later ? "いまの着で終わりにします。残りの着は送りません。\nStopping after this one." : "送り始めました。終わると、Unity は自分で閉じます。それまで、この窓は閉じないでください。\nStarted. Unity closes by itself when done. Please keep this window open.", text, GUILayout.Width(position.width * 2 / 3)); // 「送り始める」のあった所（真ん中）には、押せる物を置かない
            GUI.enabled = !Later && EditorApplication.timeSinceStartup - started > Calm; if (GUILayout.Button("いまの着で終わりにする\nStop after this one", button)) Why = "いまの着で終わりにする"; GUI.enabled = true;
        }
        GUILayout.EndHorizontal(); GUILayout.Space(4);
    }
}
