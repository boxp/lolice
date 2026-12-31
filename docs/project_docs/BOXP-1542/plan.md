# BOXP-1542: 自前 CI runner（ARC）を 0.9.3 から 0.15.1 へ上げる

ARC（actions-runner-controller）は、controller と 3 つの runner set（arch・hitohako-gbc・is01-linux）でできている。
版がそろっていないと動かないので、Renovate の #1945（runner set）と #1946（controller）は別々に merge できない。

## 承認された範囲

本人の判断は 2 回に分けて出ている（どちらも 2026-12-31）。

- BOXP-459 LH-04=A: CRD の変更、Pod の `patch` 権限の追加、作業中に自前 runner の CI が止まること。
- BOXP-1542「A A」: 版は 0.15.1 にする。下の「0.15.1 で変わること」の 2 つを含む。arch の runner の CPU の予約を 2 から 0.5 に下げる（#2329）。

しないこと: これ以外の権限の追加、データの削除、実行中の job の打ち切り、runner の image・台数の変更、CPU の予約以外の資源の変更。

### 0.15.1 で変わること

最初の判断の時には示せていなかったので、2 回目に聞いた。

**権限が 1 つ増える。** 0.15.1 の controller は、listener 用の Role を実行時に作り、そこへ `ephemeralrunners` の `get` を足す。
helm の描画にも Argo CD の差分にも出ない。

- listener は今も同じ資源の `patch` を持つ。0.9.3 で空の `patch` を送ると、管理者の `get` と同じ内容が返る。読める範囲は実質増えない。
- 0.15.1 の listener のコードに、この `get` を使う箇所はない（上流 #4646 で使い始め、#4692 でやめた。権限だけが master にも残っている）。

**続きの job の始まりが、約 50 秒遅れることがある。** 0.15.0 からの不具合で、まだ直っていない（上流 #4704）。
前の job が終わるのと同時に、次の job が待ち始めると起きる。上流の報告では 17 回中 7 回。
`needs` でつながる hitohako-gbc の `action` → `test` と、is01-linux の image の 3 段が当てはまる。
いまの hitohako-gbc では、この待ちは 12 秒、CI 全体は 38 分（どちらも中央値）。

0.14.2 なら、どちらも起きない。選ばなかったのは、次に 0.15 以降へ上げる時に同じ 3 段をもう一度行うことになり、
0.15.1 に入った Go の証明書の修正（CVE-2026-111943）も入らないため。

### arch の runner を先に直す

arch の runner は 2 CPU の予約を求める。golyat-4 の空きが足りず、0.9.3 の今も Pod がノードに割り当てられない（2026-12-31 に確認）。
予約を 0.5 に下げる #2329 を、版の更新より先に反映する。数字と理由はその PR に書いた。
0.9.3 のまま arch の job が成功することを確かめてから、1 段目へ進む。先に直しておけば、更新の後に arch の job が動かない時、更新が原因かどうかを切り分けられる。

## なぜ 2 つの PR を同時に merge しないか

隔離したクラスタ（kind、Argo CD v3.6.7、本番の Application と values の写し、偽の GitHub）で比べた。

| やり方 | 結果 |
| --- | --- |
| 4 つの Application を同時に 0.15.1 へ | 動くが、旧版の EphemeralRunnerSet が 3 つとも削除中のまま残る。新版は旧版の finalizer を外さない。途中で runner set の App が `Unknown`（比較の失敗）になる |
| 撤去 → controller → 復帰（この計画） | 残骸なし。3 つの set で job が成功 |
| 上の逆順で 0.9.3 へ戻す | 残骸なし。3 つの set で job が成功 |
| 撤去の時に job が実行中（Argo CD の既定 `foreground`） | job の Pod がすぐ消され、job が失敗する |
| 撤去の時に job が実行中（`PrunePropagationPolicy=background`） | 新しい job は取らず、実行中の job は最後まで走り、その後で片付く |

ARC の公式手順も「runner set をすべて外す → controller を入れ替える → 入れ直す」。
CRD は、CR が 1 つもない間に server-side apply で置き換える（CRD は削除しない）。

## 手順

#2329（arch の runner の CPU の予約）を先に反映し、続けて 3 段の PR（#2325 → #2326 → #2327）を反映する。4 つとも、先に CI とレビューを通しておく。
3 段の PR は積み重ねてあり、後の PR が前の PR の commit を含む。**squash ではなく merge commit** で取り込む（squash だと 3 段目が衝突する）。

1・2 段目だけで終えない。自前 runner の CI が止まったままになる。
途中で作業が切れたら、main の commit と 4 つの App の状態で、どこまで進んだかを確かめて続ける。続けられない時は「戻し方」で戻す。

### 始める前

#2329 を merge する前に、次をすべて確かめる。1 段目を merge する直前にも、もう一度確かめる。

- 次の 2 つと重ならず、3 段目の確認まで続けて終えられる。
  - BOXP-459 が golyat-4 の音声入力（`kohako-stt-haas`、CPU の予約 2）を入れ替える枠（2026-12-31 19:00〜21:00 UTC）。音声入力は止めてから作り直すので、空いた CPU を runner が先に取ると、job が終わるまで起動できない。
  - BOXP-1545 が、runner の image の更新を反映している間。
