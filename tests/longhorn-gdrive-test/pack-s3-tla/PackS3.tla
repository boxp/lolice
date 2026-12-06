---------------------------- MODULE PackS3 ----------------------------
\* BOXP-1091 案D: the pack-s3 adapter (Obsidian Projects/longhorn-gdrive-test/spec.md §7.2/§7.4).
\* Model of what is on Drive (packs, idx segments, committed backup cfgs) and what is only
\* in the adapter's memory (open pack, packs being uploaded, live index, unpersisted deletes),
\* with a crash possible between any two steps. Uploads of different packs interleave.
\*
\* Left out (see README.md): block contents and sizes (a block is its checksum), meta files
\* other than final backup cfgs, the 3-try upload retry (a failure is one Drop step), the read
\* cache, auth, and Longhorn itself except the one assumption it gives us: GC only deletes a
\* block that no committed cfg references, and never while a backup holds the lock (here:
\* Delete is only enabled for unreferenced blocks).
EXTENDS Naturals, FiniteSets

CONSTANTS Blocks, Cfgs, MaxPacks, Compact

VARIABLES
  dPacks,    \* Drive: pack id -> set of blocks stored in it
  dIdx,      \* Drive: set of idx segments [seq, kind |-> "add"/"del", pack, blocks]
  dCfgs,     \* Drive: committed final cfg -> set of referenced blocks
  open,      \* memory: blocks in the open (unsealed) pack
  up,        \* memory: pack id -> [blocks, stage |-> "pack" | "idx"] being uploaded
  live,      \* memory: block -> pack id (durable, not deleted)
  pdel,      \* memory: unpersisted deletes {<<block, pack>>}
  comp,      \* memory: compaction in progress: <<>> or <<old, new, stage>>
  nextPack, nextSeq

vars == <<dPacks, dIdx, dCfgs, open, up, live, pdel, comp, nextPack, nextSeq>>

None == 0
Seqs == 1..(3 * MaxPacks + 4)

\* Rebuild the index from the idx segments, in seq order (spec §7.2-5).
RECURSIVE Apply(_, _, _)
Apply(m, segs, n) ==
  IF n > (3 * MaxPacks + 4) THEN m
  ELSE LET s == {x \in segs : x.seq = n} IN
    IF s = {} THEN Apply(m, segs, n + 1)
    ELSE LET x == CHOOSE y \in s : TRUE IN
      IF x.kind = "add"
      THEN Apply([b \in Blocks |-> IF b \in x.blocks THEN x.pack ELSE m[b]], segs, n + 1)
      ELSE Apply([b \in Blocks |-> IF <<b, m[b]>> \in x.dels THEN None ELSE m[b]], segs, n + 1)

Rebuilt == Apply([b \in Blocks |-> None], dIdx, 1)
Readable(b, m) == m[b] # None /\ m[b] \in DOMAIN dPacks /\ b \in dPacks[m[b]]
Referenced == UNION {dCfgs[c] : c \in DOMAIN dCfgs}
Idle == open = {} /\ DOMAIN up = {} /\ comp = <<>>

Init ==
  /\ dPacks = [p \in {} |-> {}] /\ dIdx = {} /\ dCfgs = [c \in {} |-> {}]
  /\ open = {} /\ up = [p \in {} |-> {}] /\ live = [b \in Blocks |-> None]
  /\ pdel = {} /\ comp = <<>> /\ nextPack = 1 /\ nextSeq = 1

Put(f, k, v) == [x \in DOMAIN f \cup {k} |-> IF x = k THEN v ELSE f[x]]
Del(f, k) == [x \in DOMAIN f \ {k} |-> f[x]]

\* §7.2-1: a block PUT goes to the open pack (not durable yet).
PutBlock(b) ==
  /\ comp = <<>> /\ b \notin open
  /\ open' = open \cup {b}
  /\ UNCHANGED <<dPacks, dIdx, dCfgs, up, live, pdel, comp, nextPack, nextSeq>>

