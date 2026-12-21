-- Sequential abstraction: one step handles at most one candidate; waiting requests
-- precede the next exclusive step. Crash/restart and I/O are outside this model.
structure S where
  candidates : Nat
  waiting : Bool
  lockBlocks : Bool
  processed : Nat
  requests : Nat
  deriving DecidableEq, Repr

def step (s : S) : S :=
  if s.waiting then {s with waiting := false, requests := s.requests + 1}
  else if s.lockBlocks || s.candidates == 0 then s
  else {s with candidates := s.candidates - 1, processed := s.processed + 1}

theorem waiting_first (s : S) (h : s.waiting = true) :
    (step s).processed = s.processed ∧ (step s).requests = s.requests + 1 := by
  simp [step, h]

theorem blocked (s : S) (h : s.waiting = false) (b : s.lockBlocks = true) :
    step s = s := by simp [step, h, b]

theorem one_per_step (s : S) : (step s).processed ≤ s.processed + 1 := by
  simp only [step]; split <;> simp_all <;> split <;> simp_all

-- All sequences of (request waiting, blocking lock) up to depth 4.
-- Two eligible packs initially. Emit expected remaining counts for replay.bb.
def traces (n : Nat) (s : S) (acc : String) : List String :=
  match n with
  | 0 => [acc]
  | n+1 => [false, true].flatMap fun w => [false, true].flatMap fun b =>
      let t := step {s with waiting := w, lockBlocks := b}
      traces n t (acc ++ s!"{w.toNat}{b.toNat}{t.candidates}")

def main : IO Unit := do
  for line in traces 4 ⟨2, false, false, 0, 0⟩ "" do
    IO.println line
