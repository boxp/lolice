---------------------------- MODULE Once ----------------------------
EXTENDS Naturals, FiniteSets
Workers == {1, 2}
VARIABLES gate, phase, starts
vars == <<gate, phase, starts>>
Init == /\ gate = "ready"
        /\ phase = [i \in Workers |-> "pending"]
        /\ starts = 0
Patch(i) ==
  /\ phase[i] = "pending"
  /\ phase' = [phase EXCEPT ![i] = IF gate = "ready" THEN "ack" ELSE "end"]
  /\ gate' = IF gate = "ready" THEN "spent" ELSE gate
  /\ UNCHANGED starts
Receive(i) ==
  /\ phase[i] = "ack"
  /\ phase' = [phase EXCEPT ![i] = "end"]
  /\ starts' = starts + 1
  /\ UNCHANGED gate
Interrupt(i) ==
  /\ phase[i] # "end"
  /\ phase' = [phase EXCEPT ![i] = "end"]
  /\ UNCHANGED <<gate, starts>>
Replace == /\ gate # "obsolete"
           /\ gate' = "obsolete"
           /\ UNCHANGED <<phase, starts>>
Next == Replace \/ (\E i \in Workers : Patch(i) \/ Receive(i) \/ Interrupt(i))
        \/ ((\A i \in Workers : phase[i] = "end") /\ UNCHANGED vars)
Safe == /\ starts + Cardinality({i \in Workers : phase[i] = "ack"}) <= 1
        /\ (gate = "ready" => starts = 0 /\ \A i \in Workers : phase[i] # "ack")
=====================================================================
