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
