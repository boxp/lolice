# BOXP-1347: Langfuse MinIO の Drive 転送失敗の調査と再挑戦の準備（BOXP-1285 後続）

## 既存証跡から分かったこと（2026-12-21 UTC）

- 実退避1回（BOXP-1285, 03:17 UTC の定時監査）は、保存役が 03:18:31 に保存許可を使ったあと、`sealed` 行を出さずに失敗した。取得側の `capture=failed stage=transfer` は 03:18:33。許可を使ってから2秒以内（Loki、namespace langfuse / codex-drive-backup、03:16〜03:28 UTC）。
- 保存処理 `storeDirect` はすべての失敗を固定文言 `transfer rejected` にしていたため、どの段階で失敗したかは記録から分からない。
- Prometheus にはこの Pod のネットワーク送受信の系列がない（cadvisor network 系列がクラスタに無い）。保存役の CPU は 03:19 時点で約 0.008 core（1分で約0.5 CPU秒）。データが小さかったことを示すだけ。
- 書込み経路は実 Google API で一度も通していない（予行は読取の確認だけ）。模擬 Drive と実 API の差が主な候補。

## 主な仮説

1. **最有力**: 作成直後の `files.get` で `sha256Checksum` がまだ無いか、値が違った。保存処理はこれを必須にしていた。Google Drive は作成・更新直後のファイルに SHA-1/SHA-256 をまだ持たないことがある（rclone commit 9b650d35 の記録。rclone の文書も SHA-1/SHA-256 が欠けるファイルがあると書いている）。MD5 はバイナリ内容のファイルにすべて付く。この場合だけ、本人の Drive に暗号文のみの `BOXP-1285.bin` が1件残る。
2. 開始応答（resumable）の Location の形が想定と違った。
3. 許可していない HTTP 状態が返った（送信部が中身を見ずに失敗にする）。

記録が固定文言だけなので、どれが原因かはこの PR でも確定できない。1 は模擬データで再現した（現行コードで保存失敗、修正後は成功）。

## この PR の変更（模擬データだけで試験。実データ・実 Drive は使わない）

- 作成後の属性検査: id・名前・大きさ・`shared: false`・`trashed: false` に加え、`md5Checksum` が手元の値と一致することを必須にする。`sha256Checksum` は、あれば一致を必須、無ければ問わない。SHA-256 の全量照合は、従来どおり読戻しで必ず行う。
- 失敗の記録: 文言は変えず、固定の段階名（token / root / quota / start / session / chunk / complete / meta / readback / input）と HTTP 状態番号（無ければ none）だけを付ける。保存役は `boxp-1285 store failed at=<段階> status=<番号|none>` を1行だけ出す。本文・ヘッダ・ID・URL・資格・例外文は出さない。
- 再送・待ってからの再取得・失敗時の作成済みファイル削除は入れない（削除は Drive への新しい操作なので本人判断事項）。

仕様: Obsidian `Projects/kube-vip-control-plane-vip/langfuse-minio-preflight.md` の「BOXP-1347 保存後の検査と失敗段階の記録」。

Lean・TLA+: 使わない。外部応答で決まる直列の入出力判定で、順序の規則を持たないため、直接試験で確かめる。

## 試験

```
node --test --test-concurrency=1 tests/chainsaw/langfuse/{direct,oauth,drive-http}.test.mjs
node --test --test-concurrency=1 tests/chainsaw/langfuse/*.test.mjs   # 209件: 成功201・失敗0・skip8（restic/MinIO 実体が要るものは Chainsaw CI で実行）
bb tests/chainsaw/langfuse/run-config.bb
bb tests/chainsaw/langfuse/manager-probe.bb
```

追加した試験4件は、修正前のコードでは失敗することを確かめた。

## 再挑戦の前提（この PR の範囲外。満たすまで実データの取得・保存はしない）

1. BOXP-1285 の `BOXP-1285.bin` が残っているかどうかと、その削除について、本人が回答する（エージェントは本人の Drive を探さない・消さない）。
2. 一時構成（管理4役・保存許可・取得パッチ・Calico・Drive 資格の投影）は BOXP-1285 の許可が使用済みで撤去済み。再挑戦には、内容を具体的にまとめて本人の新しい承認が要る。
3. 承認後に予行（模擬データ）を通してから、実退避は最大1回。失敗しても再試行しない。
