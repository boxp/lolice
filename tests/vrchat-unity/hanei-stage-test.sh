#!/bin/bash
# 常設の反映（BOXP-1548）の、Unity の中で動く台本（argoproj/vrchat-unity/hanei/Hitohako{Retsu,Stage,Update,Line}.cs）の試験。Unity は起動しない。流し方は hitohako-line-test.sh と同じ（本番と同じイメージの中）
# 期待値: 順に流す所は vault の Projects/hitohako-3d/vrchat-standing-reflection-spec.md 4節、性能の段階は vrchat-update-spec.md 8節、自動の答え合わせは face-tracking-spec.md 6.5の表、薙刀と、着によって有ったり無かったりする部品は naginata-spec.md 12節、胸の2つの決まりは hand-chest-spec.md。
# 1) 送る道具の2つのファイルが、scripts/vrchat-unity/hitohako-update/ の物と同じ事
# 2) 順に流す所（HitohakoRetsu）と、答え合わせの行（RankLine・PictureLine・PartLine・ChestLine・HandLine・TurnLine・BladeLine）。Unity の部品と、着ごとの台本は代役。続けて、着の組み立て（Assemble）と撮った絵の見直し（Drawn）を切り出して、絵の色の決まりを見る
# 3) 更新と読むだけの段。hitohako-line-test.sh の例と並びの全部を、着ごとの台本の本物の入口から流す。検査した時の控えは、kai.sh の made をそのまま動かして作る。引数と DEPTH などは、そのまま渡す（ONLY=2 で 3 を飛ばす）。root では流せない（書き出した物を消せない時の例が、成り立たない）
set -eu; export LC_ALL=C.UTF-8; HERE="$(cd "$(dirname "$0")" && pwd)"; H="${HANEI_SRC:-$(cd "$HERE/../../argoproj/vrchat-unity/hanei" && pwd)}"
M=/opt/unity/Editor/Data/MonoBleedingEdge; T=$(mktemp -d "$( [ -w /dev/shm ] && echo /dev/shm || echo /tmp )/hs.XXXXXX"); trap 'rm -rf "${T:?}"' EXIT
for f in HitohakoUpdate.cs HitohakoLine.cs; do if cmp -s "$H/$f" "$HERE/../../scripts/vrchat-unity/hitohako-update/$f"; then echo "ok   送る道具の写しが、元と同じ: $f"; else echo "FAIL 送る道具の写しが、元と違う: $f"; exit 1; fi; done
cat > "$T/retsu.cs" <<'CS'
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Reflection; using UnityEditor; using UnityEditor.SceneManagement;
namespace UnityEditor
{
    public static class SessionState { public static Dictionary<string, object> D = new Dictionary<string, object>(); public static string GetString(string k, string d) { return D.TryGetValue(k, out var v) ? (string)v : d; } public static void SetString(string k, string v) { D[k] = v; } public static bool GetBool(string k, bool d) { return D.TryGetValue(k, out var v) ? (bool)v : d; } public static void SetBool(string k, bool v) { D[k] = v; } }
    public static class EditorApplication { public static int Exits; public static void Exit(int n) { Exits++; } }
    public static class EditorUtility { public static void UnloadUnusedAssetsImmediate(bool all) { T.Log.Add("手放す"); } }
}
namespace UnityEditor.SceneManagement { public enum NewSceneSetup { EmptyScene } public enum NewSceneMode { Single } public static class EditorSceneManager { public static void NewScene(NewSceneSetup s, NewSceneMode m) { T.Log.Add("空の場面"); } } }
// 着ごとの台本の代役。Build は、始めに Clean を呼び、すぐ終わる・後で終わる（Later）・例外を出す のどれか
public static class HitohakoStage_HitohakoAa1 { public static void Build() { T.Act("a"); } public static void Update() { T.Log.Add("a を起点に更新"); } public static void Verify() { T.Log.Add("a を起点に読む"); } }
public static class HitohakoStage_HitohakoBb2 { public static void Build() { T.Act("b"); } public static void Update() { T.Log.Add("b を起点に更新"); } public static void Verify() { T.Log.Add("b を起点に読む"); } }
public static class HitohakoStage_HitohakoCc3 { public static void Build() { T.Act("c"); } }
static class T
{
    public static List<string> Log = new List<string>(); static Dictionary<string, string> how; static int bad; static string dir;
    public static void Act(string id) { Log.Add(id + " 待ち" + HitohakoRetsu.Settle); HitohakoRetsu.Clean(); HitohakoRetsu.Say(id + " を\n組み立て"); if (how[id] == "例外") throw new InvalidOperationException("だめ"); if (how[id] != "後で") HitohakoRetsu.Ended(how[id]); }
    static void Is(string name, string want, string got) { if (want != got) bad++; Console.WriteLine((want == got ? "ok   " : "FAIL ") + name + (want == got ? "" : "\n       欲しい: " + want + "\n       実際: " + got)); }
    static void New(string ids, string a, string b, string c) { Log.Clear(); SessionState.D.Clear(); EditorApplication.Exits = 0; how = new Dictionary<string, string> { { "a", a }, { "b", b }, { "c", c } }; if (Directory.Exists(dir)) Directory.Delete(dir, true); Directory.CreateDirectory(dir); File.WriteAllText(dir + "/sets.tsv", "a\tHitohakoAa1\tA\nb\tHitohakoBb2\tB\nc\tHitohakoCc3\tC\nd\tHitohakoDd4\tD\n"); foreach (var (k, v) in new[] { ("OUT", dir), ("SETS", dir + "/sets.tsv"), ("IDS", ids) }) Environment.SetEnvironmentVariable("HITOHAKO_" + k, v); }
    static string End(string at) { var f = Path.Combine(dir, at, "end"); return File.Exists(f) ? File.ReadAllText(f).TrimEnd('\n') : "無し"; }
    static string Ends { get { return End("") + "／" + string.Join("／", new[] { "a", "b", "c" }.Select(End)) + "／閉じた" + EditorApplication.Exits; } }
    static void Main(string[] args)
    {
        Console.OutputEncoding = new System.Text.UTF8Encoding(false); dir = args[0];
        New("a b c", "ok 1", "ok 2", "ok 3"); HitohakoRetsu.Build(); Is("3着とも合格: 順に流し、着ごとの結びと、全体の結びを書いて、1回だけ閉じる", "ok 全部合格／ok 1／ok 2／ok 3／閉じた1", Ends);
        Is("1着目は15秒待つ。2着目からは3秒で、その前に、前の着の場面を閉じて手放す", "a 待ち15,b 待ち3,空の場面,手放す,c 待ち3,空の場面,手放す", string.Join(",", Log)); Is("知らせる文は、1行にして足す", "a を 組み立て|b を 組み立て|c を 組み立て", string.Join("|", File.ReadAllLines(dir + "/ui.txt")));
        New("a b c", "ok 1", "failed: 検査に不合格", "ok 3"); HitohakoRetsu.Build(); Is("2着目が不合格でも、3着目へ進む（4節の例）", "failed: 不合格 b／ok 1／failed: 検査に不合格／ok 3／閉じた1", Ends);
        New("a b c", "例外", "ok 2", "例外"); HitohakoRetsu.Build(); Is("始める所で例外が出ても、その着だけが不合格", "failed: 不合格 a c／failed: だめ／ok 2／failed: だめ／閉じた1", Ends);
        New("c a", "ok 1", "ok 2", "ok 3"); HitohakoRetsu.Build(); Is("頼まれた着だけを、頼まれた順に", "ok 全部合格／ok 1／無し／ok 3／閉じた1", Ends); Is("（順番）", "c a", string.Join(" ", Log.Where(l => l.Contains("待ち")).Select(l => l[0])));
        New("b", "ok 1", "ok 2", "ok 3"); HitohakoRetsu.Build(); Is("1着だけでも同じ形", "ok 全部合格／無し／ok 2／無し／閉じた1", Ends);
        New("a d b", "ok 1", "ok 2", "ok 3"); HitohakoRetsu.Build(); Is("台本の写しが無い着は、不合格にして進む", "failed: 不合格 d／ok 1／ok 2／無し／閉じた1", Ends); Is("（その訳）", "failed: 着ごとの台本が無い: HitohakoDd4", End("d"));
        New("a b c", "後で", "後で", "ok 3"); HitohakoRetsu.Build(); Is("着の途中では、まだ何の結びも無い。結果の置き場は、その着の所", "無し／無し／無し／無し／閉じた0 " + Path.Combine(dir, "a"), Ends + " " + HitohakoRetsu.Place);
        Is("覚え書きは、Unity が台本を読み直しても消えない所（SessionState）だけに置く", "", string.Join(",", typeof(HitohakoRetsu).GetFields(BindingFlags.Static | BindingFlags.Public | BindingFlags.NonPublic).Where(f => !f.IsLiteral).Select(f => f.Name)));
        HitohakoRetsu.Ended("failed: 途中で Unity が読み直しをした"); Is("1着目の途中で台本を読み直した: その着だけを不合格にして、次の着へ", "無し／failed: 途中で Unity が読み直しをした／無し／無し／閉じた0", Ends); HitohakoRetsu.Ended("ok 2"); Is("（最後まで）", "failed: 不合格 a／failed: 途中で Unity が読み直しをした／ok 2／ok 3／閉じた1", Ends);
        New("a b c", "後で", "ok 2", "ok 3"); HitohakoRetsu.Build(); File.WriteAllText(dir + "/stop", ""); HitohakoRetsu.Ended("ok 1"); Is("止める印（stop）があれば、次の着を始めずに閉じる", "failed: 途中で止めた／ok 1／無し／無し／閉じた1", Ends);
        New("b a", "ok", "ok", "ok"); HitohakoRetsu.Update(); Is("更新の段: 頼まれた1つ目の着の台本に渡すだけ。結果の置き場は分けない", "b を起点に更新 " + dir, string.Join(",", Log) + " " + HitohakoRetsu.Place); HitohakoRetsu.Ended("要確認 途中"); Is("（結びは、そのまま全体の結び）", "要確認 途中／無し／無し／無し／閉じた1", Ends);
        New("a", "ok", "ok", "ok"); HitohakoRetsu.Verify(); Is("読むだけの段も同じ", "a を起点に読む", string.Join(",", Log));
        const string Line = "合格  SDK の性能ランク（PC。ちびコハコ付き。確認用に外した部品は数えない）: {0}（三角形 {1}）";
        foreach (var (limit, passes) in new[] { ("Medium", "Excellent Good Medium"), ("VeryPoor", "Excellent Good Medium Poor VeryPoor"), ("Poor", ""), ("", "") }) foreach (var rank in new[] { "Excellent", "Good", "Medium", "Poor", "VeryPoor", "None", "" }) Is("性能の段階: 決まり「" + limit + "」で「" + rank + "」", (passes.Split(' ').Contains(rank) && rank != "").ToString(), RankLine.Fine(string.Format(Line, rank, "69,992"), limit).ToString());
        Is("性能の段階: 行が無い", "False", RankLine.Fine(null, "VeryPoor").ToString()); Is("性能の段階: 行の形が違う", "False", RankLine.Fine("合格  Medium", "Medium").ToString());
        foreach (var (what, r, g, b, want) in new[] { ("水色一色", 0, 255, 255, true), ("境目ちょうど", 8, 247, 247, true), ("赤が1つ多い", 9, 255, 255, false), ("緑が1つ少ない", 0, 246, 255, false), ("青が1つ少ない", 0, 255, 246, false), ("白", 255, 255, 255, false), ("黒", 0, 0, 0, false), ("光る線の色", 64, 224, 208, false) }) Is("仮の色: " + what, want.ToString(), PictureLine.Unready((byte)r, (byte)g, (byte)b).ToString());
        foreach (var (what, dots, odd, want) in new[] { ("1点も無い", 490000, 0, true), ("0.1% より少ない", 490000, 489, true), ("0.1% ちょうど", 490000, 490, false), ("全部", 1080000, 1080000, false), ("点の無い絵", 0, 0, false) }) Is("仮の色の量: " + what, want.ToString(), PictureLine.Fine(dots, odd).ToString());
        var held = new[] { (.4f, .8f), (5.3f, 5.9f) }; var gone = new[] { (.4f, .8f), (1.5f, 2f) }; var none = new (float, float)[0];
        foreach (var (what, want, at, w) in new[] { ("8秒続けて、0.45秒で出て 5.5秒で消える", true, new[] { .45f, 5.5f }, held), ("境目ちょうど", true, new[] { .8f, 5.3f }, held), ("早く出すぎる", false, new[] { .1f, 5.5f }, held), ("遅く出る", false, new[] { .9f, 5.5f }, held), ("早く消える", false, new[] { .45f, 3f }, held), ("5秒を過ぎても消えない", false, new[] { .45f }, held), ("消えた後に、続けたままでまた出る", false, new[] { .45f, 5.5f, 5.9f }, held), ("何も出ない", false, new float[0], held),
            ("1.5秒でやめて、1.7秒で消える", true, new[] { .45f, 1.7f }, gone), ("やめても消えない", false, new[] { .45f, 5.5f }, gone), ("切のままで、何も出ない", true, new float[0], none), ("切なのに出る", false, new[] { .45f }, none) }) Is("自動: " + what, want.ToString(), TurnLine.Fine(at, w).ToString());
        // 着によって有ったり無かったりする部品の行: 有る着は、決まった書き出しの行が1つずつ、ちょうど決まった数。無い着は、1行も無い
        string[] full = { "合格  形が3つ", "合格  薙刀: 形が同じ", "合格  薙刀: 重さ 3（5 まで）", "合格  薙刀: 右手の握り", "合格  薙刀: 　すき間 1", "合格  薙刀: 　すき間 2", "合格  ふれる: 棒が2本", "合格  SDK の性能ランク（PC。薙刀付き。）: Medium", "すべて合格" }; string[] Swap(string a, params string[] b) { return full.SelectMany(l => l == a ? b : new[] { l }).ToArray(); } const string Odd = "薙刀の検査が、1つずつそろっていない: ";
        foreach (var (what, has, lines, want) in new[] { ("有る着で、全部ある", true, full, ""), ("有る着で、1行足りない", true, Swap(full[2]), "薙刀の検査が 4件（5件のはず）"), ("有る着で、1行多い", true, Swap(full[2], full[2], "合格  薙刀: ほか"), "薙刀の検査が 6件（5件のはず）"), ("数は同じで、2回出るはずの行が1回だけ", true, Swap(full[5], "合格  薙刀: ほか"), Odd + "　すき間 "), ("数は同じで、1行が別の言葉", true, Swap(full[1], "合格  薙刀: ほか"), Odd + "形が同じ"), ("数は同じで、同じ行が2つ", true, Swap(full[2], full[1]), Odd + "形が同じ"), ("有る着で、1行が不合格", true, Swap(full[3], "不合格 薙刀: 右手の握り"), "薙刀の検査が 4件（5件のはず）"), ("有る着で、1行も無い", true, new[] { full[0], full[6] }, "薙刀の検査が 0件（5件のはず）"),
            ("無い着で、1行も無い（ほかの部品の行と、文の中の「薙刀」は数えない）", false, new[] { full[0], full[6], full[7], "合格  メニューに「薙刀: 出す」がある" }, ""), ("無い着なのに、行がある", false, new[] { full[0], full[1] }, "薙刀の無い着なのに、薙刀の検査が 1件ある"), ("無い着なのに、不合格の行がある", false, new[] { "不合格 薙刀: 台本が無い" }, "薙刀の無い着なのに、薙刀の検査が 1件ある") }) Is("部品の行: " + what, want, PartLine.Wrong(lines, "薙刀", has, "形が同じ", "重さ ", "右手の", "　すき間 ", "　すき間 "));
        // 胸の2つの決まり（hand-chest-spec の「常設の段が、胸の2つの決まりを見分ける」の表）。表の印で決まりを選び、その決まりの行だけが1回ずつ。ほかの決まりの行が混じれば止める
        string calm = "合格  胸元は控えめに付いて行くだけ（曲がる上限 3 度、手に反応しない）", mild = "合格  胸元の揺れは3度まで、接触は本人の手だけ", mine = "合格  手の接触は自分だけ。前腕の追加なし", size = "合格  手の当たりの大きさ、位置、揺れ方が一式の設定どおり", other = "合格  ふれる: 前腕の当たりが左右1本ずつ";
        foreach (var (what, no, own, touch, whole, rows, fine) in new[] { ("触れない着", true, false, true, true, new[] { calm, other }, true), ("触れない着（ふれるの検査が無い前の版）", true, false, false, true, new[] { calm }, true), ("触れない着の書き出し", true, false, true, false, new[] { other }, true), ("自分の手だけの着", true, true, true, true, new[] { mild, mine, size, other }, true), ("自分の手だけの着の書き出し", true, true, true, false, new[] { mine, size, other }, true),
            ("触れない着に、胸元の行が無い", true, false, true, true, new[] { other }, false), ("触れない着に、胸元の行が2つ", true, false, true, true, new[] { calm, calm }, false), ("触れない着が、自分の手だけの行を出す", true, false, true, true, new[] { mild }, false), ("触れない着に、手の行が混じる", true, false, true, true, new[] { calm, mine }, false), ("触れない着の書き出しに、当たりの行が混じる", true, false, true, false, new[] { size }, false),
            ("自分の手だけの着が、触れない行を出す", true, true, true, true, new[] { calm, mine, size }, false), ("自分の手だけの着に、胸元の行が無い", true, true, true, true, new[] { mine, size }, false), ("自分の手だけの着に、両方の胸元の行", true, true, true, true, new[] { calm, mild, mine, size }, false), ("自分の手だけの着に、手の行が無い", true, true, true, true, new[] { mild, size }, false), ("自分の手だけの着に、当たりの行が無い", true, true, true, true, new[] { mild, mine }, false), ("自分の手だけの着に、手の行が2つ", true, true, true, true, new[] { mild, mine, mine, size }, false), ("自分の手だけの着の書き出しに、手の行が無い", true, true, true, false, new[] { size }, false), ("自分の手だけの着なのに、ふれるの検査が無い", true, true, false, true, new[] { mild, mine, size }, false),
            ("だれの手にも反応する着（行は触れない着と同じ）", false, false, true, true, new[] { calm }, false), ("触れない印だけが抜けた着（行は自分の手だけの着と同じ）", false, true, true, true, new[] { mild, mine, size }, false) }) Is("胸の行: " + what, fine.ToString(), (ChestLine.Wrong(rows, no, own, touch, whole) == "").ToString());
        Is("胸の行: 止まる訳に、行と数が出る", "胸の検査が、「自分の手だけ」の着と合わない: 「手の接触は自分だけ。」が 0件（1件のはず）", ChestLine.Wrong(new[] { mild, size }, true, true, true, true)); Is("胸の行: 止まる訳（決まりに無い印）", "胸の揺れの印が、「触れない」でも「自分の手だけ」でもない", ChestLine.Wrong(new[] { calm }, false, false, true, true));
        // 触れ方の設定: 印ごとに、合う設定だけを書き出し、ほかの組は全部「違う」。並びは「接触 自分 ほかの人 つかむ 固定」。接触が Other でない時は、自分・ほかの人の入切は使われない
        string[] three = { "False", "True", "Other" }; bool[] two = { false, true };
        foreach (var (what, no, own, want) in new[] { ("印なし", false, false, "True * * True False"), ("触れない", true, false, "False * * False False"), ("自分の手だけ（胸）", true, true, "Other True False False False"), ("自分の手だけ（リボン）", false, true, "Other True False False False") })
        {
            var w = want.Split(' '); var miss = new List<string>(); var fits = 0; foreach (var hit in three) foreach (var self in two) foreach (var others in two) foreach (var grab in three) foreach (var pose in three) { var now = new[] { hit, self.ToString(), others.ToString(), grab, pose }; var fit = now.Select((x, i) => w[i] == "*" || w[i] == x).All(x => x); if (fit) fits++; if (HandLine.Fine(no, own, hit, self, others, grab, pose) != fit) miss.Add(string.Join(" ", now)); }
            Is("触れ方の設定: " + what + "。108 とおりのうち、合うのは " + want, (w[1] == "*" ? 4 : 1) + " ", fits + " " + string.Join(" / ", miss));
        }
        // 薙刀と返すの2つの入切が作る4つの状態の間を、1回に1つずつ切り替える 8 とおりの移り方を、ちょうど1回ずつ通る。答えは、並びではなく「薙刀が切なら手ぶら。入なら、返すが切でこぶしの側・入で手首の側」から出す
        const string Hold = "HitohakoNaginata", Flip = "HitohakoNaginataKaesu"; bool hold = false, flip = false; var trips = new HashSet<string>(); string Rule() { return !hold ? "手ぶら" : flip ? "持つ・刃は手首の側" : "持つ・刃はこぶしの側"; } var step = 0; Is("薙刀: 着た直後", Rule(), BladeLine.Empty);
        foreach (var (name, on, want) in BladeLine.Steps)
        {
            step++; Is("薙刀 " + step + "手目: 2つの入切のどちらかを、いまと違う値にする", "True", ((name == Hold || name == Flip) && on == ((name == Hold ? hold : flip) ? 0 : 1)).ToString()); var from = hold + "/" + flip; if (name == Hold) hold = on == 1; else flip = on == 1; Is("薙刀 " + step + "手目: " + (name == Hold ? "薙刀" : "返す") + (on == 1 ? "を入れる" : "を切る"), Rule(), want); trips.Add(from + ">" + hold + "/" + flip);
        }
        Is("薙刀: 8手で、8とおりの移り方を全部通り、着た直後に戻る", "8 8 False False", BladeLine.Steps.Length + " " + trips.Count + " " + hold + " " + flip);
        foreach (var (shown, edge, want) in new[] { (false, 1f, "手ぶら"), (false, -1f, "手ぶら"), (true, 1f, "持つ・刃はこぶしの側"), (true, .95f, "持つ・刃はこぶしの側"), (true, -1f, "持つ・刃は手首の側"), (true, -.95f, "持つ・刃は手首の側"), (true, 0f, "持つ・刃の向きが途中"), (true, .7f, "持つ・刃の向きが途中"), (true, -.7f, "持つ・刃の向きが途中"), (true, float.NaN, "持つ・刃の向きが途中") }) Is("薙刀の見え方: " + (shown ? "出ている" : "隠れている") + "・刃の向き " + edge, want, BladeLine.Seen(shown, edge));
        // 手の合図: 右手は、持っている間はどの合図でも「握る」。左手は、持っていて、合図がグー（1）の時だけ「添える」。しまっている間は、どちらも出ない
        foreach (var (on, right, want) in new[] { (true, true, "0,1,2,3,4,5,6,7"), (true, false, "1"), (false, true, ""), (false, false, "") }) Is("手の合図: " + (on ? "持つ" : "手ぶら") + "・" + (right ? "右手の「握る」" : "左手の「添える」") + "が出る合図", want, string.Join(",", Enumerable.Range(0, 8).Where(g => BladeLine.Grips(on, right, g))));
        Environment.Exit(bad == 0 ? 0 : 1);
    }
}
CS
"$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -langversion:preview -out:"$T/retsu.exe" "$T/retsu.cs" "$H/HitohakoRetsu.cs"; "$M/bin-linux64/mono" "$T/retsu.exe" "$T/out" || { echo FAILED; exit 1; }
# 着の組み立てと、撮った絵の見直し（仕様の4節の6）。台本から2つの手続きをそのまま切り出す。代役の撮影は、本物の Unity と同じに、「できるのを待たない」設定が入っている間は、仮の色で描く
cut() { awk -v h="    static void $1(" 'index($0, h) == 1 {on = 1} on {print} on && /^    }$/ {exit}' "$H/HitohakoStage.cs"; }
{ cat <<'CS'
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Reflection; using UnityEditor; using UnityEditor.SceneManagement; using UnityEngine;
namespace UnityEngine
{
    public class Object { public static int Open; public static void DestroyImmediate(object o) { Open--; } } public class GameObject : Object { public GameObject gameObject { get { return this; } } } public struct Color32 { public byte r, g, b; } public static class SystemInfo { public static string graphicsDeviceName = "代役"; }
    public class Texture2D : Object // 代役の絵の中身は「点の数 仮の色の点の数」
    {
        Color32[] dots; public Texture2D(int w, int h) { Open++; } public Color32[] GetPixels32() { return dots; }
        public bool LoadImage(byte[] b) { var w = System.Text.Encoding.UTF8.GetString(b).Split(' '); if (w.Length != 2) return false; dots = Enumerable.Range(0, int.Parse(w[0])).Select(i => i < int.Parse(w[1]) ? new Color32 { g = 255, b = 255 } : new Color32 { r = 247, g = 247, b = 250 }).ToArray(); return true; }
    }
}
namespace UnityEditor { public static class ShaderUtil { public static bool allowAsyncCompilation; } }
namespace UnityEditor.SceneManagement { public enum NewSceneSetup { DefaultGameObjects } public enum NewSceneMode { Single } public static class EditorSceneManager { public static string NewScene(NewSceneSetup s, NewSceneMode m) { return "場面"; } public static bool SaveScene(string s, string at) { return true; } } }
namespace Kit { public static class HitohakoBuilder { public static GameObject Build() { return new GameObject(); } } public static class HitohakoFaceTracking { public static void Add(GameObject g) { } } public static class HitohakoChecker { public static void AddKohako(GameObject g) { } } }
static class T
{
    const string Cover = "00_hyoushi", Scene = "無い場面"; static string dir; static int bad, spots; static bool lost, torn; static readonly List<string> log = new List<string>();
    static string Out(string n) { return Path.Combine(dir, n); } static void Say(string s) { } static bool Armed { get { return false; } } static MethodInfo Own(string n) { return null; } static void Only() { } static GameObject Fresh() { return new GameObject(); }
    static void Snap(string name, int odd) { File.WriteAllText(Out("shots/" + name + ".png"), "2000 " + (ShaderUtil.allowAsyncCompilation ? 460 : odd)); }
    static void Judge(GameObject g) { log.Add("検査"); } static void Shots(GameObject g) { log.Add("確認の絵"); Snap("01_stand_0", 0); Snap("03_face_smile", spots); } static void Faces(GameObject g) { log.Add("追従の絵"); Snap("07_follow_00", 0); if (torn) File.WriteAllText(Out("shots/07_follow_01.png"), "壊れ"); } static void Looks(GameObject g) { log.Add("表紙"); if (!lost) Snap(Cover, 0); }
    static string Try(bool left, int odd = 0, bool noCover = false, bool broken = false) { if (Directory.Exists(dir)) Directory.Delete(dir, true); Directory.CreateDirectory(Out("shots")); log.Clear(); UnityEngine.Object.Open = 0; ShaderUtil.allowAsyncCompilation = left; spots = odd; lost = noCover; torn = broken; try { Assemble(); return "合格"; } catch (Exception e) { return e.Message; } }
    static void Is(string name, string want, string got) { if (want != got) bad++; Console.WriteLine((want == got ? "ok   " : "FAIL ") + name + (want == got ? "" : "\n       欲しい: " + want + "\n       実際: " + got)); }
    static void Main(string[] args)
    {
        Console.OutputEncoding = new System.Text.UTF8Encoding(false); dir = args[0];
        Is("絵: 1着目（設定は、はじめから切れている）", "合格", Try(false)); Is("（順番。検査の後に撮る）", "検査,確認の絵,追従の絵,表紙", string.Join(",", log)); Is("（読み直した絵は、全部手放す）", "0", UnityEngine.Object.Open.ToString());
        Is("絵: 2着目（前の着の書き出しの用意が、待たない設定を残している）でも、ふつうの色で写る（6節の34）", "合格", Try(true)); Is("（撮る前に切ってある）", "False", ShaderUtil.allowAsyncCompilation.ToString());
        Is("絵: 1枚でも、仮の色が 0.1% あれば不合格", "絵 4枚のうち 1枚に、シェーダーができる前の仮の色（水色）が写っている: 03_face_smile", Try(false, 2)); Is("絵: 仮の色が 0.1% より少なければ合格", "合格", Try(false, 1));
        Is("絵: 読めない絵があれば不合格", "撮った絵を読めない: 07_follow_01.png", Try(false, 0, false, true)); Is("絵: 表紙が無ければ不合格", "表紙の絵を撮れない", Try(false, 0, true)); Environment.Exit(bad == 0 ? 0 : 1);
    }
CS
cut Assemble; cut Drawn; echo '}'; awk '/^public static class PictureLine$/ {on = 1} on {print} on && /^}$/ {exit}' "$H/HitohakoRetsu.cs"; } > "$T/e.cs"; [ "$(grep -c '^    static void \(Assemble\|Drawn\)()' "$T/e.cs")" = 2 ] || { echo "FAIL 組み立ての手続きを切り出せない"; exit 1; }
"$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -langversion:preview -out:"$T/e.exe" "$T/e.cs"; "$M/bin-linux64/mono" "$T/e.exe" "$T/e" || { echo FAILED; exit 1; }
[ "${ONLY:-}" != 2 ] || { echo "all ok（3 は飛ばした）"; exit 0; }
[ "$(id -u)" != 0 ] || { echo "FAIL 3 は root では流せない（docker は -u 1000 で）"; exit 1; }
# 3) 抜き出す側（hitohako-line-test.sh）は、着ごとの台本の入れ物の中だけを取る。だから、順に流す所を、その入れ物の中へ入れておく（中身はそのまま。組み立ての段でしか使わない Clean の中だけを空にする）。一式の名前空間を読む所は、決まった名前に替える
{ awk '/^public static class HitohakoStage$/ {on = 1} {print} on && /^{$/ {exit}' "$H/HitohakoStage.cs"; awk '/^public static class HitohakoRetsu$/ {on = 1} on {print "    " $0} on && /^}$/ {exit}' "$H/HitohakoRetsu.cs" | sed 's/^\( *if (!SessionState.GetBool(K + "second", false)) return;\).*/\1/'; awk 'on {print} /^public static class HitohakoStage$/ {seen = 1} seen && /^{$/ {on = 1}' "$H/HitohakoStage.cs"; } | sed 's/typeof(Kit\.HitohakoBuilder)\.Namespace/"HitohakoAa1"/' > "$T/stage.cs"
[ "$(grep -c 'class HitohakoRetsu$' "$T/stage.cs")" = 1 ] && [ "$(grep -c '"HitohakoAa1"' "$T/stage.cs")" = 1 ] || { echo "FAIL 台本を、試験の形にできない"; exit 1; }
STAGE_SRC="$T/stage.cs" RUN_SRC="$H/kai.sh" bash "$HERE/hitohako-line-test.sh" "$@"
