# BOXP-886: Google Drive 連携で数 GB のファイルをアップロード・ダウンロードできるようにする

現行仕様: Obsidian `Projects/google-drive-broker/spec.md` §2-18〜2-22・§3・§4.1（BOXP-815 の drive-broker を拡張）。

## 方針

- 全文をメモリに載せる 5 MiB 上限を引き上げるのではなく、broker が 8 MiB ずつ中継する。
  - アップロード: Google の resumable upload を broker が開始し、送り先 URL（それ自体が鍵）は broker のメモリだけに置く。呼び出し側は `uploadId` と `Content-Range` で区間を送る。確定位置と一致する区間だけを送り、位置が不明なら Google に問い合わせる。完了まで Drive にファイルは現れない。
  - ダウンロード: `Range` 付きで 1 区間ずつ（最大 8 MiB）返す。
- 同時に運ぶ区間は 2 件まで（メモリ上限を固定）。1 ファイル 50 GiB まで、Drive の空きから 2 GiB を残す。未完了アップロードは呼び名ごと 3 件まで。開始は既存の書き込み回数（10 分 20 回）に数える。
- `drive.sh upload` / `download`: 状態ファイル・`.part` で中断後の再実行から続け、最後に sha256（無ければ md5）を Drive の照合値と比べる。
- 認可（TokenReview の 2 呼び名）・トークン非露出・監査ログ（中身・名前・送り先 URL を出さない）・既存 6 操作は変えない。削除・共有・移動の道は足さない。新しい Google 権限・課金なし。

## Lean / TLA+

使わない（仕様 §5）。中断・再開・重複送信が関わるが、最後の保証は端から端の照合値比較で、途中の誤りは不一致（終了 6）として必ず出る。broker の規則は「アップロードごとの鍵の中で確定位置と一致する区間だけを送る・不明なら先に Google に聞く」1 つで、受け取り位置の正本は Google 側。模擬 Google 相手の例テスト（重複・飛ばし・同時 2 区間・通信断後の再開・broker 再起動）で見る。実際の並行性は網羅しない。

## 確認

1. `bb tests/drive-broker/broker-test.bb`（既存）・`bb tests/drive-broker/transfer-test.bb`（新規、実装前に 57 件失敗→実装後 ALL OK）。
2. merge・配備後、runner からテスト専用フォルダへ数 GB の合成ファイルを upload → download → sha256 一致、途中で中断して再実行で続きから、broker のメモリ・CPU を確認。
3. BOXP-878 に使い方と結果を返す（端末データには書き込み・削除しない）。

## レビュー指摘への対応（2026-12-01, 再試行 1）

- download: `OUT.part`・`.meta` は drive.sh 自身の `OUT.part.info`（`drive.sh-download fileId=ID ...`、同じ FILE_ID）があるときだけ触る。無い・別 ID なら終了 2。新規は noclobber で作り、最後は `ln` で `OUT` を作る（途中で現れた `OUT` を上書きしない）。
- upload: 状態ファイルに乱数の `clientKey` を残し、broker は作るファイルの `appProperties.driveBrokerUpload` に入れる。開始時に同じ鍵・同じ大きさの完了済みファイルがあればそれを返す（broker 再起動で完了記録を失っても 2 つ目を作らない）。
- 容量: 未完了アップロード（全呼び名）の `size` 合計を予約として空きから引き、容量確認から登録までを 1 つの鍵で囲む。

## レビュー指摘への対応（2026-12-01, 3 回目）

- 根本原因の判断: download の P0 が 2 回続いたのは、途中ファイルの所有を「近くに目印のファイル（`.info`）があるか」で判定していたため（目印を作った後に別の処理が置いたファイルを取り違える）。一つずつ塞がず、所有の根拠を「drive.sh が `mkdir` で排他的に作った作業ディレクトリ `OUT.drive-download/` の中」に変えた。外のファイル（`OUT.part` など）には一切触らない。ディレクトリが既にあれば、（リンクでない）ディレクトリで同じ FILE_ID の `info` があるときだけ続きに使い、他は終了 2。
- broker のメモリ: アップロード区間の本文の写しは転送枠を得てから作る。区間送信は認証より前に「処理中＋待ち」を数え、`TRANSFER_SLOTS + TRANSFER_QUEUE`（2+2）を超えたら本文を読まずにすぐ 429 `transfer_busy`。HTTP サーバの作業スレッド 4・待ち行列 8 を固定し、抱える本文を約 12 × 9 MiB + 2 × 8 MiB に抑える。残る限界: 送信途中の接続ごとの受信領域は接続数に比例（接続元は 2 Pod のみ）。
- upload の重複（指摘 1・2 回目）と broker の容量・開始の再試行は、それぞれ clientKey による冪等化・予約・同じ uploadId の返却で別個に解消済みで、今回の 2 件とは原因が別。
