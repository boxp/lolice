// HitohakoGate.cs（道具の窓）を、Unity なしで動かして、押し方を試す（BOXP-1493）。hitohako-guard-test.sh が、道具の台本をそのまま一緒に組み立てて流す。
// 窓の部品は代役。横の並びは本物と同じく、決めた幅の物がその幅を取り、残りを、押せる物で等しく分ける。1回の操作で OnGUI を2回呼ぶ（並べる・押す）。
using System; using System.Collections.Generic; using System.Linq;

public static class GateTest
{
    static int bad; static void Ok(string name, bool ok) { Console.WriteLine((ok ? "ok " : "FAIL ") + "窓: " + name); if (!ok) bad++; }
    static readonly string[] Ids = { "a", "b", "c" }; const float Left = 130, Middle = 400, Right = 670; // 下の3つの場所（窓の幅 800）
    static HitohakoGate New() { Now(1000); var g = HitohakoGate.Open(Ids.Select(i => new HitohakoGate.Row { Id = i, Name = i, Memo = "", Picture = "/none" })); g.Ask(Ids, new string[0]); return g; }
    static void Now(double t) { UnityEditor.EditorApplication.timeSinceStartup = t; }
    static void Click(HitohakoGate g, float x) { foreach (var press in new[] { false, true }) { UnityEngine.GUILayout.Begin(press ? x : -1); typeof(HitohakoGate).GetMethod("OnGUI", System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Instance).Invoke(g, null); } }
    static HitohakoGate Started() { var g = New(); Click(g, Left); Click(g, Middle); return g; }

    public static int Main()
    {
        var g = New(); Click(g, Middle); Ok("印が1つも無い間は、「送り始める」を押せない", g.Take() == null && !g.Later);
        g = Started(); var go = g.Take(); Ok("「全部に印を入れる」→「送り始める」で、全部の着が選ばれる", go != null && go.SequenceEqual(Ids) && !g.Later); Ok("押した事は1回だけ返す", g.Take() == null);
        foreach (var t in new[] { 0, .2, 3, 9.9, 11, 600 }) { g = Started(); g.Take(); Now(1000 + t); Click(g, Middle); Ok("「送り始める」と同じ場所を、" + t + "秒後にもう一度押しても、止まらない", !g.Later); }
        g = Started(); for (var x = 2f; x < 800; x += 4) Click(g, x); Ok("押した直後は、下の並びのどこを押しても、止まらない", !g.Later && g.Take().SequenceEqual(Ids));
        g = Started(); g.Take(); Now(1011); Click(g, Right); Ok("10秒たてば、右の「いまの着で終わりにする」で止められ、何が押されたかが分かる", g.Later && g.Why == "いまの着で終わりにする");
        g = New(); Click(g, Right); Ok("始める前は、右の「閉じて、あとにする」で終わる", g.Later && g.Why == "閉じて、あとにする" && g.Take() == null);
        g = Started(); g.Take(); Now(1300); g.Ask(new[] { "b", "c" }, new[] { "c" }); Click(g, Middle); go = g.Take(); Ok("取りやめの後は、残した印だけで選び直せる", go != null && go.SequenceEqual(new[] { "c" })); Click(g, Middle); Click(g, Right); Ok("選び直した後も、押した直後は止まらない", !g.Later);
        return bad == 0 ? 0 : 1;
    }
}

