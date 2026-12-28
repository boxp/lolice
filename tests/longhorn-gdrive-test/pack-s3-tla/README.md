# PackS3: TLA+ model of the pack-s3 adapter (BOXP-1091 案D)

Spec: Obsidian `Projects/longhorn-gdrive-test/spec.md` §7.2 (rules 1-8) and §7.4.
Implementation: `argoproj/longhorn-gdrive-test/pack/pack-s3.clj`.

## Properties (spec §7.4)

| Property | Meaning | Spec rule |
|---|---|---|
| R1 | Every block referenced by a committed (final) backup cfg on Drive is readable from Drive alone: the index rebuilt from the idx segments points to an existing pack that holds it. At every step, so also right after a crash. | §7.2-2, -3 (commit gate), -5 |
| R2 | Every block the rebuilt index calls live is in an existing pack. | §7.2-5, -6 |
| R3 | A block live in memory is readable and the index rebuilt from Drive agrees (nothing is lost by a crash). | §7.2-4 (delete records only apply to the recorded pack), -6 (compaction order) |

## What each check covers

- TLA+ (this model): interleavings of the uploads of different packs, the commit gate, deletes
  whose records are written later, compaction (new pack -> new idx -> delete old pack), and a
  crash with rebuild from Drive between any two steps.
- `tests/longhorn-gdrive-test/pack-s3-test.bb`: one operation at a time (key kinds, rebuild,
  delete records, boot cleanup, compaction plan, listing, SigV4 with the AWS examples, commit gate).
- `tests/longhorn-gdrive-test/pack-s3-e2e/`: the real Longhorn backupstore code (S3 driver) against
  the adapter with a local directory instead of Drive: one sequential flow with a real kill.
- The Job `boxp1091-d1` (spec §7.3): real Longhorn, real Drive, real time.

## Left out of the model

- Block contents and sizes (a block is its checksum), meta files other than final cfgs, the
  read cache, auth, retries (an upload failure is one `Drop` step).
- Longhorn itself, except the assumption it gives: GC deletes only blocks that no committed cfg
  references (and not while a backup holds the volume lock).
- Boot is one atomic step (a crash during boot cleanup only leaves more garbage for the next boot).
- A write that the killed Pod had already sent and that Drive completes after the new Pod booted.
  Argument (not checked): a late pack without idx is garbage for the next boot; a late idx refers
  to a pack that was uploaded before it, and delete records only act on the pack they name.
- Real concurrency inside the Pod (the model's steps are atomic; the implementation takes
  `locking state` for the open pack and a semaphore that keeps requests and compaction apart).

## Bounds and result

`PackS3.cfg`: Blocks = {b1, b2, b3}, Cfgs = {c1, c2}, MaxPacks = 4, idx sequence numbers up to 16.
Run: `TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh` (Java 11+). Not run in CI.

### Last run (2026-12-06, TLC 2.19, eclipse-temurin:21-jre)

| Config | Result |
|---|---|
| `PackS3-small.cfg` (Blocks = {b1, b2}, Cfgs = {c1, c2}, MaxPacks = 3) | No error. 18,196,516 states generated, 3,318,480 distinct, depth 32, 2 min 31 s |
| `PackS3.cfg` (3 blocks, 4 packs) | Not finished within 10 minutes (stopped); not claimed |
| Mutation: delete records apply to any pack (no pack check) | Invariant violated at depth 12: b1 deleted from pack 1, re-added in pack 2, the stale delete record removes it |
| Mutation: commit without the gate | R1 violated at depth 4 |

## BOXP-1361　圧縮時に要求を通す条件

`CompactGate.tla` は §7.2-6 の排他だけを切り出す。候補が常にある状態で、
予備判定後のロック更新と占有中の要求到着を許す。全巻のロックを
安全・稼働中・不明に集約し、無通信時間と送信状態を quiet で表す。
Protected は処理中の安全条件、Yield は待機要求が残る間の再取得禁止、
Progress は待機要求がいずれ通ること。最後の性質は再判定・処理終了・
要求処理が実行可能なままならいずれ実行されるという弱公平性を仮定する。
要求は代表1件。実時間、I/O の期限、待ち行列の長さ、ロック本文の解析は扱わない。
永続化と停止復帰の R1〜R3 は上記 PackS3 で独立に検査する。

2026-12-21、tla2tools v1.8.0、Java 21 で
`java -cp "$TLA2TOOLS_JAR" tlc2.TLC -workers 1 CompactGate.tla` を実行。
生成124、異なる40状態、深さ7で違反なし。再判定を省く変異で Protected、
解放後も処理を続ける変異で Yield の違反を検出した。

逐次規則はリポジトリ直下から次のコマンドで照合できる（Lean 4.36.0）。

```sh
lean --run tests/longhorn-gdrive-test/pack-s3-lean/Compaction.lean | bb tests/longhorn-gdrive-test/pack-s3-lean/replay.bb
bb tests/longhorn-gdrive-test/pack-s3-test.bb
bb tests/codex-drive-backup/codex-pack-test.bb
```

Lean は要求優先・ロックによる停止・一度に最大1個を証明する。
候補2個から要求有無とロックによる停止有無の全256列（深さ4）について
各ステップ後の残数を実装と比較する。要求の順番は逐次リプレイが与える。
実際のスレッド間の順序はこの照合の対象外で、別の bb 試験で要求を
圧縮中に待たせ、次の圧縮より先に通る一例を確かめる。
