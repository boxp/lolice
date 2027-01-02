# 同じ VRChat アバターを、同じ ID のまま更新する道具（BOXP-1489）

決まりの正本は Obsidian vault の `Projects/hitohako-3d/vrchat-update-spec.md`。ここは使い方だけ。本物の Unity と VRChat で使ったのは、BOXP-1493（2026-12-29 に6体を続けて更新。6体とも更新できた）、BOXP-1519（2026-12-30 に3体を続けて更新。3体とも更新できた）、BOXP-1529（2026-12-31 に6体を続けて更新。6体とも更新できた）。

- `series.bb`: シリーズごとの更新先（1つの ID）の台帳。通信しない。
- `HitohakoUpdate.cs`: 編集用 Unity に置く道具。用意・見張り・読み直しだけをする。送信は始めない。本人が公式 SDK の画面で Build & Publish を押し、権利の確認の窓が出たら本人が OK を押す。
- `HitohakoLine.cs`: 何体かを続けて更新する時の進行役と、案内の窓（決まりの8節）。用意・見張り・読み直しは `HitohakoUpdate.cs` の物を使う。組み立てからの全部を1回で流すのは、常設の仕組み（`argoproj/vrchat-unity/hanei/`、BOXP-1548。手順は `scripts/vrchat-unity/hanei/README.md`）。**ここの2つの `.cs` を直したら、`argoproj/vrchat-unity/hanei/` にある写しも同じ物に替える**（違うと `tests/vrchat-unity/hanei-stage-test.sh` が落ちる）。毎回置いて外していた頃の最後の版は #2315（コミット c289da7b）。
  - 動かす側は、体ごとに、検査した時の控え（`Row.Built`。場面と着のファイル全部の sha256）を渡す。いまの中身と違えば、本人を呼ばずに終わる。
  - 場面を開いてから書き出しが終わるまでに、本人が着に手を入れたら、その物は送らずに用意し直す（Unity の `ObjectChangeEvents` で見る。書き出しの後に分かった時は、書き出した物を捨てる）。SDK は書き出しの始めに場面を保存するので、書き出した後にもう一度用意する時は、場面のファイルも、本人を呼ぶ前の確かめが済んだ時の中身へ戻す。誰も触っていないのに「直された」と出る着があれば、本人を呼ぶ前の確かめで止まる。
  - 送信中に Unity が落ちた後など、SDK の終わりの知らせを受けていない送信は、送り始めから30分たつまで「前のまま」と決めずに読み直す（BOXP-1534。届いていて、VRChat の読み取りだけが遅れている事があるため）。だから「2. 結果を確かめる」と、読むだけの段は、すぐ開き直した時に長くて30分ほどかかる。見えたら、そこで終わる。
  - この版の表紙が、いま VRChat にある物と同じ絵なら、SDK に渡さない（BOXP-1577。外から見えない所だけを直した版で起こる）。渡すと、SDK は名前を変えた後に「This file was already uploaded」と断り、中身を送らずに止まる。SDK が送る前にするのと同じ 800×600 の切り抜きをしてから、VRChat のファイルの記録の md5 と比べる。記録を読めない時は、本人を呼ばずに止まる。
  - 名前か表紙だけが先に変わって止まった体も、「前のまま」と決める（SDK は、名前・表紙・中身の順に送る）。結びの文に、いまの名前が出る。`series.bb close` は、版を進めずに、台帳の名前だけをその名前に直すので、次の計画はその名前から始まる。この道具が送っていないのに変わっていた時と、SDK が成功と言ったのに中身が前のままの時は「要確認」。
  - Unity が台本を読み直した時や、思わぬ所で止まった時の結びの文は、`HitohakoLine.Cut` で作る（送信の印を見て、要確認かどうかを決める）。読み直しの後は、待たずに `HitohakoUpdate.Hold(true)` で Build & Publish を閉じる。
- 新しい1体を足す時の道具（`HitohakoAdd.cs`・`HitohakoAddGuide.cs`）は、使い終わったので、ここには置いていない。最後の版は #2314（`git show bd6fa2df:argoproj/vrchat-unity/README.md` の「ひとはこの訓練着の検査と、新しい1体の送信」と、同じコミットの `argoproj/vrchat-unity/hitohako/`・`tests/vrchat-unity/hitohako-{run,relay,stage,add}-test.sh`）。新しい体を足すには、本人の新しい許可が要る。いまある体の次の版は、足さずに、上の道具で中身を替える。

このフォルダーは Argo CD の対象の外。本番の Unity へ置かれるのは、常設の仕組みの写しで、許可がある間だけ。アバターの ID はこのリポジトリに書かない。

## 担当の手順

