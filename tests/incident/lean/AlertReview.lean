/-
BOXP-1161: 日次のアラート確認のモデル（仕様: Obsidian Projects/lolice-incident-recovery/spec.md 12 章）。
扱うのは 2 つだけ: key ごとの判定表（12.3）と、通知を「新規・悪化だけ」にする基準の規則（12.4）。

  lean tests/incident/lean/AlertReview.lean            # 定理の確認
  lean --run tests/incident/lean/AlertReview.lean      # 照合用の表（tests/incident/alert-review-steps.txt）を出す

モデルに入れていないもの: 回の切り方（10 分）と「覆う」の時刻計算、Prometheus の応答、Alertmanager の集約と再送、
二つの vault の同期、本当に同時に動く process。key は 2 つ、段階は 0（項目なし）〜2 だけ。
-/

/-! ## 判定表（12.3） -/

structure In where
  outage : Bool      -- 機能停止の key（auto_incident）
  ongoing : Bool     -- 発生中
  uncovered : Bool   -- どの記録も覆っていない回がある
  dailyFiled : Bool  -- 未解消の記録が日次確認の起票で、detected が範囲の中
  recurred : Bool    -- 未解消の記録の復旧操作より後に始まった回がある
  persistent : Bool  -- 発生中の回が 24 時間以上
  repeating : Bool   -- 範囲内に 3 回以上
  deriving DecidableEq, Repr

inductive Kind | repeating | persistent | recurred | newIncident
  deriving DecidableEq, Repr

/-- auto-open を呼ぶか。 -/
def file (i : In) : Bool := i.outage && (i.ongoing || i.uncovered)

/-- 項目の種類（無ければ none）。機能停止の key は記録の状態から、それ以外は続き方から決める。 -/
def kind (i : In) : Option Kind :=
  if i.outage then
    if i.dailyFiled then some .newIncident else if i.recurred then some .recurred else none
  else if i.persistent then some .persistent
  else if i.repeating then some .repeating
  else none

def bools : List Bool := [false, true]

def allIn : List In :=
  bools.flatMap fun o => bools.flatMap fun on => bools.flatMap fun u => bools.flatMap fun d =>
  bools.flatMap fun r => bools.flatMap fun p => bools.map fun q => ⟨o, on, u, d, r, p, q⟩

/-- 機能停止でない key では起票しない（警告は起票しない）。 -/
theorem no_file_for_non_outage : allIn.all (fun i => i.outage || !file i) = true := by decide

/-- 全部の回が覆われていて発生中でなければ起票しない。 -/
theorem no_file_when_covered : allIn.all (fun i => i.ongoing || i.uncovered || !file i) = true := by decide

/-- 機能停止の key が発生中か、覆われていない回があれば、必ず起票（または合流）を試みる。 -/
theorem file_when_needed : allIn.all (fun i => !(i.outage && (i.ongoing || i.uncovered)) || file i) = true := by decide

/-- 機能停止でない key に new_incident・recurred は付かず、機能停止の key に persistent・repeating は付かない。 -/
theorem kinds_by_class : allIn.all (fun i =>
    match kind i with
    | some .newIncident | some .recurred => i.outage
    | some .persistent | some .repeating => !i.outage
    | none => true) = true := by decide

/-- 続いても繰り返してもおらず、記録の状態にも当たらなければ項目は無い（平常）。 -/
theorem quiet_when_nothing : allIn.all (fun i =>
    i.dailyFiled || i.recurred || i.persistent || i.repeating || (kind i).isNone) = true := by decide

/-! ## 基準と通知（12.4）。段階 0 = その key の項目が無い。 -/

structure Base where
  k0 : Nat
  k1 : Nat
  deriving DecidableEq, Repr

inductive Op
  | ok (i0 i1 : Nat)   -- 成功した確認と、そのときの項目の段階
  | fail               -- 失敗した確認
  deriving DecidableEq, Repr

/-- 通知する = 項目があり、基準に無いか段階が上がった。 -/
def notify (b i : Nat) : Bool := i != 0 && (b == 0 || i > b)

def step (b : Base) : Op → Base × (Bool × Bool)
  | .ok i0 i1 => (⟨i0, i1⟩, (notify b.k0 i0, notify b.k1 i1))
  | .fail => (b, (false, false))

def levels : List Nat := [0, 1, 2]
def allBase : List Base := levels.flatMap fun a => levels.map fun b => ⟨a, b⟩
def allOk : List (Nat × Nat) := levels.flatMap fun a => levels.map fun b => (a, b)
def allOp : List Op := allOk.map (fun (a, b) => Op.ok a b) ++ [Op.fail]

/-- 項目が無い回は通知 0。 -/
theorem quiet_day : allBase.all (fun b => (step b (.ok 0 0)).2 == (false, false)) = true := by decide

/-- 通知するのは「項目があり、基準に無いか段階が上がった」ときで、そのときは必ず通知する。 -/
theorem only_new_or_worse : allBase.all (fun b => allOk.all (fun (i0, i1) =>
    (step b (.ok i0 i1)).2 == (decide (i0 > b.k0), decide (i1 > b.k1)))) = true := by decide

/-- 同じ項目で 2 回続けて成功すると、2 回目は通知 0。 -/
theorem no_repeat : allBase.all (fun b => allOk.all (fun (i0, i1) =>
    (step (step b (.ok i0 i1)).1 (.ok i0 i1)).2 == (false, false))) = true := by decide

/-- 失敗した回は基準を変えず、通知も出さない。 -/
theorem fail_keeps : allBase.all (fun b => step b .fail == (b, (false, false))) = true := by decide

/-- 失敗をはさんでも、次の成功の結果（基準と通知）は変わらない（失敗で通知を落とさない）。 -/
theorem fail_then_ok : allBase.all (fun b => allOp.all (fun op =>
    step (step b .fail).1 op == step b op)) = true := by decide

/-- 消えた key は基準から外れ、また出たら新規として通知する。 -/
theorem gone_then_new : allBase.all (fun b => levels.all (fun i =>
    i == 0 || (step (step b (.ok 0 0)).1 (.ok i 0)).2.1)) = true := by decide

/-! ## 照合用の表 -/

def bit (b : Bool) : String := if b then "1" else "0"

def kindName : Option Kind → String
  | some .repeating => "repeating"
  | some .persistent => "persistent"
  | some .recurred => "recurred"
  | some .newIncident => "new_incident"
  | none => "-"

def main : IO Unit := do
  for i in allIn do
    IO.println s!"decide|o={bit i.outage};on={bit i.ongoing};unc={bit i.uncovered};df={bit i.dailyFiled};rec={bit i.recurred};per={bit i.persistent};rep={bit i.repeating}|file={bit (file i)};kind={kindName (kind i)}"
  for b in allBase do
    for op in allOp do
      let (b', (n0, n1)) := step b op
      let o := match op with
        | .ok i0 i1 => s!"ok={i0},{i1}"
        | .fail => "fail"
      IO.println s!"step|b={b.k0},{b.k1}|{o}|b={b'.k0},{b'.k1};n={bit n0},{bit n1}"
