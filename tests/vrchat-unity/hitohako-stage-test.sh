#!/bin/bash
# 検査の台本（argoproj/vrchat-unity/hitohako/HitohakoStage.cs）のうち、Unity に触らない決まりの試験（BOXP-1530）。本番と同じイメージの中で流す: bash tests/vrchat-unity/hitohako-stage-test.sh。仕組み（hitohako/）を外す時に、一緒に外す
# 期待値は、Obsidian vault Projects/hitohako-3d/ の vrchat-upload-spec.md 12節（「足した表情の検査」の表・例・性能の段階）と、face-tracking-spec.md の 6.2（入切）・6.5（秒）の表から決めた
# 台本から、配布物の検査の読み方（Judge）・性能の段階（RankLine）・入切（SwitchLine）・自動の答え合わせ（TurnLine）を抜き出し、そのまま組み立てて動かす。STAGE_SRC で、別の台本を試せる
# 配布物の検査そのもの・書き出した物を開き直す所・合図の顔で自動の動きは Unity が要るので、ここでは見ない（組み立ての段で、本物の Unity で見る）
set -eu; export LC_ALL=C.UTF-8; S="${STAGE_SRC:-$(cd "$(dirname "$0")/../../argoproj/vrchat-unity/hitohako" && pwd)/HitohakoStage.cs}"
M=/opt/unity/Editor/Data/MonoBleedingEdge; T=$(mktemp -d "$( [ -w /dev/shm ] && echo /dev/shm || echo /tmp )/hs.XXXXXX"); trap 'rm -rf "${T:?}"' EXIT; tr -d '\r' < "$S" > "$T/s.cs"
{ cat <<'CS'
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Text.RegularExpressions; using VRC.SDK3.Avatars.ScriptableObjects; using Kit = Kari;
namespace Kari { static class HitohakoChecker { public static int Bad; public static int Check(GameObject go) { return Bad; } } } // 一式の検査の代役。不合格の数を返す
namespace VRC.SDK3.Avatars.ScriptableObjects { public class VRCExpressionParameters { public enum ValueType { Int, Float, Bool } public class Parameter { public string name; public ValueType valueType; public bool saved, networkSynced; public float defaultValue; } } } // SDK の入切の表と同じ形（型が合う事は、本物の部品で組み立てる検査で見る）
class GameObject { }
static class HitohakoStage
{
    class Outfit { public string Rank; } static Outfit cur; const string Root = "."; static string Out(string n) { return "out-" + n; } public static string Said; static void Say(string s) { Said = s; }
    public static string Try(string rank, int bad, params string[] lines) { cur = new Outfit { Rank = rank }; Kari.HitohakoChecker.Bad = bad; Said = null; File.WriteAllLines("検査結果.txt", lines); try { Judge(null); return "合格"; } catch (Exception e) { return e.Message; } }
CS
  grep -E '^    (const int TrackingChecks|static readonly string\[\] (SwayChecks|KohakoChecks)) = ' "$T/s.cs"; awk '/^    static void Judge[(]GameObject go[)]/ {on=1} on {print} on && /^    }$/ {exit}' "$T/s.cs"; echo '}'
  awk '/^public static class (RankLine|TurnLine|SwitchLine)$/ {on=1} on {print} /^}$/ {on=0}' "$T/s.cs"; cat <<'CS'
static class T
{
    static int bad; static void Is(string name, bool ok) { if (!ok) bad++; Console.WriteLine((ok ? "ok   " : "FAIL ") + name); }
    static VRCExpressionParameters.Parameter P(string name, bool saved, bool synced, float first = 0, VRCExpressionParameters.ValueType type = VRCExpressionParameters.ValueType.Bool) { return new VRCExpressionParameters.Parameter { name = name, saved = saved, networkSynced = synced, defaultValue = first, valueType = type }; }
    static void Main()
    {
        Console.OutputEncoding = new System.Text.UTF8Encoding(false); const string Rank = "SDK の性能ランク（PC。ちびコハコ付き。三角形のほかは Medium 以上）: {0}（三角形 69947）";
        // ---- 配布物の検査。行は、3着を更新した時（BOXP-1519）に本物の Unity が書いた物と同じ形
        var face = new[] { "の形 52＋6 個", ": 部品 2 個が、直した写しを使う", ": 目と口の自動を決めるのは、ひとはこの制御表だけ", ": 表情と自動の切り替え 11 層", ": 表情を選んだ時に追従を止める層が、部品のいちばん後ろにある", ": 入り切りの型がそろっている", ": メニューに「合図の顔で自動（試し）」がある（はじめは切）", ": 同期する量 174 / 256" }.Select(s => "合格  顔の追従" + s).ToArray();
        var rest = new[] { "合格  Humanoid として有効", "合格  揺れの二重設定がない", "合格  胸元は控えめに付いて行くだけ（曲がる上限 3 度、手に反応しない）", "合格  ちびコハコの肩の場所（横 36.8cm・前 23cm。ずれ 1.1mm、1cm以内）", "合格  ちびコハコは上の胸の骨に付く（首を振っても振り回されない）", "合格  ちびコハコの切り替えは、マスク無しで FX の一番上に入る", "合格  ちびコハコの動きは、ちびコハコだけを動かす", "合格  ちびコハコの揺れ1つと制約 8 個", "合格  メニューの一番上に「ちびコハコ」が並ぶ（全部で 5 個、8 個まで）", "合格  ちびコハコのメニューに「よぶ」があり、まだ受け取る相手のいない「会話をはじめる」は無い" };
        Func<string, string[]> end = r => new[] { "合格  " + string.Format(Rank, r), "      Overall: " + r, "すべて合格", "ここで分かるのは Unity 上の設定まで。VRChat の中での見え方と動きは、Build & Test で本人が確かめる。" }; var all = rest.Concat(face).Concat(end("Medium")).ToArray();
        Is("表情を足した一式（「顔の追従」が8件）は通り、件数を記録に出す", HitohakoStage.Try("Medium", 0, all) == "合格" && HitohakoStage.Said.Contains("合格 19件（うち顔の追従 8件、ちびコハコ 8件）、不合格 0件"));
        var plain = HitohakoStage.Try("Medium", 0, all.Where(l => !l.Contains("合図の顔で自動")).ToArray()); Is("表情の入っていない一式（「顔の追従」が7件）は、送らずに止まる", plain.Contains("顔の追従の検査が 7件") && plain.Contains("8件のはず"));
        Is("「顔の追従」が9件でも止まる", HitohakoStage.Try("Medium", 0, all.Concat(new[] { "合格  顔の追従: 知らない項目" }).ToArray()) != "合格");
        Is("検査に不合格があれば、どの項目かを書いて止まる", HitohakoStage.Try("Medium", 1, all.Select(l => l.Contains("入り切りの型") ? "不合格 顔の追従: 入り切りの型がそろっている（違う: X）" : l == "すべて合格" ? "不合格 1 件" : l).ToArray()).EndsWith("不合格 顔の追従: 入り切りの型がそろっている（違う: X）"));
        Is("検査が 0件と言っても、不合格の行があれば止まる", HitohakoStage.Try("Medium", 0, all.Concat(new[] { "不合格 何か" }).ToArray()) != "合格");
        foreach (var gone in rest.Skip(1)) Is("この行が無ければ止まる: " + gone.Substring(4), HitohakoStage.Try("Medium", 0, all.Where(l => l != gone).ToArray()) != "合格");
        // ---- 性能の段階。訓練着は Medium 以上
        foreach (var rank in new[] { "Excellent", "Good", "Medium", "Poor", "VeryPoor", "None", "" }) Is("性能の段階が「" + rank + "」: " + (rank == "Excellent" || rank == "Good" || rank == "Medium" ? "通る" : "止まる"), (HitohakoStage.Try("Medium", 0, rest.Concat(face).Concat(end(rank)).ToArray()) == "合格") == (rank == "Excellent" || rank == "Good" || rank == "Medium"));
        // ---- 書き出した物の中の入切。6.2の表: 名前・保存する・同期する。どれも、はじめは切で、1つずつ
        var table = new[] { ("HitohakoGuru", false, true), ("HitohakoHoho", false, true), ("HitohakoGuruAuto", false, true), ("HitohakoHohoAuto", false, true), ("HitohakoAuto", true, false) }; var made = table.Select(t => P(t.Item1, t.Item2, t.Item3)).Concat(new[] { P("HitohakoFace", true, true, 0, VRCExpressionParameters.ValueType.Int) }).ToArray();
        foreach (var (name, save, send) in table)
        {
            Func<VRCExpressionParameters.Parameter, bool> only = p => SwitchLine.Fine(made.Where(q => q.name != name).Concat(p == null ? new VRCExpressionParameters.Parameter[0] : new[] { p }).ToArray(), name, save, send);
            Is("入切 " + name + " は、はじめは切・保存" + (save ? "する" : "しない") + "・同期" + (send ? "する" : "しない"), SwitchLine.Fine(made, name, save, send) && !only(null) && !only(P(name, save, send, 1)) && !only(P(name, !save, send)) && !only(P(name, save, !send)) && !only(P(name, save, send, 0, VRCExpressionParameters.ValueType.Int)) && !SwitchLine.Fine(made.Concat(new[] { P(name, save, send) }).ToArray(), name, save, send));
        }
        Is("入切の表が無ければ、違うと答える", !SwitchLine.Fine(null, "HitohakoGuru", false, true));
        // ---- 合図の顔で自動。6.5の表: 出る・消える秒（寄り目・頬）
        var eye = new[] { (.4f, .8f), (5.3f, 5.9f) }; var cheek = new[] { (.35f, .8f), (5.25f, 5.9f) }; var stop = new[] { (.4f, .8f), (1.5f, 2f) }; var none = new (float, float)[0];
        foreach (var (name, want, ok, at) in new[] {
            ("寄り目を8秒: 0.45秒で出て、5.5秒で消える", eye, true, new[] { .45f, 5.5f }), ("寄り目を8秒: 境目ちょうど", eye, true, new[] { .8f, 5.3f }), ("頬を8秒: 0.36秒で出て、5.3秒で消える", cheek, true, new[] { .36f, 5.3f }), ("8秒続けても、出ない", eye, false, new float[0]), ("早く出すぎる", eye, false, new[] { .1f, 5.5f }), ("遅く出る", eye, false, new[] { .9f, 5.5f }),
            ("5秒より早く消える", eye, false, new[] { .45f, 3f }), ("5秒を過ぎても消えない", eye, false, new[] { .45f }), ("遅く消える", eye, false, new[] { .45f, 6.5f }), ("消えた後に、続けたままでまた出る", eye, false, new[] { .45f, 5.5f, 5.9f }), ("1.5秒でやめて、1.7秒で消える", stop, true, new[] { .45f, 1.7f }), ("やめても消えない", stop, false, new[] { .45f, 5.5f }), ("切のままで、何も出ない", none, true, new float[0]), ("切なのに出る", none, false, new[] { .45f }) }) Is("自動: " + name + " → " + (ok ? "決まりどおり" : "違う"), TurnLine.Fine(at, want) == ok);
        Environment.Exit(bad == 0 ? 0 : 1);
    }
}
CS
} > "$T/t.cs"; for s in '    const int TrackingChecks = ' '    static readonly string[] SwayChecks = ' '    static readonly string[] KohakoChecks = ' '    static void Judge(GameObject go)' 'public static class RankLine' 'public static class SwitchLine' 'public static class TurnLine'; do grep -qF "$s" "$T/t.cs" || { echo "FAIL 台本からの抜き出しに無い: $s"; exit 1; }; done
cd "$T"; "$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -langversion:preview -out:t.exe t.cs && "$M/bin-linux64/mono" t.exe && echo "all ok" || { echo FAILED; exit 1; }