- 4 つの PR の今の head で、必須チェックとレビューが通っている。
- 3 つの repo に、自前 runner で実行中・待機中の job がない（job の状態で見る。run の表示だけが `queued` のまま残ることがある）。
- ARC と Argo CD を触る他の作業がない。4 つの App が Synced / Healthy。

### 準備: arch の runner の CPU の予約を下げる（#2329）

次へ進む条件: 0.9.3 のまま、arch の自前 runner で job が成功する。成功するまで 1 段目へ進まない。

### 1 段目: runner set を外す

runner set の chart を `sources` から外す。Secret（ExternalSecret）と NetworkPolicy は残す。
0.9.3 の controller が、listener・EphemeralRunnerSet・GitHub 側の登録を片付ける。

chart を外すと版がなくなるので、3 つの `application.yaml` を `.github/renovate-automerge-policy.yaml` からも外す。
残すと検査（`renovate-automerge-guard`）が失敗する。3 段目で戻す。

次へ進む条件:

- 3 つの App がその commit で Synced / Healthy になり、`AutoscalingRunnerSet` を持っていない。
- `arc-systems` に listener の Pod・ServiceAccount がない。
- runner の namespace に `*-gha-rs-manager` と `*-listener` の Role / RoleBinding、`*-gha-rs-no-permission` の ServiceAccount がない（set の片付けの最後に消える）。

### 2 段目: controller と CRD を上げる

次へ進む条件: controller の Pod が 0.15.1 で Ready、再起動なし、log に ERROR なし。4 つの CRD が新しい版。

### 3 段目: runner set を 0.15.1 で戻す

`sources` を元の形に戻す。最初の状態との差は `targetRevision` だけになる。

終わりの条件:

- 4 つの App が Synced / Healthy。listener 3 つが 0.15.1 で動き、GitHub から message を待っている。
- 3 つの repo で、自前 runner の実際の job が成功する（更新前の 0.9.3 では、hitohako-gbc と is01-linux が、job の作成から 13〜16 秒で動き始めて成功した）。
- 旧版の Pod・Role・EphemeralRunnerSet が残っていない。#1945 と #1946 が閉じている。
- BOXP-459 の長期保留台帳（LH-04）に結果を書いた。BOXP-459 の作業が動いていない時に書く。

確かめる job は、checkout と GitHub への通信だけの小さなもの。1 ファイルだけの branch を各 repo に push して走らせ、終わったら branch を消す。
arch の本来の job（`build-worker-image.yml`）は、S3 にある node の image の最新版を書き換えるので、確認のためには走らせない。

確かめる job が始まらない時は、版の更新のほかに、runner の image の期限切れも疑う。GitHub は、古い版の runner に job を渡さなくなる（2026-12-31 06:21Z には、まだ受け取れた。image は BOXP-1545 で更新する）。

`needs` の次の job が、数分以上取り残されることがまれにある（上流 #4776。12/17 ごろから、GitHub から割り当てが届かない時がある）。
0.9.3 の今も起きている（hitohako-gbc で 12/19 に 6 分、12/28 に 2 分）。更新後に出ても、更新が原因とは限らない。

## 戻し方

進んだ所まで逆順に revert する。lolice の CI は GitHub の runner で動くので、自前 runner が止まっていても戻せる。

| どこまで進んだか | 戻し方 |
| --- | --- |
| 1 段目 | 1 段目を revert |
| 2 段目 | 2 段目を revert（controller と CRD が 0.9.3 に戻る）→ 1 段目を revert |
| 3 段目 | 3 段目を revert（set が外れるのを待つ）→ 2 段目を revert → 1 段目を revert |

revert の PR も、行きと同じように積み重ねる。`git revert -m 1 <merge commit>` を逆順に重ね、段ごとに PR を開く。
CI を並行で通してから、順に merge commit で取り込む。
3 段目まで入った main から 1 段目の revert を直接作ると、衝突する。積み重ねれば衝突せず、どの段も 1 つ前とまったく同じ中身に戻る（手元の git で確認）。

1 つ戻すごとに、次を確かめてから先へ進む。

- 3 段目を revert した後: runner set が残っていない（1 段目の「次へ進む条件」と同じ）。controller と CRD は 0.15.1 のままで正しい。
- 2 段目を revert した後: controller の Pod が 0.9.3 で Ready、再起動なし。4 つの CRD が元の版。runner set はまだない。
- 1 段目を revert した後: 4 つの App が Synced / Healthy。listener 3 つが 0.9.3 で動き、3 つの repo で job が成功する。

## 確かめていないこと

- 本物の GitHub での登録の削除・再登録と job の割り当て。隔離環境の GitHub は、ARC のクライアントのコードから作った代役。本番の smoke job で確かめる。
- 本番の Argo CD は Git を約 3 分ごとに見る。隔離環境は 20 秒にした。各段の時間は本番の方が長い。

## Lean / TLA+

使わない。続けて使う状態機械の決まりは作らない。旧版と新版の重なり・途中の job・巻き戻しの順は、実物の controller と Argo CD で段ごとに確かめた。
