------------------------------- MODULE Hanei -------------------------------
(* BOXP-1548: 本人の Unity への反映の仕組みを常設にした時の、許可・控え・起動の重なり。
   仕様: Obsidian vault Projects/hitohako-3d/vrchat-standing-reflection-spec.md の2〜4節と10節。
   live = git にある許可、sess = 始めて、まだ終わっていない回、stage = 段の印、bak = 段の控え、
   cache = 次の段で使い回す控え。プロジェクトの版は、本人（か、ほかの仕組み）が直すたびに1つ増える数で表す。
   wear = その計画の着が、プロジェクトの中でどうなっているか（none 無い・new 検査した時のまま・mid 更新の段が更新先の ID を入れたが、まだ送っていない・id 送る時に ID が入ったまま）。
   ctl = 着を元に戻すための控え（検査した時の場面）の在りか（none 無い・sess その回の置き場・plan 送った印の隣）。
   入れていない物: 時間の長さ、ファイル1つずつの扱い（写しかけ・消しかけ）、開く直前の見直しと起動の間（同時に開いた時は Unity が片方を断る）、
   本人が着の場面に手を入れた時（その着は、戻さず外さない）。1つの計画の着は1つとみなす。 *)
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
          KeepSend,      \* 送った印を、回が終わっても消さない
          SettleLater,   \* 「前のまま」と分かった着の場面は、その段の終わりだけでなく、起き上がった時と、回の終わりにも戻す
          HandOver,      \* 成否が分からないまま終わる着の控えを、送った印の隣へ移して、次の回へ渡す
          PodClose,      \* 段が Pod と一緒に落ちた時の「閉じた時刻」は、Pod が落ちた（いまの Pod が始まった）時にする。片付けを始めた時にはしない
          StainLater     \* 本人が先に開いていて、戻せないまま譲った着（mid）を覚えておいて、後で外す
Permits == {1, 2}
None == 0
Broken == -1
PlanOf(p) == IF SamePlan THEN 1 ELSE p
Plans == {PlanOf(p) : p \in Permits}

VARIABLES live, exp, gitN, extN,                            \* git と時計
          owner, ver, edits, crashN, oneshot,               \* 本人の Unity・プロジェクトの版・Pod・一回限りの仕組み
          pc, ours, kind, dirt, tool, copyVer,              \* 常駐の台本と、こちらの Unity
          sess, used, stage, bak, cache, closedVer, aside, send, \* PVC に残る印
          wear, ctl,                                        \* 着と、その控え
          sent, ended, opened                               \* 調べるための記録
env  == <<live, exp, gitN, extN>>
proj == <<owner, ver, edits>>
disk == <<sess, used, stage, bak, cache, closedVer, aside, send>>
hist == <<sent, ended, opened>>
mono == <<wear, ctl>>
vars == <<env, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, mono, hist>>

St == IF live = Broken THEN "broken" ELSE IF live = None THEN "none"
      ELSE IF live \in used THEN "used" ELSE IF exp[live] THEN "expired" ELSE "open"
Alive == St = "open" /\ live = sess
Unsure == \E q \in Plans : send[q] = "sending"
MyPlan == PlanOf(sess)
(* 着の片付け。送信が成立していなかった（前のまま）着は、控えがあれば、検査した時の場面へ戻す。w は、いまの着の形 *)
Settled(q, w) == IF send[q] = "unchanged" /\ w = "id" /\ ctl[q] = "sess" THEN "new" ELSE w
(* 段の控えから戻すと、送っていない着は、検査した時のままになる *)
Back(q) == IF wear[q] = "mid" THEN "new" ELSE wear[q]
(* 戻さないまま譲った着。段の控えはもう無いので、覚えていれば外す（送る時は、組み立て直す） *)
Stained(q) == StainLater /\ wear[q] = "mid"
(* 前の回が渡した控えを引き取る（計画を読んだ時） *)
Taken(q) == IF ctl[q] = "plan" /\ send[q] = "sending" THEN "sess" ELSE ctl[q]

Init == /\ live = None /\ exp = [p \in Permits |-> FALSE] /\ gitN = 0 /\ extN = 0
        /\ owner = FALSE /\ ver = 0 /\ edits = 0 /\ crashN = 0 /\ oneshot \in BOOLEAN
        /\ pc = "down" /\ ours = FALSE /\ kind = "none" /\ dirt = FALSE /\ tool = FALSE /\ copyVer = -1
        /\ sess = None /\ used = {} /\ stage = "none" /\ bak = -1 /\ cache = -1 /\ closedVer = -1 /\ aside = FALSE
        /\ send = [q \in Plans |-> "none"] /\ sent = [q \in Plans |-> 0] /\ ended = {} /\ opened = {}
        /\ wear = [q \in Plans |-> "none"] /\ ctl = [q \in Plans |-> "none"]

