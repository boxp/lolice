# 常設の反映の道具（BOXP-1548）

ひとはこの、いまある非公開の体を、同じ ID のまま更新する時に、担当が使う道具と手順。決まりの正本は Obsidian vault の `Projects/hitohako-3d/vrchat-standing-reflection-spec.md`。本人の Unity の横で動く側は、`argoproj/vrchat-unity/README.md` の「ひとはこの反映（常設）」。

- `kyoka.bb`: 本人に聞く文・許可（1回限り）・計画・台帳の締めを作る。通信しない。`kiku`（聞く文）・`tsukuru`（作る）・`miru`（見る）・`nobasu`（延ばす）・`tomeru`（止める）・`nashi`（無くす）・`tojiru`（締める）。
- `hanei.sh`: 許可がある間だけ置かれる口と話す（送る・頼む・様子を見る・受け取る）。引数なしで流すと、使い方が出る。

## 守ること

- **許可（`argoproj/vrchat-unity/hanei/kyoka.json`）は、手で書かない。** 道具が作らなかった時は、出てきた訳を読んで、`kiku` の文で本人に聞き直す。承認を票の `## Conditions` に登録するのは、本人の返事を受けた側で、担当ではない。
- **Build & Publish と、権利の確認の OK は、本人だけが押す。** 代わりに押す・窓を消す・同意を代わりに書く物は足さない（仕様の7節）。
- 使えるのは更新だけ。新しい1体を足す・公開する・消す時は使えない。
- 一式と計画は公開しない物（素材・アバターの ID）なので、git・PR・票に貼らない。許可の「変えた所」の文は公開される。
- 見るだけの時・試す時も、本人の Unity を開く段は、許可が無ければ流せない。

## 用意する物

1. **一式 `kit.tgz`**: 中は `hitohako/<置く場所>/`（`series.json`・`Editor/` など。着ごと）・`hitohako/<置く場所>.meta`・`hitohako/follow.tsv`（追従の動きの試しの表）。台帳が次の更新の「前の版」として場所を覚えるので、消えない場所（`/home/boxp/verification-artifacts/<票>/`）に置く。
2. **着の一覧 `sets.tsv`**: 1着1行、タブで区切った8列。

| 列 | 例 | |
|---|---|---|
| 着 | `kani` | 小文字と数字。依頼で使う名前 |
| 置く場所 | `HitohakoKani10` | 末尾の数字は、名前の版と同じ |
| 送る名前 | `ひとはこ 簡易フォーム v10` | VRChat に出る名前 |
| 性能の段階 | `Medium` | `Medium`（それより重ければ不合格）か `VeryPoor` |
| 変えた所 | `薙刀を足した` | 案内の窓に出る。200字まで |
| 顔の追従の検査の数 | `8` | 配布物の検査に出る項目の数 |
| 三つ編みを起こす角度 | `9.7` | 表紙の撮影の時だけ。`0` は無し |
| 足した表情の数 | `2` | 書き出した物の中に、この数だけ入切があるかを見る |

## 手順

lolice の、その票の worktree で流す。

```sh
K="bb scripts/vrchat-unity/hanei/kyoka.bb"; H=scripts/vrchat-unity/hanei/hanei.sh; W=/home/boxp/verification-artifacts/<票>

# 1. 本人に聞く。出てきた文を、そのまま票の Notes と報告に書いて、返事を待つ（終わりは blocked / owner-decision）
$K kiku --ticket BOXP-N --sets $W/sets.tsv --kit $W/kit.tgz --page '<比べるページ>'

# 2. 承認が票の Conditions に入ったら、許可・計画・台帳の「結果待ち」を作る。期限は48時間（--hours で72時間まで）
git fetch origin && $K tsukuru --ticket BOXP-N --cd CD-NN --sets $W/sets.tsv --kit $W/kit.tgz --out $W/hanei

# 3. 変わった3つのファイルだけの PR を出す。CI とレビューの門を通ったら、直前に ready を見てマージする
$H ready

# 4. 口が動いたら送る（マージから2〜3分）。ここから先は、頼まなくても全部の着の組み立てと検査が始まる
$H send $W/kit.tgz $W/hanei/plans.json
$H matsu '.status.state == "idle"' 60; $H get $W/hanei/out

# 5. 着ごとの絵と記録を自分の目で見る。よければ、本人の番を出す（まとめて直す着があれば '2 build kani' のように頼む）
$H ready; $H plan '2 update'
$H matsu '[.out[].name] | index("gate.png")' 40; $H get $W/hanei/out gate   # 案内の窓と SDK の窓の写し。字が読めるかを見てから、本人に「番が出た」と知らせる

# 6. 本人が全部の体を押し終わったら、結果を受け取り、回を終える
$H matsu '.status.request == "2 update" and .status.state == "idle"' 600; $H get $W/hanei/out
$H plan '3 owari'; $H matsu '.status.detail | startswith("片付けました")' 30; $H get $W/hanei/out   # 口は、終わって10分で自分で閉じる

# 7. 台帳を締める（最後に流した update の番号の tar。update を流していなければ、最後の tar）
$K tojiru --plans $W/hanei/plans.json --state $W/hanei/out/state.json --kekka $W/hanei/out/2.tar
```

