---------------------------- MODULE YieldWatch ----------------------------
(* BOXP-1078 方式 B1（spec §3-6b）: 本体・Kubernetes API・見張り役 yield-watch・ストリーム・日次 Job の並行。
   確かめること: 本体の削除開始の後、API が黙る（応答しない）・戻る、ストリームの切断、見張り役が ok だけ返して
   黙る（hung）・届かない、のどの順序でも Job は必ず止まる（活性）。
   見張り役は期限付き List を繰り返し、最後の成功 List から FRESH_MS 以内（fresh）のときだけ ok / heartbeat を送る
   （鮮度の決まり。lolice#1762 e82c524 の codex review P0: 無通信の Watch で古い一覧のまま heartbeat を送り続けた）。
   省くもの: 実時間（秒はステップに抽象化。fresh が切れるのは「API が黙っている間いつか」）、restic の中身
   （Stop は TERM→上限で KILL を 1 手で表す）、2 副本の個別状態（「繋がる／繋がらない」の 2 値）、Pod 判定の詳細
   （判定関数は直接テスト）、コンテナ起動前（イメージ取得中）の区間（常駐 DaemonSet とアラートで扱い、モデル外）。
   ResetOnOk / NoStale / HbWithoutFresh は実装から決まりを 1 つ外した版で、性質が破れることを確かめるためのもの。 *)
EXTENDS Naturals

CONSTANTS Retries, MaxBreaks, ResetOnOk, NoStale, HbWithoutFresh

VARIABLES body,     \* "running" | "terminating"（本体の削除開始は戻らない）
          api,      \* API が List に答えるか（黙る＝切断通知なしの無応答も含む）
          view,     \* 見張り役が持つ本体の状態（最後に成功した List の中身）
          fresh,    \* 最後の成功 List が FRESH_MS 以内か
          hung,     \* 見張り役が黙った（ok の後に何も送らない）。一度黙ったら戻らない
          reach,    \* Job から見張り役に繋がるか
          stream,   \* "up" | "down"
          msg,      \* Job がまだ読んでいない行: "none" | "ok" | "hb" | "yield"
          fails,    \* ok/heartbeat を受けられなかった・行が止まった接続の連続数
          job,      \* "backup" | "stopping" | "stopped"
          breaks    \* 環境が起こした切断・到達性の変化の回数（有限にするため）

vars == <<body, api, view, fresh, hung, reach, stream, msg, fails, job, breaks>>

TypeOK ==
  /\ body \in {"running", "terminating"} /\ api \in BOOLEAN /\ view \in {"running", "terminating"}
  /\ fresh \in BOOLEAN /\ hung \in BOOLEAN /\ reach \in BOOLEAN
  /\ stream \in {"up", "down"} /\ msg \in {"none", "ok", "hb", "yield"}
  /\ fails \in 0..Retries /\ job \in {"backup", "stopping", "stopped"} /\ breaks \in 0..MaxBreaks

Init ==
  /\ body = "running" /\ api = TRUE /\ view = "running" /\ fresh = TRUE /\ hung = FALSE /\ reach = TRUE
  /\ stream = "up" /\ msg = "ok" /\ fails = 0 /\ job = "backup" /\ breaks = 0

(* ---------------- 環境 *)
Terminate == body = "running" /\ body' = "terminating" /\ UNCHANGED <<api, view, fresh, hung, reach, stream, msg, fails, job, breaks>>
\* API が黙る／戻る（無通信の Watch・止まった接続・403 をまとめて「List が成功しない」で表す）
FlipApi == breaks < MaxBreaks /\ api' = ~api /\ breaks' = breaks + 1
           /\ UNCHANGED <<body, view, fresh, hung, reach, stream, msg, fails, job>>
StreamBreak == stream = "up" /\ breaks < MaxBreaks /\ stream' = "down" /\ msg' = "none" /\ breaks' = breaks + 1
               /\ UNCHANGED <<body, api, view, fresh, hung, reach, fails, job>>
FlipReach == breaks < MaxBreaks /\ reach' = ~reach /\ breaks' = breaks + 1
             /\ UNCHANGED <<body, api, view, fresh, hung, stream, msg, fails, job>>
Hang == ~hung /\ hung' = TRUE /\ UNCHANGED <<body, api, view, fresh, reach, stream, msg, fails, job, breaks>>
\* 時間が過ぎて最後の成功 List が FRESH_MS より古くなる（成功が続いていれば Poll がすぐ戻す）
Age == fresh /\ fresh' = FALSE /\ UNCHANGED <<body, api, view, hung, reach, stream, msg, fails, job, breaks>>