\* §7.2-2: close the open pack and start uploading it.
Seal ==
  /\ open # {} /\ nextPack <= MaxPacks /\ comp = <<>>
  /\ up' = Put(up, nextPack, [blocks |-> open, stage |-> "pack"])
  /\ open' = {} /\ nextPack' = nextPack + 1
  /\ UNCHANGED <<dPacks, dIdx, dCfgs, live, pdel, comp, nextSeq>>

UploadPack(p) ==
  /\ p \in DOMAIN up /\ up[p].stage = "pack"
  /\ dPacks' = Put(dPacks, p, up[p].blocks)
  /\ up' = Put(up, p, [up[p] EXCEPT !.stage = "idx"])
  /\ UNCHANGED <<dIdx, dCfgs, open, live, pdel, comp, nextPack, nextSeq>>

\* The idx is written only after the pack; blocks deleted meanwhile are left out.
UploadIdx(p) ==
  /\ p \in DOMAIN up /\ up[p].stage = "idx" /\ nextSeq \in Seqs
  /\ dIdx' = dIdx \cup {[seq |-> nextSeq, kind |-> "add", pack |-> p, blocks |-> up[p].blocks, dels |-> {}]}
  /\ live' = [b \in Blocks |-> IF b \in up[p].blocks THEN p ELSE live[b]]
  /\ up' = Del(up, p) /\ nextSeq' = nextSeq + 1
  /\ UNCHANGED <<dPacks, dCfgs, open, pdel, comp, nextPack>>

\* §7.2-2: 3 failures -> the pack's blocks are dropped (the pack file may already be on Drive).
Drop(p) ==
  /\ p \in DOMAIN up
  /\ up' = Del(up, p)
  /\ UNCHANGED <<dPacks, dIdx, dCfgs, open, live, pdel, comp, nextPack, nextSeq>>

\* §7.2-3 (R1 gate): a final cfg is written only when nothing is pending and all its blocks are durable.
Commit(c, bs) ==
  /\ c \notin DOMAIN dCfgs
  /\ \A b \in bs : live[b] # None
  /\ dCfgs' = Put(dCfgs, c, bs)
  /\ UNCHANGED <<dPacks, dIdx, open, up, live, pdel, comp, nextPack, nextSeq>>

\* Longhorn deletes a backup cfg (then GC may delete unreferenced blocks).
DeleteCfg(c) ==
  /\ c \in DOMAIN dCfgs /\ comp = <<>>
  /\ dCfgs' = Del(dCfgs, c)
  /\ UNCHANGED <<dPacks, dIdx, open, up, live, pdel, comp, nextPack, nextSeq>>

