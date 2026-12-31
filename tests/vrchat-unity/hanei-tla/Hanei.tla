------------------------------- MODULE Hanei -------------------------------
(* BOXP-1548: 本人の Unity への反映の仕組みを常設にした時の、許可・控え・起動の重なり。
   仕様: Obsidian vault Projects/hitohako-3d/vrchat-standing-reflection-spec.md の2〜4節と10節。
   live = git にある許可、sess = 始めて、まだ終わっていない回、stage = 段の印、bak = 段の控え、
   cache = 次の段で使い回す控え。プロジェクトの版は、本人（か、ほかの仕組み）が直すたびに1つ増える数で表す。
   入れていない物: 時間の長さ、ファイル1つずつの扱い、開く直前の見直しと起動の間（同時に開いた時は Unity が片方を断る）。 *)
EXTENDS Integers, FiniteSets
CONSTANTS MaxGit, MaxCrash, MaxEdit, MaxExtend,
          SamePlan,      \* 2枚の許可が、同じ計画を指す（出し直し）
          Recheck,       \* 開く直前に、許可をもう一度見る
          LookAgain,     \* 開く直前に、控えの後に変わった物が無いかを見る
          ClosedLate,    \* 「閉じた時刻」の印は、こちらの Unity を起こす時まで消さない
          Detect,        \* 控えを使い回す時に、変わったファイルを写し直す
          RecoverFirst,  \* Pod が立ち上がったら、一回限りの仕組みより先に、前の段の片付けをする
          MarkUsed,      \* 終わった回に、使い終わりの印を付ける
          EndsExpired,   \* 期限が来たら、回を終える
          KeepSend       \* 送った印を、回が終わっても消さない
Permits == {1, 2}
None == 0
Broken == -1
PlanOf(p) == IF SamePlan THEN 1 ELSE p
Plans == {PlanOf(p) : p \in Permits}

VARIABLES live, exp, gitN, extN,                            \* git と時計
          owner, ver, edits, crashN, oneshot,               \* 本人の Unity・プロジェクトの版・Pod・一回限りの仕組み
          pc, ours, kind, dirt, tool, copyVer,              \* 常駐の台本と、こちらの Unity
          sess, used, stage, bak, cache, closedVer, aside, send, \* PVC に残る印
          sent, ended, opened                               \* 調べるための記録
env  == <<live, exp, gitN, extN>>
proj == <<owner, ver, edits>>
disk == <<sess, used, stage, bak, cache, closedVer, aside, send>>
hist == <<sent, ended, opened>>
vars == <<env, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>

St == IF live = Broken THEN "broken" ELSE IF live = None THEN "none"
      ELSE IF live \in used THEN "used" ELSE IF exp[live] THEN "expired" ELSE "open"
Alive == St = "open" /\ live = sess
Unsure == \E q \in Plans : send[q] = "sending"
MyPlan == PlanOf(sess)

Init == /\ live = None /\ exp = [p \in Permits |-> FALSE] /\ gitN = 0 /\ extN = 0
        /\ owner = FALSE /\ ver = 0 /\ edits = 0 /\ crashN = 0 /\ oneshot \in BOOLEAN
        /\ pc = "down" /\ ours = FALSE /\ kind = "none" /\ dirt = FALSE /\ tool = FALSE /\ copyVer = -1
        /\ sess = None /\ used = {} /\ stage = "none" /\ bak = -1 /\ cache = -1 /\ closedVer = -1 /\ aside = FALSE
        /\ send = [q \in Plans |-> "none"] /\ sent = [q \in Plans |-> 0] /\ ended = {} /\ opened = {}

----------------------------------------------------------------------------
(* 外で起きる事 *)
GitChange == /\ gitN < MaxGit /\ gitN' = gitN + 1
             /\ live' \in ({None, Broken} \cup Permits) \ {live}
             /\ UNCHANGED <<exp, extN, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>
Expire == /\ \E p \in Permits : ~exp[p] /\ exp' = [exp EXCEPT ![p] = TRUE]
          /\ UNCHANGED <<live, gitN, extN, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>
Extend == /\ extN < MaxExtend /\ extN' = extN + 1
          /\ \E p \in Permits : exp[p] /\ exp' = [exp EXCEPT ![p] = FALSE]
          /\ UNCHANGED <<live, gitN, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>
Crash == /\ crashN < MaxCrash /\ pc # "down" /\ crashN' = crashN + 1
         /\ pc' = "down" /\ ours' = FALSE /\ owner' = FALSE /\ oneshot' \in BOOLEAN
         /\ UNCHANGED <<env, ver, edits, kind, dirt, tool, copyVer, disk, hist>>
(* Unity は、同じプロジェクトを二重に開かせない *)
OwnerOpen == /\ pc \notin {"down", "boot"} /\ ~ours /\ ~owner /\ edits < MaxEdit /\ owner' = TRUE
             /\ UNCHANGED <<env, ver, edits, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>