```sh
S=scripts/vrchat-unity/hitohako-update/series.bb; L=<vault>/Projects/hitohako-3d/vrchat-series.json
bb $S show --ledger $L
# 1. 新規の送信が ok で終わった後に、1回だけ。end は送る道具の結果の1行目
bb $S register --ledger $L --series hitohako-henshin --result end --revision 26 --kit <26版の一式> --name 'ひとはこ 第26版' --owner-ok '<いつ、本人が OK を押したか>'
# 2. 更新のたびに。--new-name は名前を替える時だけ（道具が、SDK の画面に先に入れておく）
bb $S plan --ledger $L --series hitohako-henshin --set henshin --revision 27 --kit <27版の一式> --folder Assets/Hitohako27 --scene Assets/Scenes/Hitohako27.unity --checker Hitohako27.HitohakoChecker --state <編集用プロジェクトの外の作業場所> --out update.json
#    update.json を無くした・書き出す途中で落ちた時は、同じ計画を出し直す（新しい計画は作られない）
bb $S reissue --ledger $L --series hitohako-henshin --out update.json
# 3. 本人の操作が済んだ後に。result.txt は <state>/<planId>/ にできる。無ければ「2. 結果を確かめる」をもう一度選ぶ
bb $S close --ledger $L --series hitohako-henshin --result result.txt
```

- 一式のフォルダー（例 `Assets/Hitohako27`）に `series.json` を入れる: `{"series":"hitohako-henshin","set":"henshin","revision":27}`
- `HitohakoUpdate.cs` は `Assets/HitohakoUpdate/Editor/`、`update.json` は `Assets/HitohakoUpdate/` に置く。
- 前の版へ戻す時は、その版の一式で `plan … --restore true`。
- 続けて更新する時は、シリーズごとに `plan` を流し、できた計画を `{"plans":[…]}` の1つのファイルにまとめる。同じ `--state` を使う。

## 本人の操作

1. メニュー「ひとはこの更新 → 1. 用意して確かめる」
2. VRChat SDK の画面で、機種が Windows だけなのを見て Build & Publish（窓が出たら読んで OK）
3. 「2. 結果を確かめる」

続けて更新する時は、案内の窓が「この体の番です」と出すたびに、Build & Publish と OK を1回ずつ押すだけ。番でない間は、Build & Publish は押せない。名前と表紙は道具が先に入れておく（表紙が、いま VRChat にある物と同じ絵なら、空のまま。いまの表紙が残る）。Save Changes も押せない（押すと、その時に出ているアバターの名前と表紙が、その場で変わるため）。説明の文は、前の版の名前と同じ時だけ、新しい名前に替える（本人が書いた文は変えない）。

「要確認」と出たら、もう押さずに担当へ。

## 試験

| 試験 | 中身 |
|---|---|
| `tests/vrchat-unity/hitohako-series-test.sh` | 台帳。どこでも流せる |
| `tests/vrchat-unity/hitohako-update-test.sh` | 見張り・判定・続ける順番。公式 SDK 3.10.1 の予約・同意・削除のコードを抜き出し、通信と画面は代役。15種類の出来事を、長さ5の並び全部（759,375通り）で流す |
| `tests/vrchat-unity/hitohako-line-test.sh` | 道具の全部（案内の窓の絵を除く）を、SDK の画面の本物のコードにつないで、仮の時計で最後まで動かす。本人の押し方と VRChat の返事39種類の並びを（3通りに1通りは、どれか1体の表紙が、いま VRChat にある物と同じ）、2手の全部と長い並びで流す（`DEPTH=3` で3手の全部）。用意の間と番の間の2,048通りの瞬間に場面を直しても、直した物を出さない事も見る。`STAGE_SRC` に一回限りの台本を渡すと、その更新の段の本物の入口から流し、途中で Unity が台本を読み直す7種類も並びに足す |
| `tests/vrchat-unity/hitohako-update-compile.sh` | 本物の SDK と Unity の DLL に対する型の検査 |

後の3つは編集用 Unity と同じイメージの中で流す（SDK を置けないので CI では流れない）。

見ていない事: 本物の VRChat の応答、Unity の画面と場面の動き（場面の直しを、公式の説明のとおりに知らせてくるか）、本物の Unity が読み直した時と固まった時、案内の窓の絵、本当に同時に起きる事。案内の字が読めるかは、窓が出た時の写し（`gate.png`）で、本人を呼ぶ前に見る（場面を開くと、Unity が字の元を片付ける事がある。段が替わるたびに作り直している）。「用意」を選ばずに本人が押した分は、見張れない（前の送信の結果が分からない間だけは、同じ場面を開くと自動で見張りが付く）。