\* §7.2-4: delete a block (Longhorn GC: only blocks no committed cfg references).
DeleteBlock(b) ==
  /\ b \notin Referenced /\ comp = <<>>
  /\ (live[b] # None \/ b \in open \/ \E p \in DOMAIN up : b \in up[p].blocks)
  /\ pdel' = IF live[b] # None THEN pdel \cup {<<b, live[b]>>} ELSE pdel
  /\ live' = [live EXCEPT ![b] = None]
  /\ open' = open \ {b}
  /\ up' = [p \in DOMAIN up |-> [up[p] EXCEPT !.blocks = @ \ {b}]]
  /\ UNCHANGED <<dPacks, dIdx, dCfgs, comp, nextPack, nextSeq>>

PersistDel ==
  /\ pdel # {} /\ nextSeq \in Seqs
  /\ dIdx' = dIdx \cup {[seq |-> nextSeq, kind |-> "del", pack |-> None, blocks |-> {}, dels |-> pdel]}
  /\ pdel' = {} /\ nextSeq' = nextSeq + 1
  /\ UNCHANGED <<dPacks, dCfgs, open, up, live, comp, nextPack>>

LiveIn(p) == {b \in Blocks : live[b] = p}

\* §7.2-6: compaction only when idle and after the deletes are persisted.
\* Step 1: write the live blocks of an old pack into a new pack on Drive.
CompactPack(p) ==
  /\ Compact /\ Idle /\ pdel = {} /\ p \in DOMAIN dPacks /\ LiveIn(p) # {} /\ nextPack <= MaxPacks
  /\ dPacks' = Put(dPacks, nextPack, LiveIn(p))
  /\ comp' = <<p, nextPack, "idx">> /\ nextPack' = nextPack + 1
  /\ UNCHANGED <<dIdx, dCfgs, open, up, live, pdel, nextSeq>>

\* Step 2: write the idx of the new pack (the move is durable from here).
CompactIdx ==
  /\ comp # <<>> /\ comp[3] = "idx" /\ nextSeq \in Seqs
  /\ LET old == comp[1] new == comp[2] IN
     /\ dIdx' = dIdx \cup {[seq |-> nextSeq, kind |-> "add", pack |-> new, blocks |-> LiveIn(old), dels |-> {}]}
     /\ live' = [b \in Blocks |-> IF live[b] = old THEN new ELSE live[b]]
  /\ comp' = <<comp[1], comp[2], "rm">> /\ nextSeq' = nextSeq + 1
  /\ UNCHANGED <<dPacks, dCfgs, open, up, pdel, nextPack>>

\* Step 3: delete the old pack.
CompactRm ==
  /\ comp # <<>> /\ comp[3] = "rm"
  /\ dPacks' = Del(dPacks, comp[1])
  /\ comp' = <<>>
  /\ UNCHANGED <<dIdx, dCfgs, open, up, live, pdel, nextPack, nextSeq>>

\* A pack with no live block is deleted directly (deletes persisted first).
RemoveDeadPack(p) ==
  /\ Compact /\ Idle /\ pdel = {} /\ p \in DOMAIN dPacks /\ LiveIn(p) = {}
  /\ p \notin DOMAIN up
  /\ dPacks' = Del(dPacks, p)
  /\ UNCHANGED <<dIdx, dCfgs, open, up, live, pdel, comp, nextPack, nextSeq>>

\* §7.2-5: the Pod stops at any point; the new Pod rebuilds from Drive only, then removes
\* packs without idx and packs with no live block.
AddedPacks == {x.pack : x \in {y \in dIdx : y.kind = "add"}}
CrashAndBoot ==
  /\ LET m == Rebuilt
         keep == {p \in DOMAIN dPacks : p \in AddedPacks /\ \E b \in Blocks : m[b] = p}
     IN /\ dPacks' = [p \in keep |-> dPacks[p]]
        /\ live' = m
  /\ open' = {} /\ up' = [p \in {} |-> {}] /\ pdel' = {} /\ comp' = <<>>
  /\ UNCHANGED <<dIdx, dCfgs, nextPack, nextSeq>>

Next ==
  \/ \E b \in Blocks : PutBlock(b) \/ DeleteBlock(b)
  \/ Seal \/ PersistDel \/ CompactIdx \/ CompactRm \/ CrashAndBoot
  \/ \E p \in 1..MaxPacks : UploadPack(p) \/ UploadIdx(p) \/ Drop(p) \/ CompactPack(p) \/ RemoveDeadPack(p)
  \/ \E c \in Cfgs, bs \in (SUBSET Blocks) \ {{}} : Commit(c, bs)
  \/ \E c \in Cfgs : DeleteCfg(c)

Spec == Init /\ [][Next]_vars

\* R1: every block of a committed cfg can be read from Drive alone (idx + packs), at every step.
R1 == \A c \in DOMAIN dCfgs : \A b \in dCfgs[c] : Readable(b, Rebuilt)
\* R2: every block the rebuilt index calls live is in an existing pack.
R2 == \A b \in Blocks : Rebuilt[b] # None => Readable(b, Rebuilt)
\* R3: a block live in memory survives a crash (Drive's index agrees) and is readable.
R3 == \A b \in Blocks : live[b] # None => (Readable(b, live) /\ Rebuilt[b] = live[b])

TypeOK == nextPack \in 1..(MaxPacks + 1)
=============================================================================