OwnerEdit == /\ owner /\ edits < MaxEdit /\ ver' = ver + 1 /\ edits' = edits + 1
             /\ UNCHANGED <<env, owner, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>
OwnerClose == /\ owner /\ owner' = FALSE
              /\ UNCHANGED <<env, ver, edits, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>
(* 一回限りの別の仕組み（訓練着など）。動いている間に、プロジェクトの中身を正しく変える *)
OneShotEdit == /\ pc = "blocked" /\ edits < MaxEdit /\ ver' = ver + 1 /\ edits' = edits + 1
               /\ UNCHANGED <<env, owner, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>

----------------------------------------------------------------------------
(* 常駐の台本 *)
Boot == /\ pc = "down" /\ pc' = IF oneshot /\ ~RecoverFirst THEN "blocked" ELSE "boot"
        /\ UNCHANGED <<env, proj, crashN, oneshot, ours, kind, dirt, tool, copyVer, disk, hist>>
(* 控えから戻す。こちらの Unity が閉じた後（cv）に本人が直した物は、戻さない *)
PutBack(cv) == /\ ver' = IF ver > cv \/ bak = -1 THEN ver ELSE bak
               /\ dirt' = FALSE /\ tool' = FALSE /\ stage' = "none" /\ bak' = -1 /\ UNCHANGED aside
