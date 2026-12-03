# BOXP-983: Longhorn→Drive の 16 MiB 構成で中継設定の高速化を実測する（E1）

本人承認: BOXP-891 家通知「実施して」(reply_id=6bd2679c-500c-48fb-83e7-639699bed1de)。
範囲: Obsidian `Projects/longhorn-gdrive-test/speedup-next-BOXP-891.md` §5.1 E1 のみ。
仕様: Obsidian `Projects/longhorn-gdrive-test/relay-tuning-e1-BOXP-983.md`。

## 手順

1. PR1: BOXP-926 の隔離基盤（名前空間 `boxp926-compare`、VAP・RBAC・NetworkPolicy は変更なし）に
   Job `boxp983-e1-1` を足す。`e1.clj` は `compare.clj` を読み込み、3 本とも 16 MiB・各試行の前に中継の
   rclone 引数（プロファイル）を待つ差分だけを入れる。
2. Job が試行 a（current）を終え「E1-WAIT b tuned」を出したら PR2 で中継を
   `--dir-cache-time 24h --drive-chunk-size 32M` に入れ替える。
3. 試行 b を終え「E1-WAIT c current」を出したら PR3 で中継を current（`--dir-cache-time 30s`、chunk 指定なし）に戻す。
4. Job の結果（速度・403/429/5xx・low level retry・verdict・片付け）と、中継が current に戻ったことを確かめて Obsidian に報告。

## 守ること

- 開始前に排他（他の試験 Pod・backup・復元なし）と容量（gdrive-test-891 の dataStored＋3.5 GiB ≤ 45 GB、Drive 空き 5 GiB 以上）を Job が確かめる。
- b1（boxp891-c1-src）・本番 S3・他の volume・Drive の既存データ・認証には触らない。
- E2・容量上限の拡張・2 MiB 復元の再開・本番切替はしない。
- 試行 b で止まっても PR3（戻し）は必ず入れる。

## Lean / TLA+

使わない。判定は入出力関数で直接テスト、順序は Job 1 本の直列処理で「各試行の前に期待プロファイルの中継 1 つを待ち、試行中に中継が変われば停止」で守る。実際の並行性（Argo CD の入替）はテスト対象外。
