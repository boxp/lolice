/-
BOXP-1368: 動画 1 件（UUID 1 つ）の受付のモデル。
仕様: Obsidian Projects/grok-video-storage/spec.md 2 章 規則 1・5・6 と 5 章。

  lean tests/grok-video-storage/lean/OneShot.lean         # 定理の確認
  lean --run tests/grok-video-storage/lean/OneShot.lean   # 照合用の表（tests/grok-video-storage/steps.txt）

モデルに入れていないもの: 時刻と署名の計算（putBad にまとめた）、容量と同時受信の上限、別の UUID、
本当の同時実行（実装は使用済みの印の排他作成 1 回で決める。receiver.test.mjs の同時 PUT で見る）、
使用済みの印を書いた直後の電源断。
-/

/-- putA / putB: 正しい署名で中身 A / B を全部送る。putCut: 正しい署名だが途中で切れる。
    putBad: 署名が不正。extGet: 外部から署名付き GET。restart: プロセスの再起動。 -/
inductive Ev | putA | putB | putCut | putBad | extGet | restart
  deriving DecidableEq, Repr

inductive Body | A | B
  deriving DecidableEq, Repr

inductive St | fresh | stored (b : Body) | failed
  deriving DecidableEq, Repr

/-- 応答。cut は相手が切断したので応答なし。 -/
inductive Out | ok | conflict | forbidden | notAllowed | cut | none
  deriving DecidableEq, Repr

def step : St → Ev → St × Out
  | .fresh, .putA => (.stored .A, .ok)
  | .fresh, .putB => (.stored .B, .ok)
  | .fresh, .putCut => (.failed, .cut)
  | s, .putA => (s, .conflict)
  | s, .putB => (s, .conflict)
  | s, .putCut => (s, .conflict)
  | s, .putBad => (s, .forbidden)
  | s, .extGet => (s, .notAllowed)
  | s, .restart => (s, .none)

def run : St → List Ev → St × List Out
  | s, [] => (s, [])
  | s, e :: es => let (t, o) := step s e; let (u, os) := run t es; (u, o :: os)

def accepted (os : List Out) : Nat := os.countP (· == .ok)

theorem accepted_cons (o : Out) (os : List Out) :
    accepted (o :: os) = accepted os + if o = .ok then 1 else 0 := by
  cases o <;> simp [accepted]

/-- 一度使った UUID は、以後のどの列でも状態が変わらず、受理もない（列の長さに制限なし）。 -/
theorem used_is_final (s : St) (h : s ≠ .fresh) (es : List Ev) :
    (run s es).1 = s ∧ accepted (run s es).2 = 0 := by
  induction es with
  | nil => exact ⟨rfl, rfl⟩
  | cons e es ih =>
    cases s <;> cases e <;> simp_all [run, step, accepted_cons]

/-- 受理はどの列でも最大 1 回。 -/
theorem at_most_once (es : List Ev) : accepted (run .fresh es).2 ≤ 1 := by
  induction es with
  | nil => exact Nat.zero_le 1
  | cons e es ih =>
    have a := (used_is_final (.stored .A) (by simp) es).2
    have b := (used_is_final (.stored .B) (by simp) es).2
    have f := (used_is_final .failed (by simp) es).2
    cases e <;> simp_all [run, step, accepted_cons]

/-- 不正な署名と外部からの GET は状態を変えず、受理もされない。 -/
theorem refused_is_noop (s : St) :
    step s .putBad = (s, .forbidden) ∧ step s .extGet = (s, .notAllowed) := by
  cases s <;> simp [step]

def Ev.name : Ev → String
  | .putA => "putA" | .putB => "putB" | .putCut => "putCut"
  | .putBad => "putBad" | .extGet => "extGet" | .restart => "restart"

def Out.name : Out → String
  | .ok => "200" | .conflict => "409" | .forbidden => "403"
  | .notAllowed => "405" | .cut => "cut" | .none => "-"

def St.name : St → String
  | .fresh => "absent" | .stored .A => "A" | .stored .B => "B" | .failed => "absent"

def seqs : Nat → List (List Ev)
  | 0 => [[]]
  | n + 1 => (seqs n).flatMap fun es =>
      [Ev.putA, .putB, .putCut, .putBad, .extGet, .restart].map (es ++ [·])

/-- 1 行 = 深さ 3 の操作列 | 応答 | 最後に内部から見える中身。 -/
def main : IO Unit := do
  for es in seqs 3 do
    let (s, os) := run .fresh es
    IO.println s!"{" ".intercalate (es.map Ev.name)}|{" ".intercalate (os.map Out.name)}|{s.name}"