- 絵や結果は vault に置かない（`$W` に置く）。
- 使い終わった許可は、git に残しておいてよい。二度と動かない。次の許可の PR が置き換える。
- 次の許可を作る時、道具が「前の許可が終わった事を確かめて」と言ったら、`$H log` で「回 … を終えました」を見てから、`--mae <前の許可の番号>` を付ける。
- 本人の Unity が開いていたら、台本の方が待つ（閉じて2分たってから始める）。急がせない。

## 困った時

| 起きた事 | する事 |
|---|---|
| 着が1つ不合格 | その着だけ外れている。直して版を上げた一式を作り、本人に聞き直す（一式が変わると、前の承認からは作れない）。残りの着だけで先に進める時は、`3 owari` で終えてから、残りの着だけの一覧で許可を作り直す（承認の文に着と版が全部書いてあれば作れる。「1」のような返事だけの承認からは作れないので、聞き直す） |
| 「要確認」（送信の成否が分からない体がある） | もう一度 `'<次の番号> update'` を頼む。サーバーを読むだけで、どの体も送らない。分かるまで、回は終われない |
| 本人の番が、期限までに終わりそうにない | 期限の前に `$K nobasu` の PR を出す（元の承認がいまも有効な時だけ延びる）。過ぎたら、送っている体が終わるのを待って、片付けて終わる。やり直すには、同じ承認から `--mae` を付けて作り直す（もう入った着は除かれる） |
| 台本が途中で止まった（`$H log` に「try を上げた許可が入るまで」） | 台本を直す PR に、`$K nobasu` の変更を一緒に入れる。`try` が上がった所で、直した台本に替わって続きから動く |
| 1つの Unity で続けて組み立てると、おかしい | `tsukuru` に `--together false` を付けると、1着ずつ開く |
| すぐ止めたい | `$K tomeru` の PR（期限を今にする。Pod は作り直さない）。始まっていた回は、送っている体が終わるのを待ち、前からあったファイルを戻し、送らなかった着を外して終わる。口は1日残るので、結果を受け取って、手順の7で台帳を締める |
| 許可を作ったが、マージせずにやめる（一式を直す事になった など） | `$K nashi`。3つのファイルを元に戻し、台帳の「結果待ち」も消す。マージした後の許可には `tomeru` を使う（`nashi` だと口も外れて、結果を受け取れない） |
| 始まらないまま期限が来た | 様子の `status` も `out` も空。同じ一式でやり直すなら、同じ承認から `--mae` を付けて作り直す（計画は同じ物を使う）。やめるなら、`tojiru` を `--kekka` なしで流して「結果待ち」を消す |

## 試験

| 試験 | 中身 | 流す所 |
|---|---|---|
| `tests/vrchat-unity/hanei-kyoka-test.bb` | 承認の読み方・許可の形・計画・台帳・聞く文 | どこでも（3秒） |
| `tests/vrchat-unity/hanei-relay-test.sh` | 口と `hanei.sh` | どこでも（15秒） |
| `tests/vrchat-unity/hanei-manifest-test.sh` | クラスタに出る設定。許可を替えても Unity の Pod が変わらない事 | どこでも（2秒） |
| `tests/vrchat-unity/hanei-run-test.sh` | 常駐の台本と、1回分を流す台本。Unity は偽の物 | 本番と同じイメージの中（場面を分けて流すと1分半） |
| `tests/vrchat-unity/hanei-tooshi-test.sh` | 上の手順の1〜7を、道具・口・台本をつないで通す。Unity と本人の返事は偽の物。`KIT=` と `SETS=` で、本物の一式でも流せる | `bb` がある所（15秒） |
| `tests/vrchat-unity/hanei-stage-test.sh` | Unity の中で動く台本。順に流す所と、更新の段（`hitohako-line-test.sh` の例と並びの全部） | 本番と同じイメージの中（全部で5分。`DEPTH=0 MORE=0 SWEEP=0` で30秒） |
| `tests/vrchat-unity/hanei-tla/run-tlc.sh` | 順番の模型（TLA+）。守りを1つ外すと、狙った性質が破れる事も見る | Java と TLC がある所 |

どれも CI では流れない。台本・道具・設定を直した時は、担当が流して PR に結果を書く。

見ていない事: 本物の Unity で、1回の起動で何着も続けて組み立てた時の動きと時間。最初の本番で確かめて、仕様の8節を実測に直す。