----------------------------------------------------------------------------
(* 外で起きる事 *)
GitChange == /\ gitN < MaxGit /\ gitN' = gitN + 1
             /\ live' \in ({None, Broken} \cup Permits) \ {live}
             /\ UNCHANGED <<mono, exp, extN, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>
Expire == /\ \E p \in Permits : ~exp[p] /\ exp' = [exp EXCEPT ![p] = TRUE]
          /\ UNCHANGED <<mono, live, gitN, extN, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>
Extend == /\ extN < MaxExtend /\ extN' = extN + 1
          /\ \E p \in Permits : exp[p] /\ exp' = [exp EXCEPT ![p] = FALSE]
          /\ UNCHANGED <<mono, live, gitN, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>
Crash == /\ crashN < MaxCrash /\ pc # "down" /\ crashN' = crashN + 1
         /\ pc' = "down" /\ ours' = FALSE /\ owner' = FALSE /\ oneshot' \in BOOLEAN
         /\ closedVer' = IF PodClose /\ closedVer = -1 THEN ver ELSE closedVer
         /\ UNCHANGED <<mono, env, ver, edits, kind, dirt, tool, copyVer, sess, used, stage, bak, cache, aside, send, hist>>
(* Unity は、同じプロジェクトを二重に開かせない。Pod が立ち上がってすぐ（片付けの前）にも、本人は開ける *)
OwnerOpen == /\ pc # "down" /\ ~ours /\ ~owner /\ edits < MaxEdit /\ owner' = TRUE
             /\ UNCHANGED <<mono, env, ver, edits, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>
OwnerEdit == /\ owner /\ edits < MaxEdit /\ ver' = ver + 1 /\ edits' = edits + 1
             /\ UNCHANGED <<mono, env, owner, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>
OwnerClose == /\ owner /\ owner' = FALSE
              /\ UNCHANGED <<mono, env, ver, edits, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>
(* 一回限りの別の仕組み（訓練着など）。動いている間に、プロジェクトの中身を正しく変える *)
OneShotEdit == /\ pc = "blocked" /\ edits < MaxEdit /\ ver' = ver + 1 /\ edits' = edits + 1
               /\ UNCHANGED <<mono, env, owner, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, disk, hist>>

----------------------------------------------------------------------------
(* 常駐の台本 *)
Boot == /\ pc = "down" /\ pc' = IF oneshot /\ ~RecoverFirst THEN "blocked" ELSE "boot"
        /\ UNCHANGED <<mono, env, proj, crashN, oneshot, ours, kind, dirt, tool, copyVer, disk, hist>>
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
             /\ IF sess = None THEN UNCHANGED mono
                ELSE LET q == MyPlan
                         gone == ~owner /\ bak = -1 /\ Stained(q)
                         w == IF owner THEN wear[q] ELSE IF bak # -1 THEN Back(q) ELSE IF gone THEN "none" ELSE wear[q]
                     IN /\ ctl' = [ctl EXCEPT ![q] = IF gone THEN "none" ELSE Taken(q)]
                        /\ wear' = [wear EXCEPT ![q] = IF SettleLater /\ ~owner THEN Settled(q, w) ELSE w]
             /\ UNCHANGED <<env, owner, edits, crashN, oneshot, ours, kind, copyVer, sess, used, send, hist>>
OneShotGone == /\ pc = "blocked" /\ oneshot' = FALSE /\ pc' = IF RecoverFirst THEN "top" ELSE "boot"
               /\ UNCHANGED <<mono, env, proj, crashN, ours, kind, dirt, tool, copyVer, disk, hist>>

Begin == /\ pc = "top" /\ St = "open" /\ sess = None /\ sess' = live /\ cache' = -1
         /\ ctl' = [ctl EXCEPT ![PlanOf(live)] = Taken(PlanOf(live))]
         /\ UNCHANGED <<wear, env, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, used, stage, bak, closedVer, aside, send, hist>>
MustEnd == /\ sess # None
           /\ \/ St \in {"none", "used"}
              \/ St \in {"open", "expired"} /\ live # sess
              \/ EndsExpired /\ St = "expired" /\ live = sess /\ ~Unsure
AskedEnd == Alive /\ ~Unsure                                          \* 依頼 owari
End == /\ pc = "top" /\ (MustEnd \/ AskedEnd) /\ pc' = "fin"
       /\ UNCHANGED <<mono, env, proj, crashN, oneshot, ours, kind, dirt, tool, copyVer, disk, hist>>