(* 本人の Unity が開いている時は、戻さずに控えを残す *)
SetAside == /\ tool' = FALSE /\ stage' = "none" /\ bak' = -1 /\ aside' = TRUE /\ UNCHANGED <<ver, dirt>>
(* 前の段の片付け。「閉じた時刻」の印が無ければ、いまを閉じた時刻とする *)
BootClean == /\ pc = "boot"
             /\ closedVer' = IF closedVer = -1 THEN ver ELSE closedVer
             /\ IF stage = "none" /\ bak = -1 THEN UNCHANGED <<ver, dirt, tool, stage, bak, aside>>
                ELSE IF owner THEN SetAside ELSE PutBack(closedVer')
             /\ cache' = -1 /\ pc' = IF oneshot THEN "blocked" ELSE "top"
             /\ UNCHANGED <<env, owner, edits, crashN, oneshot, ours, kind, copyVer, sess, used, send, hist>>
OneShotGone == /\ pc = "blocked" /\ oneshot' = FALSE /\ pc' = IF RecoverFirst THEN "top" ELSE "boot"
               /\ UNCHANGED <<env, proj, crashN, ours, kind, dirt, tool, copyVer, disk, hist>>

Begin == /\ pc = "top" /\ St = "open" /\ sess = None /\ sess' = live /\ cache' = -1
         /\ UNCHANGED <<env, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, used, stage, bak, closedVer, aside, send, hist>>
MustEnd == /\ sess # None
           /\ \/ St \in {"none", "used"}
              \/ St \in {"open", "expired"} /\ live # sess
              \/ EndsExpired /\ St = "expired" /\ live = sess /\ ~Unsure
AskedEnd == Alive /\ ~Unsure                                          \* 依頼 owari
End == /\ pc = "top" /\ (MustEnd \/ AskedEnd) /\ pc' = "fin"
       /\ UNCHANGED <<env, proj, crashN, oneshot, ours, kind, dirt, tool, copyVer, disk, hist>>
Go == /\ pc = "top" /\ Alive /\ ~owner
      /\ kind' \in IF send[MyPlan] = "sending" THEN {"verify"}
                   ELSE IF ~Unsure /\ send[MyPlan] = "none" THEN {"build", "update"} ELSE {"build"}
      /\ copyVer' = ver /\ pc' = "copy"
      /\ UNCHANGED <<env, proj, crashN, oneshot, ours, dirt, tool, disk, hist>>
(* 控え。取っている間に本人が開いた・中身が変わった時は、始めない *)
CopyDone == /\ pc = "copy"
            /\ LET stale == cache # -1 /\ ~Detect IN
               IF owner \/ (~stale /\ ver # copyVer)
               THEN bak' = -1 /\ pc' = "top"
               ELSE bak' = (IF stale THEN cache ELSE ver) /\ pc' = "place"
            /\ cache' = -1 /\ copyVer' = ver                      \* 控えを取り終えた時の版
            /\ UNCHANGED <<env, proj, crashN, oneshot, ours, kind, dirt, tool, sess, used, stage, closedVer, aside, send, hist>>
Place == /\ pc = "place" /\ tool' = TRUE /\ stage' = kind /\ pc' = "open"
         /\ closedVer' = IF ClosedLate THEN closedVer ELSE -1
         /\ UNCHANGED <<env, proj, crashN, oneshot, ours, kind, dirt, copyVer, sess, used, bak, cache, aside, send, hist>>
(* 開く直前の見直し。合わなければ、置いた物を外して、開かない（前からある物には、まだ触っていない） *)
Open == /\ pc = "open"
        /\ IF owner \/ (LookAgain /\ ver # copyVer) \/ (Recheck /\ ~Alive)
           THEN /\ tool' = FALSE /\ stage' = "none" /\ bak' = -1 /\ pc' = "top"
                /\ UNCHANGED <<ours, dirt, closedVer, opened>>
           ELSE /\ ours' = TRUE /\ dirt' = TRUE /\ closedVer' = -1 /\ pc' = "run"
                /\ opened' = opened \cup {IF Alive /\ sess \notin ended THEN "good" ELSE "bad"}
                /\ UNCHANGED <<tool, stage, bak>>
        /\ UNCHANGED <<env, proj, crashN, oneshot, kind, copyVer, sess, used, cache, aside, send, sent, ended>>
(* こちらの Unity の中。押すのは本人。許可が生きている間だけ、次の体の番を出す *)
Send == /\ pc = "run" /\ kind = "update" /\ Alive /\ send[MyPlan] = "none"
        /\ send' = [send EXCEPT ![MyPlan] = "sending"] /\ sent' = [sent EXCEPT ![MyPlan] = @ + 1]
        /\ UNCHANGED <<env, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, sess, used, stage, bak, cache, closedVer, aside, ended, opened>>
Result == /\ pc = "run" /\ kind \in {"update", "verify"} /\ send[MyPlan] = "sending"
          /\ \E r \in {"ok", "unchanged"} : send' = [send EXCEPT ![MyPlan] = r]
          /\ UNCHANGED <<env, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, sess, used, stage, bak, cache, closedVer, aside, hist>>
(* 終わる・途中で落ちる。送信中のまま落ちた時は、印だけが残る *)
Close == /\ pc = "run" /\ ours' = FALSE /\ closedVer' = ver /\ pc' = "closed"
         /\ UNCHANGED <<env, proj, crashN, oneshot, kind, dirt, tool, copyVer, sess, used, stage, bak, cache, aside, send, hist>>
Restore == /\ pc = "closed" /\ PutBack(closedVer) /\ cache' = (IF owner THEN -1 ELSE bak) /\ pc' = "top"
           /\ UNCHANGED <<env, owner, edits, crashN, oneshot, ours, kind, copyVer, sess, used, closedVer, send, hist>>
(* 回の終わり。印を付けてから、回の置き場を消す *)
Fin == /\ pc = "fin" /\ used' = (IF MarkUsed THEN used \cup {sess} ELSE used) /\ ended' = ended \cup {sess} /\ pc' = "fin2"
       /\ send' = IF KeepSend \/ send[MyPlan] = "sending" THEN send ELSE [send EXCEPT ![MyPlan] = "none"]
       /\ UNCHANGED <<env, proj, crashN, oneshot, ours, kind, dirt, tool, copyVer, sess, stage, bak, cache, closedVer, aside, sent, opened>>
Fin2 == /\ pc = "fin2" /\ sess' = None /\ cache' = -1 /\ pc' = "top"
        /\ UNCHANGED <<env, proj, crashN, oneshot, ours, kind, dirt, tool, copyVer, used, stage, bak, closedVer, aside, send, hist>>

Loop == Boot \/ BootClean \/ OneShotGone \/ Begin \/ CopyDone \/ Place \/ Open \/ Close \/ Restore \/ Fin \/ Fin2
Next == \/ GitChange \/ Expire \/ Extend \/ Crash \/ OwnerOpen \/ OwnerEdit \/ OwnerClose \/ OneShotEdit
        \/ Loop \/ End \/ Go \/ Send \/ Result
Spec == Init /\ [][Next]_vars /\ WF_vars(Loop) /\ WF_vars(End /\ MustEnd) /\ WF_vars(OwnerClose)

----------------------------------------------------------------------------
(* 性質 *)
TypeOK == /\ live \in {None, Broken} \cup Permits /\ sess \in {None} \cup Permits /\ used \subseteq Permits
          /\ pc \in {"down", "boot", "blocked", "top", "copy", "place", "open", "run", "closed", "fin", "fin2"}
          /\ bak \in -1..MaxEdit /\ cache \in -1..MaxEdit /\ ver \in 0..MaxEdit
OpensOnlyWithPermit == "bad" \notin opened            \* 許可が生きている時だけ開く。終わった許可では二度と開かない
SendsOnce == \A q \in Plans : sent[q] <= 1            \* 1つの計画で送るのは1回だけ
KeepsEdits == ver = edits                             \* 本人（と、ほかの仕組み）の直しを、控えで消さない
NothingLeft == pc \in {"top", "blocked"} => ~ours /\ ~tool /\ (dirt => aside) \* 段の外と、ほかの仕組みの番では、こちらの物が残っていない
Settles == <>[](St \in {"none", "used"} \/ (St = "expired" /\ ~Unsure)) => <>[](sess = None) \* 許可が終われば、いつか休みに戻る
=============================================================================
