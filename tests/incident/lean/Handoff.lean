/-
BOXP-800: 障害記録を対応票へ引き継ぐ巡回のモデル（仕様: Obsidian Projects/lolice-incident-recovery/spec.md 11 章）。
記録 1 件と、その対応票（最初からある相互リンクの票 1 枚 + 巡回が起票する票）だけを扱う。

  lean tests/incident/lean/Handoff.lean            # 定理の確認
  lean --run tests/incident/lean/Handoff.lean      # 照合用の 1 手の表（tests/incident/handoff-steps.txt）を出す

モデルに入れていないもの: 完了した票を人が開き直す、人が印を書く・消す、相互リンクの票が後から現れる、
二つの vault の同期、本当に同時に動く process、Task Board CLI の失敗（起票の途中で止められる場合だけは入れた）、
カードの無い票の status を人が手で書き換える、票のファイルが書きかけで壊れる。
-/

inductive Lane | live | blocked | done
  deriving DecidableEq, Repr

/-- 最初からある票（番号は起票する票より小さい）。marked = 印がある。 -/
structure Pre where
  lane : Lane
  marked : Bool
  deriving DecidableEq, Repr

structure St where
  closed : Bool          -- 記録が完了している（closed）
  pre : Option Pre       -- 記録と相互リンクしている既存の票
  made : List Lane       -- 巡回が起票した票（全部印つき、番号順）
  link : Option Nat      -- response_ticket（0 = pre、k+1 = made の k 番目）
  acked : Bool           -- 初動の記録がある
  nocard : Bool          -- made の最後の票に Task Board のカードが無い（起票の途中で止められた）
  deriving DecidableEq, Repr

def maxTickets : Nat := 3

/-- 印のある票を番号順に (slot, lane) で並べる。 -/
def marked (s : St) : List (Nat × Lane) :=
  (match s.pre with
   | some p => if p.marked then [(0, p.lane)] else []
   | none => []) ++ (s.made.zipIdx.map fun (l, i) => (i + 1, l))

def holder (s : St) : Option Nat :=
  ((marked s).find? fun (_, l) => l != Lane.done).map (·.1)

def openMarked (s : St) : Nat := ((marked s).filter fun (_, l) => l != Lane.done).length

/-- 巡回のうち票に書く部分（仕様 11.2 の 2・3・9）。保持票があれば票は作らず、カードが欠けていれば戻すだけ。 -/
def ticketPart (s : St) : St :=
  if s.closed then s else
  match holder s with
  | some _ => { s with nocard := false }
  | none =>
    if (marked s).length ≥ maxTickets then s else
    match s.pre with
    | some p => if !p.marked && p.lane != Lane.done then { s with pre := some { p with marked := true } }
                else { s with made := s.made ++ [Lane.live] }
    | none => { s with made := s.made ++ [Lane.live] }

/-- 巡回のうち記録に書く部分（仕様 11.2 の 4）。 -/
def recordPart (s : St) : St :=
  if s.closed then s else
  match holder s with
  | some h => { s with link := some h, acked := true }
  | none => s

def pass (s : St) : St := recordPart (ticketPart s)
/-- 票を書いた直後に止まった巡回（仕様 11.2 の 5）。 -/
def passCrash (s : St) : St := ticketPart s
/-- 起票の途中（票のファイルを書いた後、カードを書く前）で止められた巡回（仕様 11.2 の 9）。起票しない回は passCrash と同じ。 -/
def passCardCrash (s : St) : St :=
  let t := ticketPart s
  if t.made.length > s.made.length then { t with nocard := true } else t

inductive Ev
  | pass | crash | cardCrash
  | done (i : Nat) | block (i : Nat) | resume (i : Nat)   -- 票 i（0 = pre）の状態が変わる
  | close | reopen                                         -- 担当が close／完了後の action add
  deriving DecidableEq, Repr

/-- カードの無い票はレーンを動かせない（レーンは Board のカードで決まる。runner も拾わない）。 -/
def setLane (s : St) (i : Nat) (f : Lane → Lane) : St :=
  if s.nocard && i == s.made.length then s else
  match i with
  | 0 => { s with pre := s.pre.map fun p => { p with lane := f p.lane } }
  | k + 1 => { s with made := s.made.zipIdx.map fun (l, j) => if j == k then f l else l }

def step (s : St) : Ev → St
  | .pass => pass s
  | .crash => passCrash s
  | .cardCrash => passCardCrash s
  | .done i => setLane s i fun l => match l with | .done => .done | _ => .done
  | .block i => setLane s i fun l => match l with | .live => .blocked | x => x
  | .resume i => setLane s i fun l => match l with | .blocked => .live | x => x
  | .close => { s with closed := true }
  | .reopen => { s with closed := false }

