inductive Observation where
  | met | below | unknown
open Observation

-- 状態は直近の有効な観測が到達だったか。出力の第2成分が通知。
def step (active : Bool) : Observation → Bool × Bool
  | met => (true, !active)
  | below => (false, false)
  | unknown => (active, false)

theorem first_hit : step false met = (true, true) := rfl
theorem sustained : step true met = (true, false) := rfl
theorem gap (a : Bool) : step a unknown = (a, false) := rfl
theorem rearm (a : Bool) : step a below = (false, false) := rfl

theorem no_repeat (xs : List Observation) (h : below ∉ xs) :
    xs.foldl (fun s o => ((step s.1 o).1, s.2 || (step s.1 o).2))
      (true, false) = (true, false) := by
  induction xs with
  | nil => rfl
  | cons x xs ih =>
    simp at h
    cases x with
    | below => exact absurd rfl h.1
    | met | unknown => exact ih h.2

def main : IO Unit := do
  for a in [false,true] do
    for (o,n) in [(met,"met"),(below,"below"),(unknown,"unknown")] do
      let (b,send) := step a o
      IO.println s!"[{a} :{n} {b} {send}]"
