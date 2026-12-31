#!/bin/bash
# 常設の反映（BOXP-1548）の、Unity の中で動く台本（argoproj/vrchat-unity/hanei/Hitohako{Retsu,Stage,Update,Line}.cs）の試験。Unity は起動しない。流し方は hitohako-line-test.sh と同じ（本番と同じイメージの中）
# 期待値: 順に流す所は vault の Projects/hitohako-3d/vrchat-standing-reflection-spec.md 4節、性能の段階は vrchat-update-spec.md 8節、自動の答え合わせは face-tracking-spec.md 6.5の表。
# 1) 送る道具の2つのファイルが、scripts/vrchat-unity/hitohako-update/ の物と同じ事
# 2) 順に流す所（HitohakoRetsu）と、答え合わせの行（RankLine・TurnLine）。Unity の部品と、着ごとの台本は代役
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
        var held = new[] { (.4f, .8f), (5.3f, 5.9f) }; var gone = new[] { (.4f, .8f), (1.5f, 2f) }; var none = new (float, float)[0];
        foreach (var (what, want, at, w) in new[] { ("8秒続けて、0.45秒で出て 5.5秒で消える", true, new[] { .45f, 5.5f }, held), ("境目ちょうど", true, new[] { .8f, 5.3f }, held), ("早く出すぎる", false, new[] { .1f, 5.5f }, held), ("遅く出る", false, new[] { .9f, 5.5f }, held), ("早く消える", false, new[] { .45f, 3f }, held), ("5秒を過ぎても消えない", false, new[] { .45f }, held), ("消えた後に、続けたままでまた出る", false, new[] { .45f, 5.5f, 5.9f }, held), ("何も出ない", false, new float[0], held),
            ("1.5秒でやめて、1.7秒で消える", true, new[] { .45f, 1.7f }, gone), ("やめても消えない", false, new[] { .45f, 5.5f }, gone), ("切のままで、何も出ない", true, new float[0], none), ("切なのに出る", false, new[] { .45f }, none) }) Is("自動: " + what, want.ToString(), TurnLine.Fine(at, w).ToString());
        Environment.Exit(bad == 0 ? 0 : 1);
    }
}
CS
"$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -langversion:preview -out:"$T/retsu.exe" "$T/retsu.cs" "$H/HitohakoRetsu.cs"; "$M/bin-linux64/mono" "$T/retsu.exe" "$T/out" || { echo FAILED; exit 1; }
[ "${ONLY:-}" != 2 ] || { echo "all ok（3 は飛ばした）"; exit 0; }
[ "$(id -u)" != 0 ] || { echo "FAIL 3 は root では流せない（docker は -u 1000 で）"; exit 1; }
# 3) 抜き出す側（hitohako-line-test.sh）は、着ごとの台本の入れ物の中だけを取る。だから、順に流す所を、その入れ物の中へ入れておく（中身はそのまま。組み立ての段でしか使わない Clean の中だけを空にする）。一式の名前空間を読む所は、決まった名前に替える
{ awk '/^public static class HitohakoStage$/ {on = 1} {print} on && /^{$/ {exit}' "$H/HitohakoStage.cs"; awk '/^public static class HitohakoRetsu$/ {on = 1} on {print "    " $0} on && /^}$/ {exit}' "$H/HitohakoRetsu.cs" | sed 's/^\( *if (!SessionState.GetBool(K + "second", false)) return;\).*/\1/'; awk 'on {print} /^public static class HitohakoStage$/ {seen = 1} seen && /^{$/ {on = 1}' "$H/HitohakoStage.cs"; } | sed 's/typeof(Kit\.HitohakoBuilder)\.Namespace/"HitohakoAa1"/' > "$T/stage.cs"
[ "$(grep -c 'class HitohakoRetsu$' "$T/stage.cs")" = 1 ] && [ "$(grep -c '"HitohakoAa1"' "$T/stage.cs")" = 1 ] || { echo "FAIL 台本を、試験の形にできない"; exit 1; }
STAGE_SRC="$T/stage.cs" RUN_SRC="$H/kai.sh" bash "$HERE/hitohako-line-test.sh" "$@"