def allEvents : List Ev :=
  [.pass, .crash, .cardCrash, .close, .reopen] ++ (List.range 4).flatMap fun i => [.done i, .block i, .resume i]

def inits : List St :=
  [none, some ⟨.live, false⟩, some ⟨.blocked, false⟩, some ⟨.done, false⟩].map
    fun p => { closed := false, pre := p, made := [], link := none, acked := false, nocard := false }

/-- 到達できる状態を幅優先で集める。 -/
def grow (seen : List St) : List St :=
  (seen.flatMap fun s => allEvents.map (step s)).foldl (fun acc s => if acc.contains s then acc else acc ++ [s]) seen

def reach : Nat → List St → List St
  | 0, seen => seen
  | n + 1, seen => let next := grow seen; if next.length == seen.length then seen else reach n next

def reachable : List St := reach 64 inits

/-- 到達できる状態の集まりは、どの操作でも閉じている（= ここに無い状態には行かない）。 -/
theorem reachable_closed : reachable.all (fun s => allEvents.all fun e => reachable.contains (step s e)) = true := by
  native_decide

/-- (a) 完了でない印つきの票は高々 1 枚（重複起票・二重実行をしない）。 -/
theorem at_most_one_open : reachable.all (fun s => openMarked s ≤ 1) = true := by native_decide

/-- (b) 印つきの票は上限以下。 -/
theorem bounded : reachable.all (fun s => (marked s).length ≤ maxTickets) = true := by native_decide

/-- (c) 巡回の後: 記録が未完了なら「保持票があり、記録がそれを指し、初動済み」か「上限に達して全部完了（stalled）」。 -/
theorem pass_establishes_holder :
    reachable.all (fun s =>
      let t := pass s
      t.closed || (match holder t with
                   | some h => t.link == some h && t.acked
                   | none => (marked t).length == maxTickets)) = true := by native_decide

/-- (d) 巡回を 2 回続けても 1 回と同じ。 -/
theorem pass_idempotent : reachable.all (fun s => pass (pass s) == pass s) = true := by native_decide

/-- (e) 保持票があるとき（進行中でも人待ちでも）巡回は票を変えない。 -/
theorem holder_blocks_ticket_writes :
    reachable.all (fun s => (holder s).isNone || ((pass s).pre == s.pre && (pass s).made == s.made)) = true := by
  native_decide

/-- (f) 巡回は完了済みの記録に何もしない。記録を完了にもしない。 -/
theorem pass_respects_closed :
    reachable.all (fun s => (pass s).closed == s.closed && (!s.closed || pass s == s)) = true := by native_decide

/-- (g) 票を書いた直後に止まっても、次の巡回は止まらなかった巡回と同じ結果になる。 -/
theorem crash_then_pass : reachable.all (fun s => pass (passCrash s) == pass s) = true := by native_decide

/-- (h) カードの無い票は、あれば完了でない印つきの票（保持票）で、起票した最後の票。 -/
theorem nocard_is_holder :
    reachable.all (fun s => !s.nocard || (holder s == some s.made.length && s.made.length > 0)) = true := by native_decide

/-- (i) 記録が未完了なら、巡回の後にカードの無い票は残らない（runner が拾える）。 -/
theorem pass_restores_card : reachable.all (fun s => s.closed || !(pass s).nocard) = true := by native_decide

/-- (j) 起票の途中で止められても、次の巡回は止められなかった巡回と同じ結果になる（票は増えない）。 -/
theorem card_crash_then_pass : reachable.all (fun s => pass (passCardCrash s) == pass s) = true := by native_decide

-- ---- 照合用の表 ----

def laneStr : Lane → String | .live => "L" | .blocked => "B" | .done => "D"

def enc (s : St) : String :=
  s!"c={if s.closed then 1 else 0};pre={match s.pre with | none => "-" | some p => laneStr p.lane ++ (if p.marked then "1" else "0")};" ++
  s!"made={String.join (s.made.map laneStr)};link={match s.link with | none => "-" | some n => toString n};ack={if s.acked then 1 else 0};nocard={if s.nocard then 1 else 0}"

def main : IO Unit := do
  for s in reachable do
    IO.println s!"{enc s}|pass|{enc (pass s)}"
    IO.println s!"{enc s}|crash|{enc (passCrash s)}"
    IO.println s!"{enc s}|cardcrash|{enc (passCardCrash s)}"
