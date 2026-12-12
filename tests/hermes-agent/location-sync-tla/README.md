# 家の BFF と Hermes plugin の位置の同期（BOXP-1198、TLA+）

仕様: Obsidian の `Projects/kohako-home/location-spec.md`（spec_feature: `kohako-home-location`）の決まり D-12〜14 と「形式検証の判断」。モデルは仕様から書いた（実装の写しではない）。

## 何を確かめるか

家の BFF（arch `apps/kohako-studio/bff/src/location-share.ts`）は、共有の状態全体（版 `rev`・ON/OFF・値の有無）を plugin `kohako-location`（`argoproj/hermes-agent/plugins/kohako-location/`）へ送る。plugin はメモリにだけ持ち、最後に受け取ってから `Keep` で忘れる。ネットワークは順不同で、送信は失われ・最大 `NetMax` 遅れて届く。Hermes の再起動で plugin は全部忘れ、走っている回も終わる。

| 性質 | 意味 |
| --- | --- |
| `TurnAfterOffReadsNothing` | 共有 OFF の間に（直前の送信が成功してから）始まった回は、ON にされない限り、道具で位置を読めない |
| `OffIsBounded` | OFF から `NetMax + Keep` を過ぎたら、どこからも位置は読めない |
| `NeverReadable` | 健全性の確認用（違反が出る＝位置が読める状態に到達している） |

## 版と結果（`expected.tsv`）

| 版 | 外した決まり | 結果 |
| --- | --- | --- |
| impl | なし（実装どおり） | `TypeOK`・`TurnAfterOffReadsNothing`・`OffIsBounded` は成り立つ |
| bad-no-rev | plugin が古い版を捨てる（決まり 13） | `TurnAfterOffReadsNothing` に反例（OFF 前の値の送信が遅れて届く） |
| bad-no-presync | 発言の直前に送り直す（決まり 12） | `TurnAfterOffReadsNothing` に反例（OFF の送信が失われ、plugin が値を持ったまま） |
| bad-stale-resend | 送る時に今の状態を読む（古い内容を送り直さない、決まり 12） | `OffIsBounded` に反例（再起動の後に古い値を送り直す） |

定数: `Keep = 1`、`NetMax = 1`、`MaxTime = 4`、`MaxRev = 3`（時刻は 0〜4 の刻み、版は 3 回の変更まで）。同時に飛ぶ送信は 2 件まで。

```sh
TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh   # tla2tools v1.7.4、Java 11+。CI には入れていない
```

## 受け持ちの分担と省いたもの

- TLA+: 2 つの process（家の BFF・plugin）の間の、送信の失敗・遅れ・順の入れ替わり・再起動。
- Lean（arch `apps/kohako-studio/bff/contract/location-model/`）: 家の BFF の中の状態機械（unset/on/off・everOff・合い札・最新 1 件）。
- 実装のテスト: 仕様の例（plugin `test_kohako_location.py`、BFF `location-share.test.ts`・`location-app.test.ts`、画面 `location.test.ts`）。
- 省いたもの: 位置の値そのもの（値の有無だけ）、取得失敗の報告、BFF が 2 つ動くこと、時計のずれ、道具を呼ぶかどうか（モデルの判断）。時刻・版・遅れは小さな上限での網羅で、上限を超えた長さは確かめていない。
