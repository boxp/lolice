-- Serial attempts against one fixed UID and revision. A failed capture
-- still counts as a start. A lost acknowledgement consumes the revision.
inductive Op where
  | ok | failed | lost | replaced | rejected
  deriving Repr, DecidableEq

def step (ready : Bool) (op : Op) : Bool × Nat :=
  match op with
  | .ok | .failed => (false, if ready then 1 else 0)
  | .lost | .replaced => (false, 0)
  | .rejected => (ready, 0)

def starts : Bool → List Op → Nat
  | _, [] => 0
  | ready, op :: ops =>
    (step ready op).2 + starts (step ready op).1 ops

theorem noRetry (ops : List Op) : starts false ops = 0 := by
  induction ops with
  | nil => rfl
  | cons op ops ih => cases op <;> simp [starts, step, ih]

theorem atMostOnce (ops : List Op) : starts true ops ≤ 1 := by
  induction ops with
  | nil => decide +revert
  | cons op ops ih => cases op <;> simp [starts, step, noRetry, ih]

def traces : Nat → List (List Op)
  | 0 => [[]]
  | n+1 => [Op.ok, .failed, .lost, .replaced, .rejected].flatMap
    fun op => (traces n).map (op :: ·)

def main : IO Unit := do
  for n in [0:5] do
    for ops in traces n do
      let names := ops.map fun op => (reprStr op).drop 3 |>.toString
      IO.println s!"{starts true ops} {String.intercalate "," names}"
