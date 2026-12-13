---------------------------- MODULE LocationSync ----------------------------
(* BOXP-1198: the home BFF pushes the whole location state of one slot to the
   Hermes plugin kohako-location; the plugin keeps it in memory for Keep ticks.
   Spec: vault Projects/kohako-home/location-spec.md rules D-12..14 and
   "形式検証の判断". The model is written from the spec, not from the code.

   Processes: the BFF (state, version rev), the network (unordered, messages may
   be lost or delayed up to NetMax ticks), the plugin (forgets everything on a
   Hermes restart, which also ends the running turn) and one turn at a time.

   Switches (TRUE in the implementation):
     UseRev      the plugin drops a push whose rev is lower than the one held
     PreSync     a turn starts only after the plugin holds the BFF's current rev
     FreshResend the BFF never re-sends an old payload (it reads the state when
                 it sends) *)
EXTENDS Naturals, FiniteSets

CONSTANTS Keep, NetMax, MaxTime, MaxRev, UseRev, PreSync, FreshResend

VARIABLES bffOn, bffFix, rev, offAt, net, last, pl, turn, now

vars == <<bffOn, bffFix, rev, offAt, net, last, pl, turn, now>>

Msg == [rev : 0..MaxRev, on : BOOLEAN, fix : BOOLEAN, at : 0..MaxTime]
Empty == [held |-> FALSE, rev |-> 0, on |-> FALSE, fix |-> FALSE, recv |-> 0]
NoMsg == [rev |-> 0, on |-> FALSE, fix |-> FALSE, at |-> 0]

TypeOK ==
  /\ bffOn \in BOOLEAN /\ bffFix \in BOOLEAN /\ rev \in 0..MaxRev
  /\ offAt \in 0..MaxTime \cup {MaxTime + 1}
  /\ net \subseteq Msg /\ last \in Msg
  /\ pl \in [held : BOOLEAN, rev : 0..MaxRev, on : BOOLEAN, fix : BOOLEAN, recv : 0..MaxTime]
  /\ turn \in {"none", "on", "off"}
  /\ now \in 0..MaxTime

\* offAt = MaxTime + 1 means "not off since the last ON / never off"
Init ==
  /\ bffOn = TRUE /\ bffFix = FALSE /\ rev = 0 /\ offAt = MaxTime + 1
  /\ net = {} /\ last = NoMsg /\ pl = Empty /\ turn = "none" /\ now = 0

Measure ==
  /\ bffOn /\ rev < MaxRev
  /\ bffFix' = TRUE /\ rev' = rev + 1
  /\ UNCHANGED <<bffOn, offAt, net, last, pl, turn, now>>

Off ==
  /\ rev < MaxRev
  /\ bffOn' = FALSE /\ bffFix' = FALSE /\ rev' = rev + 1
  /\ offAt' = IF bffOn THEN now ELSE offAt
  /\ UNCHANGED <<net, last, pl, turn, now>>

On ==
  /\ ~bffOn /\ rev < MaxRev
  /\ bffOn' = TRUE /\ rev' = rev + 1 /\ offAt' = MaxTime + 1
  /\ turn' = IF turn = "off" THEN "on" ELSE turn
  /\ UNCHANGED <<bffFix, net, last, pl, now>>

\* The BFF sends the state it has now (rule 12).
\* At most two pushes in flight (a timed-out one and the next). The last payload is remembered only for
\* the broken FreshResend variant (a retry that re-sends it later as it was).
Send ==
  LET m == [rev |-> rev, on |-> bffOn, fix |-> bffFix, at |-> now] IN
  /\ Cardinality(net) < 2
  /\ net' = net \cup {m}
  /\ last' = IF FreshResend THEN last ELSE m
  /\ UNCHANGED <<bffOn, bffFix, rev, offAt, pl, turn, now>>

\* Broken variant only: a retry of an old payload.
Resend ==
  /\ ~FreshResend /\ Cardinality(net) < 2 /\ last # NoMsg
  /\ net' = net \cup {[last EXCEPT !.at = now]}
  /\ UNCHANGED <<bffOn, bffFix, rev, offAt, last, pl, turn, now>>

Deliver ==
  \E m \in net :
    /\ now - m.at <= NetMax
    /\ net' = net \ {m}
    /\ pl' = IF ~UseRev \/ ~pl.held \/ m.rev >= pl.rev
               THEN [held |-> TRUE, rev |-> m.rev, on |-> m.on, fix |-> m.fix, recv |-> now]
               ELSE pl
    /\ UNCHANGED <<bffOn, bffFix, rev, offAt, last, turn, now>>

Lose ==
  \E m \in net :
    /\ net' = net \ {m}
    /\ UNCHANGED <<bffOn, bffFix, rev, offAt, last, pl, turn, now>>

Restart ==
  /\ pl' = Empty /\ turn' = "none"
  /\ UNCHANGED <<bffOn, bffFix, rev, offAt, net, last, now>>

TurnStart ==
  /\ turn = "none"
  /\ ~PreSync \/ (pl.held /\ pl.rev = rev)
  /\ turn' = IF bffOn THEN "on" ELSE "off"
  /\ UNCHANGED <<bffOn, bffFix, rev, offAt, net, last, pl, now>>

TurnEnd ==
  /\ turn # "none" /\ turn' = "none"
  /\ UNCHANGED <<bffOn, bffFix, rev, offAt, net, last, pl, now>>

Tick ==
  /\ now < MaxTime /\ now' = now + 1
  /\ UNCHANGED <<bffOn, bffFix, rev, offAt, net, last, pl, turn>>

Next == Measure \/ Off \/ On \/ Send \/ Resend \/ Deliver \/ Lose \/ Restart
        \/ TurnStart \/ TurnEnd \/ Tick

Spec == Init /\ [][Next]_vars

\* What the tool would return now: a position (rule 14: forgotten Keep ticks after the last push).
Readable == pl.held /\ pl.on /\ pl.fix /\ now - pl.recv <= Keep

\* A turn that started (after its push succeeded) while sharing was OFF, with no ON since, never reads a position.
TurnAfterOffReadsNothing == turn = "off" => ~Readable

\* Once OFF for longer than a delayed push plus the plugin's keep time, nothing is readable.
OffIsBounded == (~bffOn /\ offAt <= MaxTime /\ now - offAt > NetMax + Keep) => ~Readable

\* Sanity (expected to be violated: shows the model reaches a readable position at all).
NeverReadable == ~Readable
=============================================================================