namespace UnityEngine
{
    public class Object { public static void DestroyImmediate(object o) { } } public enum HideFlags { HideAndDontSave } public enum FontStyle { Bold } public enum TextureFormat { RGB24 } public struct Color { public Color(float r, float g, float b) { } }
    public struct Vector2 { public Vector2(float x, float y) { } } public struct Rect { public float x, y, width, height; public Rect(float a, float b, float c, float d) { x = a; y = b; width = c; height = d; } public Vector2 position { get { return new Vector2(x, y); } } }
    public class Font { public HideFlags hideFlags; public static Font CreateDynamicFontFromOSFont(string[] n, int s) { return new Font(); } }
    public class Texture2D { public HideFlags hideFlags; public Texture2D(int w, int h) { } public Texture2D(int w, int h, TextureFormat f, bool m) { } public void LoadImage(byte[] b) { } public void SetPixels(Color[] c) { } public void Apply() { } public byte[] EncodeToPNG() { return new byte[0]; } }
    public class GUIContent { public static GUIContent none = new GUIContent(""); public GUIContent(string s) { } } public class GUIStyleState { public Color textColor; } public class GUISkin { public GUIStyle button = new GUIStyle(); }
    public class GUIStyle { public bool wordWrap; public int fontSize; public FontStyle fontStyle; public Font font; public float fixedHeight; public GUIStyleState normal = new GUIStyleState(); public GUIStyle() { } public GUIStyle(GUIStyle s) { } }
    public static class GUI { public static bool enabled = true; public static GUISkin skin = new GUISkin(); } public static class GUIUtility { public static void ExitGUI() { } } public static class Mathf { public static int Max(int a, int b) { return Math.Max(a, b); } }
    public static class Resources { public static T[] FindObjectsOfTypeAll<T>() { return new T[0]; } } public class GUILayoutOption { public float Width; }
    public static class GUILayout
    {
        static float click; static int group, item; static bool open; static readonly List<List<float>> rows = new List<List<float>>(); // 並べる回に覚えた、横の並びごとの幅（0 は、残りを分け合う物）
        public static void Begin(float x) { click = x; group = -1; open = false; if (x < 0) rows.Clear(); GUI.enabled = true; }
        static bool Put(GUILayoutOption[] o, bool push)
        {
            if (!open) return false; var w = o.Where(p => p != null).Select(p => p.Width).FirstOrDefault(); if (click < 0) { rows[group].Add(w); return false; }
            var r = rows[group]; var share = (800 - r.Sum()) / Math.Max(1, r.Count(v => v == 0)); var x = r.Take(item).Sum(v => v == 0 ? share : v); var mine = r[item++] == 0 ? share : w; return push && GUI.enabled && click >= x && click < x + mine;
        }
        public static void BeginHorizontal(params GUILayoutOption[] o) { open = true; group++; item = 0; if (click < 0) rows.Add(new List<float>()); } public static void BeginHorizontal(GUIStyle s, params GUILayoutOption[] o) { } public static void EndHorizontal() { open = false; } // 下の並びだけを数える（着の行は、飾りの付いた並び）
        public static bool Button(string t, GUIStyle s, params GUILayoutOption[] o) { return Put(o, true); } public static void Label(string t, GUIStyle s, params GUILayoutOption[] o) { Put(o, false); } public static void Label(Texture2D t, params GUILayoutOption[] o) { }
        public static bool Toggle(bool v, GUIContent c, params GUILayoutOption[] o) { return v; } public static void Space(float p) { } public static void BeginVertical(params GUILayoutOption[] o) { } public static void BeginVertical(GUIStyle s, params GUILayoutOption[] o) { } public static void EndVertical() { }
        public static Vector2 BeginScrollView(Vector2 v) { return v; } public static void EndScrollView() { } public static GUILayoutOption Width(float w) { return new GUILayoutOption { Width = w }; } public static GUILayoutOption Height(float h) { return null; }
    }
}
namespace UnityEditor
{
    using UnityEngine;
    public class EditorWindow : UnityEngine.Object { public GUIContent titleContent; public Vector2 minSize; public Rect position; public static T CreateInstance<T>() where T : new() { return new T(); } public void ShowUtility() { } public void Focus() { } public void Repaint() { } public void Close() { } }
    public static class EditorStyles { public static GUIStyle label = new GUIStyle(), helpBox = new GUIStyle(); } public static class EditorGUIUtility { public static bool isProSkin = true; } public static class EditorApplication { public static double timeSinceStartup; }
}
namespace UnityEditorInternal { public static class InternalEditorUtility { public static UnityEngine.Color[] ReadScreenPixel(UnityEngine.Vector2 p, int w, int h) { return new UnityEngine.Color[0]; } } }
