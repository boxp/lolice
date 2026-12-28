-------------------------- MODULE CompactGate --------------------------
\* BOXP-1361 §7.2-6. One pending S3 request, a backlog of eligible packs.
\* "safe" means all locks absent or known expired. "quiet" includes upload
\* guards. PackS3 checks the data steps within a single exclusive section.
VARIABLES phase, locks, quiet, pending, oweTurn
vars == <<phase, locks, quiet, pending, oweTurn>>
Kinds == {"safe", "active", "unknown"}
Eligible == locks = "safe" /\ quiet
Init ==
  /\ phase = "free" /\ locks \in Kinds /\ quiet \in BOOLEAN
  /\ pending = FALSE /\ oweTurn = FALSE

Arrive ==
  /\ ~pending /\ pending' = TRUE
  /\ UNCHANGED <<phase, locks, quiet, oweTurn>>
\* A request can refresh a lock after the optimistic check.
Serve ==
  /\ pending /\ phase \in {"free", "checked"}
  /\ pending' = FALSE /\ locks' \in Kinds /\ quiet' = FALSE
  /\ oweTurn' = FALSE /\ UNCHANGED phase
Time ==
  /\ phase \in {"free", "checked"}
  /\ quiet' = TRUE
  /\ locks' \in (IF locks = "active" THEN {"active", "safe"} ELSE {locks})
  /\ UNCHANGED <<phase, pending, oweTurn>>
Check ==
  /\ phase = "free" /\ Eligible /\ phase' = "checked"
  /\ UNCHANGED <<locks, quiet, pending, oweTurn>>
Acquire ==
  /\ phase = "checked" /\ ~pending /\ phase' = "held"
  /\ UNCHANGED <<locks, quiet, pending, oweTurn>>
Recheck ==
  /\ phase = "held"
  /\ phase' = IF Eligible THEN "one" ELSE "free"
  /\ UNCHANGED <<locks, quiet, pending, oweTurn>>
\* Success and exceptions both release. Record any waiter owed a turn.
Release ==
  /\ phase = "one" /\ phase' = "free" /\ oweTurn' = pending
  /\ UNCHANGED <<locks, quiet, pending>>
Next == Arrive \/ Serve \/ Time \/ Check \/ Acquire \/ Recheck \/ Release
Spec == Init /\ [][Next]_vars /\ WF_vars(Serve) /\ WF_vars(Recheck) /\ WF_vars(Release)
Protected == phase = "one" => Eligible
Yield == oweTurn => (pending /\ phase \in {"free", "checked"})
Progress == pending ~> ~pending
=======================================================================
