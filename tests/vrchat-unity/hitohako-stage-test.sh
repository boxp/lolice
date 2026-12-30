#!/bin/bash
# 一回限りの台本（argoproj/vrchat-unity/hitohako/HitohakoStage.cs）の試験（BOXP-1519・BOXP-1529）。流し方は hitohako-line-test.sh と同じ（本番と同じイメージの中）。hitohako/ と一緒に外す
# 1) 検査の行と、合図の顔で自動の答え合わせ（RankLine・TurnLine）。Unity に触らないので、そのまま組み立てて、決まりの表と照らす
# 2) 更新と読むだけの段。hitohako-line-test.sh の例と並びの全部を、台本の本物の入口から流す。run.sh は、計画はいつも全部、着は残りだけを渡す。続きの回（1体目だけ済んだ後など）と、成否が分からない体だけを読む回も通る。
#    途中で Unity が台本を読み直した時・「動いている」の印・検査した時の控え（run.sh の made をそのまま動かして作る）も、ここで見る
set -eu; export LC_ALL=C.UTF-8; H="$(cd "$(dirname "$0")/../../argoproj/vrchat-unity/hitohako" && pwd)"; export STAGE_SRC="${STAGE_SRC:-$H/HitohakoStage.cs}" RUN_SRC="${RUN_SRC:-$H/run.sh}"
M=/opt/unity/Editor/Data/MonoBleedingEdge; T=$(mktemp -d "$( [ -w /dev/shm ] && echo /dev/shm || echo /tmp )/hs.XXXXXX"); trap 'rm -rf "${T:?}"' EXIT
{ echo 'using System; using System.Collections.Generic; using System.Linq; using System.Text.RegularExpressions;'; tr -d '\r' < "$STAGE_SRC" | awk '/^public static class (RankLine|TurnLine)$/ {on=1} on {print} /^}$/ {on=0}'; cat <<'CS'
static class T
{
    static int bad; static void Is(string name, bool want, bool got) { if (want != got) bad++; Console.WriteLine((want == got ? "ok   " : "FAIL ") + name); }
    static void Main()
    {
        Console.OutputEncoding = new System.Text.UTF8Encoding(false); const string Line = "合格  SDK の性能ランク（PC。ちびコハコ付き。確認用に外した部品は数えない）: {0}（三角形 {1}）"; // 決まり: vrchat-update-spec.md 8節
        foreach (var (limit, passes) in new[] { ("Medium", "Excellent Good Medium"), ("VeryPoor", "Excellent Good Medium Poor VeryPoor"), ("Poor", ""), ("", "") }) foreach (var rank in new[] { "Excellent", "Good", "Medium", "Poor", "VeryPoor", "None", "" })
            Is("性能の段階: 決まり「" + limit + "」で「" + rank + "」", passes.Split(' ').Contains(rank) && rank != "", RankLine.Fine(string.Format(Line, rank, "69,992"), limit));
        Is("性能の段階: 行が無い", false, RankLine.Fine(null, "VeryPoor")); Is("性能の段階: 行の形が違う", false, RankLine.Fine("合格  Medium", "Medium"));
        // 決まり: face-tracking-spec.md 6.5の表
        var held = new[] { (.4f, .8f), (5.3f, 5.9f) }; var gone = new[] { (.4f, .8f), (1.5f, 2f) }; var none = new (float, float)[0];
        Is("自動: 8秒続けて、0.45秒で出て 5.5秒で消える", true, TurnLine.Fine(new[] { .45f, 5.5f }, held)); Is("自動: 境目ちょうど", true, TurnLine.Fine(new[] { .8f, 5.3f }, held));
        Is("自動: 早く出すぎる", false, TurnLine.Fine(new[] { .1f, 5.5f }, held)); Is("自動: 遅く出る", false, TurnLine.Fine(new[] { .9f, 5.5f }, held)); Is("自動: 早く消える", false, TurnLine.Fine(new[] { .45f, 3f }, held)); Is("自動: 5秒を過ぎても消えない", false, TurnLine.Fine(new[] { .45f }, held));
        Is("自動: 消えた後に、続けたままでまた出る", false, TurnLine.Fine(new[] { .45f, 5.5f, 5.9f }, held)); Is("自動: 何も出ない", false, TurnLine.Fine(new float[0], held)); Is("自動: 1.5秒でやめて、1.7秒で消える", true, TurnLine.Fine(new[] { .45f, 1.7f }, gone)); Is("自動: やめても消えない", false, TurnLine.Fine(new[] { .45f, 5.5f }, gone));
        Is("自動: 切のままで、何も出ない", true, TurnLine.Fine(new float[0], none)); Is("自動: 切なのに出る", false, TurnLine.Fine(new[] { .45f }, none)); Environment.Exit(bad == 0 ? 0 : 1);
    }
}
CS
} > "$T/lines.cs"; for s in 'public static class RankLine' 'public static class TurnLine'; do grep -qxF "$s" "$T/lines.cs" || { echo "FAIL 台本からの抜き出しに無い: $s"; exit 1; }; done
for s in 'static void Alive()' 'static void Broke(string why)' 'static UpdatePlan[] Every()'; do grep -qF "$s" "$STAGE_SRC" || { echo "FAIL 台本に無い: $s"; exit 1; }; done
"$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -langversion:preview -out:"$T/lines.exe" "$T/lines.cs"; "$M/bin-linux64/mono" "$T/lines.exe" || { echo FAILED; exit 1; }
bash "$(dirname "$0")/hitohako-line-test.sh" "$@"
