// 1回の Unity で、頼まれた着を順に流す、いちばん外側（BOXP-1548。常設の反映の台本の一部）。kai.sh が一時的にプロジェクトへ置き、-executeMethod で起こし、終わったら消す。
// 仕様: Obsidian vault Projects/hitohako-3d/vrchat-standing-reflection-spec.md の4節。
// - Build: 着ごとの台本（HitohakoStage_<置く場所>。HitohakoStage.cs の写し）を、着の一覧の順に1つずつ起こす。1着が不合格でも、次の着へ進む。結果は着ごとの置き場（<OUT>/<着>/）に分け、その着が終わるたびに <OUT>/<着>/end を書く。
// - Update・Verify: 何体でも1つの進行役が流すので、頼まれた1つ目の着の台本に渡すだけ。
// - 最後まで流れた時だけ <OUT>/end を書いて閉じる。途中で Unity が落ちたら end が無いので、流す側（kai.sh）が、この回の着を全部外して、1着ずつやり直す。
// - 途中で Unity が台本を読み直したら、その時の着を不合格にして、次の着へ進む（覚え書きは、読み直しでも消えない SessionState に置く）。
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Reflection; using System.Text.RegularExpressions;
using UnityEditor; using UnityEditor.SceneManagement;

public static class HitohakoRetsu
{
    const string K = "hanei.retsu.";
    static string Env(string n) { return Environment.GetEnvironmentVariable("HITOHAKO_" + n); }
    static string[] Words(string s) { return (s ?? "").Split(new[] { ' ' }, StringSplitOptions.RemoveEmptyEntries); }
    static string Now { get { return SessionState.GetString(K + "now", ""); } set { SessionState.SetString(K + "now", value); } } // 組み立てている着。更新と読むだけの段では空

    public static bool Building { get { return SessionState.GetBool(K + "building", false); } }
    public static string Place { get { return Building ? Path.Combine(Env("OUT"), Now) : Env("OUT"); } } // いまの着の、結果の置き場
    public static double Settle { get { return SessionState.GetBool(K + "second", false) ? 3 : 15; } } // 始める前に待つ秒。1着目は、Unity が開いた直後なので長い
    public static void Say(string s) { File.AppendAllText(Path.Combine(Env("OUT"), "ui.txt"), s.Replace("\n", " ") + "\n"); } // 流す側が、記録に出す

    public static void Build() { SessionState.SetBool(K + "building", true); SessionState.SetBool(K + "second", false); SessionState.SetString(K + "left", Env("IDS")); SessionState.SetString(K + "bad", ""); Step(); }
    public static void Update() { SessionState.SetBool(K + "building", false); Call(Words(Env("IDS"))[0], "Update"); }
    public static void Verify() { SessionState.SetBool(K + "building", false); Call(Words(Env("IDS"))[0], "Verify"); }

    static void Call(string id, string what)
    {
        var folder = File.ReadAllLines(Env("SETS")).Select(l => l.Split('\t')).Single(c => c[0] == id)[1]; var stage = typeof(HitohakoRetsu).Assembly.GetType("HitohakoStage_" + folder); if (stage == null) throw new Exception("着ごとの台本が無い: " + folder);
        stage.GetMethod(what, BindingFlags.Public | BindingFlags.Static).Invoke(null, null);
    }
    static void Step() // 残りの1つ目を起こす。無ければ、結びの文を書いて閉じる
    {
        var left = Words(SessionState.GetString(K + "left", "")); var bad = SessionState.GetString(K + "bad", "");
        if (left.Length == 0) { Close(bad == "" ? "ok 全部合格" : "failed: 不合格" + bad); return; }
        if (File.Exists(Path.Combine(Env("OUT"), "stop"))) { Close("failed: 途中で止めた"); return; }
        SessionState.SetString(K + "left", string.Join(" ", left.Skip(1))); Now = left[0]; Directory.CreateDirectory(Place);
        try { Call(Now, "Build"); } catch (Exception e) { Ended("failed: " + (e.InnerException ?? e).Message); }
    }
    public static void Ended(string result) // 着ごとの台本が、終わりに1回だけ呼ぶ
    {
        if (!Building) { Close(result); return; }
        File.WriteAllText(Path.Combine(Place, "end"), result.Replace("\n", " ") + "\n"); if (!result.StartsWith("ok", StringComparison.Ordinal)) SessionState.SetString(K + "bad", SessionState.GetString(K + "bad", "") + " " + Now);
        SessionState.SetBool(K + "second", true); Step();
    }
    static void Close(string result) { File.WriteAllText(Path.Combine(Env("OUT"), "end"), result.Replace("\n", " ") + "\n"); EditorApplication.Exit(0); }
    public static void Clean() // 前の着の場面を閉じて、使った物を手放す（1着目では何もしない）。前の着の処理が全部終わった後の、次の着の始めに呼ぶ
    {
        if (!SessionState.GetBool(K + "second", false)) return; EditorSceneManager.NewScene(NewSceneSetup.EmptyScene, NewSceneMode.Single); EditorUtility.UnloadUnusedAssetsImmediate(true); GC.Collect();
    }
}

// 配布物の検査の「SDK の性能ランク（PC。ちびコハコ付き。…）: <段階>（…）」の行が、着の決まりに合うか
public static class RankLine
{
    public static bool Fine(string line, string limit)
    {
        var rank = Regex.Match(line ?? "", @"）: ([A-Za-z]+)（").Groups[1].Value; var good = new[] { "Excellent", "Good", "Medium" }.Contains(rank);
        return limit == "Medium" ? good : limit == "VeryPoor" && (good || rank == "Poor" || rank == "VeryPoor");
    }
}

// 合図の顔で自動の試しの答え合わせ。at: 合図を入れてから、出た時・消えた時の秒を順に並べた物。want: その順の、早くてもこの秒・遅くてもこの秒。回数が違えば違う（消えた後にまた出た、など）
public static class TurnLine
{
    public static bool Fine(IList<float> at, IList<(float from, float to)> want) { return at.Count == want.Count && at.Select((t, i) => t >= want[i].from && t <= want[i].to).All(x => x); }
}