Go == /\ pc = "top" /\ Alive /\ ~owner
      /\ LET q == MyPlan
             w == IF Stained(q) THEN "none" ELSE wear[q]
         IN /\ wear' = [wear EXCEPT ![q] = w] /\ ctl' = [ctl EXCEPT ![q] = IF Stained(q) THEN "none" ELSE @]
            /\ kind' \in IF send[q] = "sending" THEN {"verify"}
                         ELSE IF ~Unsure /\ send[q] = "none" /\ w = "new" THEN {"build", "update"} ELSE {"build"}
      /\ copyVer' = ver /\ pc' = "copy"
      /\ UNCHANGED <<env, proj, crashN, oneshot, ours, dirt, tool, disk, hist>>
(* 控え。取っている間に本人が開いた・中身が変わった時は、始めない *)
CopyDone == /\ pc = "copy"
            /\ LET stale == cache # -1 /\ ~Detect IN
               IF owner \/ (~stale /\ ver # copyVer)
               THEN bak' = -1 /\ pc' = "top"
               ELSE bak' = (IF stale THEN cache ELSE ver) /\ pc' = "place"
            /\ cache' = -1 /\ copyVer' = ver                      \* 控えを取り終えた時の版
            /\ UNCHANGED <<mono, env, proj, crashN, oneshot, ours, kind, dirt, tool, sess, used, stage, closedVer, aside, send, hist>>
Place == /\ pc = "place" /\ tool' = TRUE /\ stage' = kind /\ pc' = "open"
         /\ closedVer' = IF ClosedLate THEN closedVer ELSE -1
         /\ UNCHANGED <<mono, env, proj, crashN, oneshot, ours, kind, dirt, copyVer, sess, used, bak, cache, aside, send, hist>>
(* 開く直前の見直し。合わなければ、置いた物を外して、開かない（前からある物には、まだ触っていない） *)
Open == /\ pc = "open"
        /\ IF owner \/ (LookAgain /\ ver # copyVer) \/ (Recheck /\ ~Alive)
           THEN /\ tool' = FALSE /\ stage' = "none" /\ bak' = -1 /\ pc' = "top"
                /\ UNCHANGED <<ours, dirt, closedVer, opened, wear>>
           ELSE /\ ours' = TRUE /\ dirt' = TRUE /\ closedVer' = -1 /\ pc' = "run"
                /\ opened' = opened \cup {IF Alive /\ sess \notin ended THEN "good" ELSE "bad"}
                /\ wear' = [wear EXCEPT ![MyPlan] = IF kind = "update" /\ @ = "new" THEN "mid" ELSE @]
                /\ UNCHANGED <<tool, stage, bak>>
        /\ UNCHANGED <<ctl, env, proj, crashN, oneshot, kind, copyVer, sess, used, cache, aside, send, sent, ended>>
(* こちらの Unity の中。押すのは本人。許可が生きている間だけ、次の体の番を出す *)
Send == /\ pc = "run" /\ kind = "update" /\ Alive /\ send[MyPlan] = "none"
        /\ send' = [send EXCEPT ![MyPlan] = "sending"] /\ sent' = [sent EXCEPT ![MyPlan] = @ + 1] /\ wear' = [wear EXCEPT ![MyPlan] = "id"]
        /\ UNCHANGED <<ctl, env, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, sess, used, stage, bak, cache, closedVer, aside, ended, opened>>
Result == /\ pc = "run" /\ kind \in {"update", "verify"} /\ send[MyPlan] = "sending"
          /\ \E r \in {"ok", "unchanged"} : send' = [send EXCEPT ![MyPlan] = r]
          /\ UNCHANGED <<mono, env, proj, crashN, oneshot, pc, ours, kind, dirt, tool, copyVer, sess, used, stage, bak, cache, closedVer, aside, hist>>
(* 終わる・途中で落ちる。送信中のまま落ちた時は、印だけが残る *)
Close == /\ pc = "run" /\ ours' = FALSE /\ closedVer' = ver /\ pc' = "closed"
         /\ UNCHANGED <<mono, env, proj, crashN, oneshot, kind, dirt, tool, copyVer, sess, used, stage, bak, cache, aside, send, hist>>
Restore == /\ pc = "closed" /\ PutBack(closedVer) /\ cache' = (IF owner THEN -1 ELSE bak) /\ pc' = "top"
           /\ IF kind = "build" /\ wear[MyPlan] = "none"          \* 組み立てた着は、合格した時だけ残す
              THEN \E pass \in BOOLEAN : IF pass THEN wear' = [wear EXCEPT ![MyPlan] = "new"] /\ ctl' = [ctl EXCEPT ![MyPlan] = "sess"] ELSE UNCHANGED mono
              ELSE wear' = [wear EXCEPT ![MyPlan] = IF owner THEN Back(MyPlan) ELSE Settled(MyPlan, Back(MyPlan))] /\ UNCHANGED ctl
           /\ UNCHANGED <<env, owner, edits, crashN, oneshot, ours, kind, copyVer, sess, used, closedVer, send, hist>>
(* 回の終わり。印を付けてから、送らなかった着を外し、控えを渡し、回の置き場を消す。本人の Unity が開いている間は、着に触らない *)
Fin == /\ pc = "fin" /\ used' = (IF MarkUsed THEN used \cup {sess} ELSE used) /\ ended' = ended \cup {sess} /\ pc' = "fin2"
       /\ send' = IF KeepSend \/ send[MyPlan] = "sending" THEN send ELSE [send EXCEPT ![MyPlan] = "none"]
       /\ UNCHANGED <<mono, env, proj, crashN, oneshot, ours, kind, dirt, tool, copyVer, sess, stage, bak, cache, closedVer, aside, sent, opened>>
Clean == /\ pc = "fin2" /\ pc' = "fin3"
         /\ LET q == MyPlan
                w == IF SettleLater THEN Settled(q, wear[q]) ELSE wear[q]
                drop == send[q] \in {"none", "unchanged"} /\ (w = "new" \/ Stained(q)) /\ ctl[q] = "sess"
            IN /\ (w # wear[q] \/ drop) => ~owner
               /\ wear' = [wear EXCEPT ![q] = IF drop THEN "none" ELSE w]
               /\ ctl' = [ctl EXCEPT ![q] = IF drop THEN "none" ELSE IF HandOver /\ send[q] = "sending" /\ @ = "sess" THEN "plan" ELSE @]
         /\ UNCHANGED <<env, proj, crashN, oneshot, ours, kind, dirt, tool, copyVer, disk, hist>>
Fin3 == /\ pc = "fin3" /\ sess' = None /\ cache' = -1 /\ pc' = "top"
        /\ ctl' = [ctl EXCEPT ![MyPlan] = IF @ = "sess" THEN "none" ELSE @]
        /\ UNCHANGED <<wear, env, proj, crashN, oneshot, ours, kind, dirt, tool, copyVer, used, stage, bak, closedVer, aside, send, hist>>

Loop == Boot \/ BootClean \/ OneShotGone \/ Begin \/ CopyDone \/ Place \/ Open \/ Close \/ Restore \/ Fin \/ Clean \/ Fin3
Next == \/ GitChange \/ Expire \/ Extend \/ Crash \/ OwnerOpen \/ OwnerEdit \/ OwnerClose \/ OneShotEdit
        \/ Loop \/ End \/ Go \/ Send \/ Result
(* 止まらない物: 常駐の台本・期限などでの終わり・本人の Unity はいつか閉じる。本人が開け閉めを繰り返しても、閉じている時が何度でも来るなら、片付けの番も来る（SF） *)
Spec == Init /\ [][Next]_vars /\ WF_vars(Loop) /\ SF_vars(Clean) /\ WF_vars(End /\ MustEnd) /\ WF_vars(OwnerClose)

----------------------------------------------------------------------------
(* 性質 *)
TypeOK == /\ live \in {None, Broken} \cup Permits /\ sess \in {None} \cup Permits /\ used \subseteq Permits
          /\ pc \in {"down", "boot", "blocked", "top", "copy", "place", "open", "run", "closed", "fin", "fin2", "fin3"}
          /\ bak \in -1..MaxEdit /\ cache \in -1..MaxEdit /\ ver \in 0..MaxEdit
OpensOnlyWithPermit == "bad" \notin opened            \* 許可が生きている時だけ開く。終わった許可では二度と開かない
SendsOnce == \A q \in Plans : sent[q] <= 1            \* 1つの計画で送るのは1回だけ
KeepsEdits == ver = edits                             \* 本人（と、ほかの仕組み）の直しを、控えで消さない
NothingLeft == pc \in {"top", "blocked"} => ~ours /\ ~tool /\ (dirt => aside) \* 段の外と、ほかの仕組みの番では、こちらの物が残っていない
Cleared == pc = "top" /\ sess = None => \A q \in Plans : send[q] \in {"none", "unchanged"} => wear[q] = "none" \* 休みの間、送っていない着・前のままだった着は残っていない（次の計画が、同じ場所に組み立てられる）
Settles == <>[](St \in {"none", "used"} \/ (St = "expired" /\ ~Unsure)) => <>[](sess = None) \* 許可が終われば、いつか休みに戻る
=============================================================================
