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
