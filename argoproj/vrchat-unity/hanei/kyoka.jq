# 許可（kyoka.json）の形の決まり。常駐の台本（run.sh）・許可を作る道具（scripts/vrchat-unity/hanei/kyoka.bb）・試験が、同じ物を使う。
# 使い方: jq -rs -L <この場所> 'import "kyoka" as k; k::yomu' kyoka.json
# 仕様: Obsidian vault Projects/hitohako-3d/vrchat-standing-reflection-spec.md 2節。この置き場は公開なので、アバターの ID と本人の言葉は書けない形にしてある。
def kata($re): type == "string" and test("\\A(?:" + $re + ")\\z"); # 全体がその形
def moji($max): type == "string" and length > 0 and length <= $max and (test("[\\x00-\\x1f\\x7f]") | not);
def kazu($lo; $hi): type == "number" and . >= $lo and . <= $hi;
def seisu($lo; $hi): kazu($lo; $hi) and . == floor;
def dake($names): type == "object" and keys == ($names | sort); # 項目が、足りなくも余ってもいない
def kasanaranai(f): (map(f) | unique | length) == length;
def toki: . as $t | kata("20[0-9]{2}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z") and ($t | fromdateiso8601 | todateiso8601) == $t;
def mono($max): dake(["bytes", "sha256"]) and (.sha256 | kata("[0-9a-f]{64}")) and (.bytes | seisu(1; $max)); # 受け口で受け取る物
def han: (capture("(?<n>[0-9]+)\\z") | .n); # 末尾の版
def chaku: # 1着。送る名前の版と、置く場所の版は同じ
  dake(["id", "folder", "name", "rank", "memo", "tracking", "braid", "extras"])
  and (.id | kata("[a-z][a-z0-9]{0,15}")) and (.folder | kata("Hitohako[A-Z][a-z]+[1-9][0-9]{0,2}"))
  and (.name | moji(60) and kata("ひとはこ [^ ].* v[1-9][0-9]{0,2}")) and (.folder | han) == (.name | han)
  and (.rank | kata("Medium|VeryPoor")) and (.memo | moji(200))
  and (.tracking | seisu(0; 99)) and (.braid | kazu(0; 90)) and (.extras | seisu(0; 99));
def mita(f; $what): if (try f catch false) == true then empty else $what end;
def chigai: # 読んだ物の並び（jq -s）→ 決まりに合わない所。空なら正しい
  if length != 1 then ["JSON が1つではない"]
  elif .[0] == {permit: "none"} then []
  else .[0] | [
    mita(del(.together) | dake(["permit", "until", "try", "basis", "kit", "plans", "outfits"]); "項目が足りないか、余っている"),
    mita(.permit != "none" and (.permit | kata("[a-z0-9][a-z0-9-]{0,47}")); "番号（permit）"),
    mita(.until | toki; "期限（until）"),
    mita(.try | seisu(1; 99); "やり直しの番号（try）"),
    mita((has("together") | not) or (.together | type == "boolean"); "まとめて開くか（together）"),
    mita(.basis | dake(["approval", "cd", "mark", "ticket"]) and (.ticket | kata("BOXP-[0-9]{1,6}")) and (.cd | kata("CD-[0-9]{2,3}")) and ([.approval, .mark] | all(.[]; kata("[0-9a-f]{12}"))); "元の承認（basis）"),
    mita(.kit | mono(1073741824); "一式（kit）"),
    mita(.plans | mono(1048576); "計画（plans）"),
    mita(.outfits | type == "array" and length >= 1 and length <= 12 and all(.[]; chaku) and kasanaranai(.id) and kasanaranai(.folder) and kasanaranai(.name); "着の一覧（outfits）"),
    mita(tojson | test("avtr_|usr_|https?:") | not; "公開の置き場に書けない物（ID・URL）")
  ] end;
def yomu: # → 「no 合わない所」「none」「yes 番号 期限（秒） try」をタブでつないだ1行
  chigai as $c | if $c != [] then ["no", ($c | join("、"))] elif .[0].permit == "none" then ["none"] else .[0] | ["yes", .permit, (.until | fromdateiso8601), .try] end | map(tostring) | join("\t");
def kaku: del(.until, .try); # 同じ番号のまま替えてはいけない所
def ichiran: .outfits[] | [.id, .folder, .name, .rank, .memo, .tracking, .braid, .extras] | map(tostring) | join("\t"); # Unity の道具と、流す側が読む一覧（sets.tsv）
