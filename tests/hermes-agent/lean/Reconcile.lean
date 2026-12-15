/-
BOXP-1149: 監視 cron の登録票照合（collect / ack）のモデル（仕様: Obsidian Projects/task-board-monitor-reconcile/spec.md）。
票 1 枚だけを扱う（照合は票ごとに独立で、streak と baseline だけが全体の値）。

  lean tests/hermes-agent/lean/Reconcile.lean         # 定理の確認
  lean --run tests/hermes-agent/lean/Reconcile.lean   # 照合用の表（tests/hermes-agent/reconcile-steps.txt）を出す

モデルに入れていないもの: 複数票の組合せ、runbook の登録行の増減、時刻（since）、本当の並行実行（実装は lock で 2 本目を拒否するだけ）、
LLM の判断、状態ファイルの破損、notice の 8 回周期の後半（深さ 4 では streak は 3 までしか届かない）。
-/

/-- 事象: 票の変更 / collect（読めた）/ collect（読めない）/ 最新 run の ack / 古い run の ack / この票を keep した最新 run の ack。 -/
inductive Ev | edit | collectOk | collectBad | ackLast | ackStale | ackKeep
  deriving DecidableEq, Repr

def Ev.name : Ev → String
  | .edit => "edit" | .collectOk => "collect" | .collectBad => "collect-unreadable"
  | .ackLast => "ack" | .ackStale => "ack-stale" | .ackKeep => "ack-keep"

def allEvents : List Ev := [.edit, .collectOk, .collectBad, .ackLast, .ackStale, .ackKeep]

/-- pending: その回の run と、読めた版（none = 読めない）。 -/
structure Pending where
  read : Option Nat
  deriving DecidableEq, Repr

structure St where
  ver : Nat                    -- 票の今の版
  based : Bool                 -- confirmed がある（一度でも ack した）
  confirmed : Option Nat       -- ack 済みの版
  pending : Option Pending
  attempts : Nat               -- 変化として出した回数（確認されると 0）
  streak : Nat
  seen : List Nat              -- ghost: collect が「変化」または baseline として出した版
  deriving DecidableEq, Repr

def init : St := ⟨0, false, none, none, 0, 0, []⟩

/-- collect の出力。 -/
structure Obs where
  changed : Bool
  retry : Bool
  attempts : Nat
  unreadable : Bool
  baseline : Bool
  unverified : Bool
  notice : Bool
  streak : Nat
  deriving DecidableEq, Repr

def noticeAt (k : Nat) : Bool := k == 2 || (k ≥ 10 && (k - 2) % 8 == 0)

def collect (s : St) (readable : Bool) : St × Obs :=
  let streak := if s.pending.isSome then s.streak + 1 else s.streak
  let baseline := !s.based
  let read := if readable then some s.ver else none
  let changed := readable && !baseline && s.confirmed != some s.ver
  let attempts := if changed then s.attempts + 1 else if readable && !baseline then 0 else s.attempts
  let unverified := !baseline && (!readable || changed)
  let seen := if readable && (changed || baseline) then s.ver :: s.seen else s.seen
  ({ s with pending := some ⟨read⟩, attempts, streak, seen },
   ⟨changed, changed && attempts > 1, attempts, !readable, baseline, unverified, noticeAt streak, streak⟩)

/-- ack: 成功なら (新状態, true)、拒否なら (同じ状態, false)。 -/
def ack (s : St) (keep : Bool) : St × Bool :=
  match s.pending with
  | none => (s, false)
  | some p =>
    let confirmed := if keep then s.confirmed else (match p.read with | some v => some v | none => s.confirmed)
    let attempts := if !keep && p.read.isSome then 0 else s.attempts
    let streak := if p.read.isNone then s.streak + 1 else 0
    ({ s with based := true, confirmed, pending := none, attempts, streak }, true)

/-- 1 手の結果: 新しい状態と、出力の文字列。 -/
def step (s : St) : Ev → St × String
  | .edit => ({ s with ver := s.ver + 1 }, "edit")
  | .collectOk => let (t, o) := collect s true; (t, enc o)
  | .collectBad => let (t, o) := collect s false; (t, enc o)
  | .ackLast => let (t, ok) := ack s false; (t, s!"ack={if ok then "ok" else "refused"},streak={t.streak}")
  | .ackStale => (s, s!"ack=refused,streak={s.streak}")
  | .ackKeep => let (t, ok) := ack s true; (t, s!"ack={if ok then "ok" else "refused"},streak={t.streak}")
where
  b (x : Bool) : String := if x then "1" else "0"
  enc (o : Obs) : String :=
    s!"changed={b o.changed},retry={b o.retry},attempts={o.attempts},unreadable={b o.unreadable},baseline={b o.baseline},unverified={b o.unverified},notice={b o.notice},streak={o.streak}"

def run (s : St) : List Ev → St
  | [] => s
  | e :: es => run (step s e).1 es

/-- 長さ n の事象列すべて。 -/
def seqs : Nat → List (List Ev)
  | 0 => [[]]
  | n + 1 => (seqs n).flatMap fun es => allEvents.map fun e => es ++ [e]

def depth : Nat := 4
def reachable : List St := (List.range (depth + 1)).flatMap fun n => (seqs n).map (run init)

/-- P1（取りこぼしなし）: confirmed は collect が「変化」か baseline として出した版だけ。 -/
theorem confirmed_was_reported :
    reachable.all (fun s => match s.confirmed with | none => true | some v => s.seen.contains v) = true := by
  native_decide

/-- P1': confirmed と違う版の票は、ack されるまで毎回の（読めた）collect に変化として出る。 -/
theorem unconfirmed_change_reported :
    reachable.all (fun s => !s.based || s.confirmed == some s.ver || (collect s true).2.changed) = true := by
  native_decide

/-- P1'': ack されなかった回の後でも、次の collect に同じ変化が retry として出る。 -/
theorem unacked_change_retried :
    reachable.all (fun s =>
      let (t, o) := collect s true
      !o.changed || (collect t true).2.changed && (collect t true).2.retry) = true := by
  native_decide

/-- P2（重複なし）: 読めた collect の直後に ack し、変更が無ければ次の collect に出ない。 -/
theorem acked_not_repeated :
    reachable.all (fun s => !(collect ((ack (collect s true).1 false).1) true).2.changed) = true := by
  native_decide

/-- P3: 古い run の ack と、pending の無い ack は状態を変えない。 -/
theorem stale_ack_noop : reachable.all (fun s => (step s .ackStale).1 == s) = true := by native_decide
theorem ack_without_pending_refused :
    reachable.all (fun s => s.pending.isSome || ((ack s false) == (s, false) && (ack s true) == (s, false))) = true := by
  native_decide

/-- keep した票は確認されず、次の collect に出る（変化していれば）。keep は streak を増やさない。 -/
theorem keep_carries :
    reachable.all (fun s =>
      let (t, o) := collect s true
      !o.changed || ((collect (ack t true).1 true).2.changed && (ack t true).1.streak == 0)) = true := by
  native_decide

/-- 読めない票は確認されず、ack しても streak が増える。 -/
theorem unreadable_not_confirmed :
    reachable.all (fun s =>
      let t := (collect s false).1
      (ack t false).1.confirmed == s.confirmed && (ack t false).1.streak == t.streak + 1) = true := by
  native_decide

def main : IO Unit := do
  for es in seqs depth do
    let mut s := init
    let mut outs : List String := []
    for e in es do
      let (t, o) := step s e
      s := t
      outs := outs ++ [o]
    IO.println s!"{String.intercalate " " (es.map Ev.name)}|{String.intercalate ";" outs}"