(* ---------------- 見張り役 *)
\* 期限付き List: API が答えれば一覧を最新にして鮮度を戻す。黙っていれば（期限切れ）何も変えない。
Poll == ~hung /\ api /\ (view /= body \/ ~fresh) /\ view' = body /\ fresh' = TRUE
        /\ UNCHANGED <<body, api, hung, reach, stream, msg, fails, job, breaks>>
\* 鮮度があれば判定を送る（削除開始なら yield、続行なら heartbeat）。鮮度がなければ何も送らず、
\* UNSYNCED_MS の後 yield:watcher_unsynced（ここでは「鮮度がない間いつでも」で表す）。
\* HbWithoutFresh: 鮮度を見ずに手元の一覧で送る（e82c524 の Watch 版の誤り）。
Send == ~hung /\ stream = "up" /\ msg = "none"
        /\ msg' = (IF HbWithoutFresh
                     THEN (IF view = "terminating" THEN "yield" ELSE "hb")
                     ELSE (IF ~fresh \/ view = "terminating" THEN "yield" ELSE "hb"))
        /\ UNCHANGED <<body, api, view, fresh, hung, reach, stream, fails, job, breaks>>

(* ---------------- 日次 Job の見張り（drive-backup.sh yw_loop） *)
ReadYield == job = "backup" /\ msg = "yield" /\ job' = "stopping" /\ msg' = "none" /\ stream' = "down"
             /\ UNCHANGED <<body, api, view, fresh, hung, reach, fails, breaks>>
ReadOk == msg = "ok" /\ msg' = "none" /\ fails' = (IF ResetOnOk THEN 0 ELSE fails)
          /\ UNCHANGED <<body, api, view, fresh, hung, reach, stream, job, breaks>>
ReadHb == msg = "hb" /\ msg' = "none" /\ fails' = 0
          /\ UNCHANGED <<body, api, view, fresh, hung, reach, stream, job, breaks>>
\* 行が YIELD_STALE_SECS 来ない: 見張り役が黙っているとき（鮮度がない間の無送信は Send の yield が先に来る）
Stale == ~NoStale /\ job = "backup" /\ stream = "up" /\ msg = "none" /\ hung
         /\ stream' = "down"
         /\ fails' = (IF fails + 1 >= Retries THEN Retries ELSE fails + 1)
         /\ job' = (IF fails + 1 >= Retries THEN "stopping" ELSE job)
         /\ UNCHANGED <<body, api, view, fresh, hung, reach, msg, breaks>>
\* 張り直し: 繋がれば最初の行 ok（黙った見張り役も ok までは返す）、繋がらなければ失敗を数える
Reconnect == job = "backup" /\ stream = "down"
             /\ (IF reach
                  THEN /\ stream' = "up" /\ msg' = "ok" /\ UNCHANGED <<fails, job>>
                  ELSE /\ fails' = (IF fails + 1 >= Retries THEN Retries ELSE fails + 1)
                       /\ job' = (IF fails + 1 >= Retries THEN "stopping" ELSE job)
                       /\ UNCHANGED <<stream, msg>>)
             /\ UNCHANGED <<body, api, view, fresh, hung, reach, breaks>>
\* TERM → YIELD_GRACE_SECS で KILL（必ず終わる）
Stop == job = "stopping" /\ job' = "stopped" /\ UNCHANGED <<body, api, view, fresh, hung, reach, stream, msg, fails, breaks>>

Next == Terminate \/ FlipApi \/ StreamBreak \/ FlipReach \/ Hang \/ Age
        \/ Poll \/ Send
        \/ ReadYield \/ ReadOk \/ ReadHb \/ Stale \/ Reconnect \/ Stop

\* 時間は進む: API が黙っている間、鮮度はいつか切れる（Age の弱公平は ~api のときだけ）。
Fairness == WF_vars(Poll) /\ WF_vars(Send) /\ WF_vars(Age /\ ~api)
            /\ WF_vars(ReadYield) /\ WF_vars(ReadOk) /\ WF_vars(ReadHb)
            /\ WF_vars(Stale) /\ WF_vars(Reconnect) /\ WF_vars(Stop)

Spec == Init /\ [][Next]_vars /\ Fairness

(* 活性: 本体の削除開始の後、Job は必ず止まる *)
StopsAfterTerminate == (body = "terminating") ~> (job = "stopped")
(* 安全: 見張り不能を数え切ったまま送信を続けない *)
NoBlindHold == (fails >= Retries) => (job /= "backup")
=============================================================================
