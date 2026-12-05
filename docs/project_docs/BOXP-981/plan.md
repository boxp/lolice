# BOXP-981: Hermes 再起動後の受付再開までの待ちを短縮する（起動時の state.db 全件走査）

## 実測（2026-12-04、配備後の再起動 4 回。Hermes Pod 内ログ・Longhorn 指標、読み取りのみ）

| 再起動 | SIGTERM→API 受付 | 旧Pod停止→新プロセス | プラグイン読込後の無ログ区間 |
|---|---|---|---|
| 03:44 | 156 秒 | 約 47 秒 | 70 秒 |
| 04:36 | 165 秒 | 約 55 秒 | 75 秒 |
| 05:10 | 384 秒 | 約 280 秒（Pod 付け替え待ち） | 70 秒 |
| 12:01 | 196 秒 | 約 75 秒 | 78 秒 |

- 無ログ区間の間、hermes-agent の CPU は 0.05〜0.4 コア（計算ではない）、Longhorn の読み出しは約 800 回/秒・各約 1ms。
- 起動処理（`admissions.recover` / `settle_recovered_unattended`）の SQL を Pod の /tmp の空 DB で採取し、本番 DB では `EXPLAIN QUERY PLAN` だけを実行（データを読まない）して全件走査を洗い出した。
- `session_admissions` は 6,585 行だが task-board 依頼本文 `payload_json` が大きく 220MB・56,204 ページ。条件の `status` / `outcome` / `owner_epoch` が本文より後ろの列なので、全件走査で各行の本文ページを全部たどる。56,204 ページ × 約 1ms ≈ 無ログ区間。
- 合成 DB（同じ表定義・同じ行数と状態分布）で起動時 3 クエリの読み出し: 索引なし 計 185,269 ページ → 索引 `(status, outcome, owner_epoch)` で 計 46 ページ。

## 変更

- `argoproj/hermes-agent/deployment.yaml` の bootstrap-config に `PYBOOTINDEX` 節: `/opt/data/state.db` に `boxp_session_admissions_boot_recovery` を IF NOT EXISTS で作る。行は変えない。init container は uid 0 で CAP_SETUID/SETGID を持たないので root のまま開き、閉じる前に残る `-wal`/`-shm` を `state.db` と同じ所有者へ chown する（CAP_CHOWN）。DB が無い・表/列が無い・開けないときは警告だけで起動を続ける。
- 仕様: vault `Projects/BOXP-981/hermes-boot-index-spec.md`。テスト: `tests/hermes-agent/test_bootstrap.py`（実装前に失敗を確認）。
- Lean / TLA+: 使わない（状態や順序の規則ではなく、クエリ結果を変えない索引の追加と冪等な起動処理で、テストで直接確かめられる）。

## 配備と確認

- マージで Pod が 1 回再起動する（通常配備）。初回は init container で索引作成のため表を 1 度読む（その回は従来と同程度）。
- 初回起動の init container ログに `created state.db index` が出ること、`state.db-wal`/`-shm` が uid 1000 であること、Hermes が書き込みエラーなく受付を再開することを確認する。
- 2 回目以降の通常の再起動で「プラグイン読込完了→control socket」を変更前（70〜78 秒）と比べ、Longhorn 読み出し回数も見る。計測のための再起動はしない。
- 同じ回について、分離済みの検証セッションで送信受付再開（BFF の送信が Hermes に届いた時刻）と最初の正常な返信表示を分けて記録し、開いた画面が手動リロード・再送なしで復帰すること、未送信の保持、送信済み発言の重複がないことを確かめる。
- 戻し方: 節を消し `DROP INDEX IF EXISTS boxp_session_admissions_boot_recovery`。

## 残り（別判断）

- Pod の作り直しと Longhorn 付け替え（47〜75 秒、05:10 は約 4.7 分）・プラグイン読込約 20 秒・`sessions` 表の走査（数秒）。
- 上流 Hermes への索引の提案。

## 段階 3: 最初の返信を 30 秒遅らせる observer の画像検査をやめる（2026-12-05）

### わかったこと（配備後の再起動 1 回と過去ログの比較）

- 送信受付（`POST /v1/runs` が 202 を返す）は「API server listening」より後だった。v0.23.5 までは API adapter の登録時に上流の画像掃除がイベントループ上で走り、listening から受付まで 7〜8 分（その間 503 または無応答）。上流 v0.23.6（renovate で反映済み）がこれを別スレッドへ移し、この区間は 27 秒になった（停止合図→受付 約 6 分。うち約 3 分は新イメージ 3.4GB の取得）。
- 受付後、最初の返信の前に `pre_api_request` hook（lolice の boxp-langfuse-observer）が Hermes の上限 30 秒を超え、モデル呼び出しが 30 秒待たされていた。
- 原因: Hermes が会話に残る写真（1.7〜2.3MB）を毎回 base64 のデータ URI で再添付し、observer の `_pin_body` がその base64 全体を正規表現で検査していた（1MB あたり約 3 秒、pin は 0 件）。pin 済みの記録はメモリにしかないため再起動後に全部やり直し、起動直後の上流の画像掃除スレッドと CPU を取り合って 30 秒を超える。写真を送った直後にも同じ 30 秒待ちが起きていた。

### 変更

- `_pin_body` は、検査する文字列のデータ URI を送信時（`_redact`）と同じ `[REDACTED:data_uri]` に置き換えてから検査する。それ以外の検査・`_note_request` の保留・送信時の除去は変えない。
- 仕様: vault `Projects/BOXP-981/observer-image-pin-spec.md`。テスト `ImagePinScanTest` 5 件（性能 2 件と、名前付きの値がデータ URI の場合の同値性 1 件は実装前に失敗を確認）。
- 結果（手元）: base64 400 万文字の画像 1 枚で `_on_api_request` 12.1 秒 → 0.16 秒。プラグインのテスト 147 件・tests/hermes-agent 96 件 pass。
- Lean / TLA+: 使わない（状態や順序のない文字列の置き換えで、直接のテストで確かめられる）。

### 配備と確認

- マージで設定が変わり Pod が 1 回再起動する（通常配備）。
- その後の再起動と写真の送信後に、`pre_api_request ... timed out after 30s` が出ないこと、受付→最初の返信の時間を変更前（30 秒の待ちを含む）と比べる。計測のための再起動はしない。
- 戻し方: このコミットを revert。

### 残り（別判断）

- 新イメージ 3.4GB の取得（約 3 分、イメージが変わる配備のたび）: 事前取得の仕組みは新しい常設構成になるため別判断。
- Pod の作り直しと Longhorn 付け替え（約 1 分）、Telegram 接続待ち（受付の公開が全アダプタの接続を待つ上流の作り、約 12 秒）。
