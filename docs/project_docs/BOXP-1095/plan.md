# BOXP-1095: 案D を既存枠内の最大規模で再試験する（boxp1095-d2）

現行仕様: Obsidian `Projects/longhorn-gdrive-test/spec.md` §7.10（この plan は票ごとの記録で、現行仕様ではない）。
発端: BOXP-1091 の結果（§7.9、2 GiB 1 回）への本人選択②「試験構成を残し本番相当規模で再試験」。撤去・本番切替の承認ではない。

## 規模と容量

- 本番: 全量 216〜236 GB、日次差分 26〜60 GB（BOXP-1059）。
- Drive 試験枠: `b1` 33.16 GB と合わせ同時 45 GB（BOXP-891 CD-04）→ 空き約 11.8 GB。
- よって本番の代表規模は枠内で再現できない。今回は枠内で余裕を残せる最大（Drive ピーク見込み約 8 GB、10 GB 超で自動停止）で測り、代表規模は実測からの外挿と、別承認に要る最小容量の提示に留める。

## 方式

- 試験 Job `boxp1095-d2`（`pack/d2.clj`、d1.clj の関数を再利用）。アダプタ `pack-s3`・BackupTarget `gdrive-pack-1091` は変えない。
- 段階A: 12 GiB volume に合成約 5.7 GiB（乱数 5 GiB・圧縮の効くログ・小ファイル 1 万）→ 初回全量 → 散らばり差分 2 世代（各 250 ブロックに 4 KiB 書換＋追加）→ 全損想定の再起動照合 → 完全復元（sha256 一覧照合）→ 最古世代削除・GC/圧縮 → 残り世代の復元照合 → 片付け。
- 段階B: 2 volume（各 2 GiB 乱数）の同時 backup・同時復元（`backup/restore-concurrent-limit=2` の範囲）。
- 開始は 03:45〜18:45 UTC のみ（期限 5 時間で 23:45 の日次帯に掛からない）。merge は BOXP-1095 CD-01 に従い、本番 S3 backup の InProgress と codex-drive-backup の Job 実行が無いことを kubectl で確かめてから。

## 検証

- `tests/longhorn-gdrive-test/d2-test.bb`（CI）: 時間帯・容量の歯止め・散らばり位置（全部別ブロック、A2 と A3 が重ならない）・増幅・判定・結果 4,096 B 以内。期待値は spec §7.10 の例から。
- Lean / TLA+ は追加しない（1 本の Job が順に進むだけ／アダプタ不変で、複数 volume の交互要求は PackS3 モデルの範囲）。
- 実 Longhorn・実 Drive での時間・速度・ハッシュ照合は Job の結果でしか確かめられない。結果は spec §7.10 と票に記録する。

## 守ること

- 本番 PVC・本番 S3・Longhorn 全体設定・`rclone-s3`・`gdrive-test-891`・`b1`・codex-drive-backup は変えない。権限追加なし。
- 45 GB 枠を超える規模は本人の別承認まで行わない。
