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

// 撮った絵に、シェーダーができる前の仮の色が写っているか。Unity は、できるまでの形を水色一色（0,255,255）で描く。本物の絵で測ると、ふつうの絵 613枚は全部 0%、仮の色の絵 453枚は、いちばん少ない物で 5.7%（BOXP-1536）。この色を本当に使う着ができたら、見分け方を変える
public static class PictureLine
{
    public static bool Unready(byte r, byte g, byte b) { return r <= 8 && g >= 247 && b >= 247; } // その点が仮の色か
    public static bool Fine(int dots, int unready) { return dots > 0 && unready * 1000L < dots; } // 仮の色が、絵の 0.1% より少ないか
}

// 着によって有ったり無かったりする部品（薙刀・ふれる）の、検査の行の数え合わせ（naginata-spec の12節）。行の形は「合格  <部品>: …」。heads: その部品がある着で出る行の、書き出しの全部（同じ書き出しの行が2つ出る物は、2回並べる）。返すのは、合わない訳（合っていれば空）
public static class PartLine
{
    public static string Wrong(IEnumerable<string> lines, string part, bool has, params string[] heads)
    {
        var good = "合格  " + part + ": "; var mine = lines.Where(l => l.StartsWith(good, StringComparison.Ordinal)).Select(l => l.Substring(good.Length)).ToArray();
        if (!has) { var n = mine.Length + lines.Count(l => l.StartsWith("不合格 " + part + ": ", StringComparison.Ordinal)); return n == 0 ? "" : part + "の無い着なのに、" + part + "の検査が " + n + "件ある"; }
        if (mine.Length != heads.Length) return part + "の検査が " + mine.Length + "件（" + heads.Length + "件のはず）";
        var odd = heads.FirstOrDefault(h => mine.Count(l => l.StartsWith(h, StringComparison.Ordinal)) != heads.Count(x => x == h)); return odd == null ? "" : part + "の検査が、1つずつそろっていない: " + odd;
    }
}

// 胸の揺れの2つの決まり（hand-chest-spec の「常設の段が、胸の2つの決まりを見分ける」）。一式の表の印（noTouch・own）で、「触れない」着か「自分の手だけ」の着かを決め、その決まりの行だけが1回ずつ出ているかを見る。「ふれる: 」で始まる行は、PartLine が数える。whole: 検査の全部の行か（書き出した物では、ふれるの検査だけを流すので、胸元の行は無い）。返すのは、合わない訳（合っていれば空）
public static class ChestLine
{
    const string Still = "触れない", Mine = "自分の手だけ";
    static readonly (string kind, bool sway, string head)[] Rows = { (Still, true, "胸元は控えめに付いて行くだけ"), (Mine, true, "胸元の揺れは3度まで、接触は本人の手だけ"), (Mine, false, "手の接触は自分だけ。"), (Mine, false, "手の当たりの大きさ、位置、揺れ方が") };
    public static string Wrong(IEnumerable<string> lines, bool noTouch, bool own, bool touch, bool whole)
    {
        if (!noTouch) return "胸の揺れの印が、「触れない」でも「自分の手だけ」でもない"; if (own && !touch) return "胸が「自分の手だけ」の着なのに、ふれるの検査が無い";
        var kind = own ? Mine : Still; var all = lines.ToArray();
        foreach (var r in Rows) { var n = all.Count(l => l.StartsWith("合格  " + r.head, StringComparison.Ordinal)); var want = r.kind == kind && (whole || !r.sway) ? 1 : 0; if (n != want) return "胸の検査が、「" + kind + "」の着と合わない: 「" + r.head + "」が " + n + "件（" + want + "件のはず）"; }
        return "";
    }
}

// 揺れの部品1つの、触れ方の設定が、一式の表の印のとおりか。own: 自分の手だけ（つかめない）。noTouch: 触れない。印なし: 前からの物で、だれの手にも触れて、つかめる。固定（pose）は、いつも切
public static class HandLine
{
    public static bool Fine(bool noTouch, bool own, string hit, bool self, bool others, string grab, string pose)
    {
        var want = own ? "Other" : noTouch ? "False" : "True"; return hit == want && (!own || self && !others) && grab == (own || noTouch ? "False" : "True") && pose == "False";
    }
}

// 合図の顔で自動の試しの答え合わせ。at: 合図を入れてから、出た時・消えた時の秒を順に並べた物。want: その順の、早くてもこの秒・遅くてもこの秒。回数が違えば違う（消えた後にまた出た、など）
public static class TurnLine
{
    public static bool Fine(IList<float> at, IList<(float from, float to)> want) { return at.Count == want.Count && at.Select((t, i) => t >= want[i].from && t <= want[i].to).All(x => x); }
}

// 薙刀の出し入れ・刃の向き・手の合図の決まり（naginata-spec の12節）。Steps は「8手」の表（切り替える設定・入れる値・その後の見え方）。edge は、立ち姿の手から見た刃の向きの、体の右への分（ふつうは +1 = こぶしの側、返すと -1 = 手首の側）
public static class BladeLine
{
    public const string Empty = "手ぶら", Fist = "持つ・刃はこぶしの側", Wrist = "持つ・刃は手首の側", Halfway = "持つ・刃の向きが途中"; const string Hold = "HitohakoNaginata", Flip = "HitohakoNaginataKaesu";
    public static readonly (string name, int on, string want)[] Steps = { (Hold, 1, Fist), (Flip, 1, Wrist), (Hold, 0, Empty), (Flip, 0, Empty), (Flip, 1, Empty), (Hold, 1, Wrist), (Flip, 0, Fist), (Hold, 0, Empty) };
    public static string Seen(bool shown, float edge) { return !shown ? Empty : edge > .9f ? Fist : edge < -.9f ? Wrist : Halfway; }
    // その手が柄を握るか: 右手は、持っている間はどの合図でも。左手は、持っていて、合図がグー（1）の時だけ。一式の表の「どの合図で握るか」は使わない（表が間違っていても気付けるように）
    public static bool Grips(bool hold, bool right, int gesture) { return hold && (right || gesture == 1); }
}
