# BOXP-800: 障害記録を対応票へ自動で引き継ぐ

現行仕様: Obsidian vault `Projects/lolice-incident-recovery/spec.md` 11 章（この plan は票ごとの記録で、現行仕様ではない）。
運用手順: vault `Incidents/Runbooks/incident-auto-filing-and-followup.md`。

## 何が足りなかったか

BOXP-785 は「起票・合流・催促の通知」までを自動にした。記録を Task Board の対応票と担当に結び付ける仕組みが無く、
催促は人への通知だけだったので、INC-6 は対応（BOXP-799）が進んでいても Reported に残った。

## 変えること

| 対象 | 変更 |
|---|---|
| `scripts/incident/incident.bb` | `handoff` を追加。未完了の incident/v1 記録ごとに、印 `incident-response-of:: INC-N` のある票を探す → 無ければ記録と相互リンクの未完了の票を拾う → 無ければ Ready に起票（担当は明示が無ければ既定の claude-opus。後続票も同じ。既存の票の担当は変えない）。記録に `response_ticket` と初動を書く。対応票が完了しても記録が未完了なら後続票（1 記録 3 枚まで、超えたら stalled）。main を関数にし、テストから読めるようにした |
| `scripts/incident/incident_watch.bb` | `INCIDENT_HANDOFF_ENABLED=true` のとき、測定のたびに `handoff` を起動する（終わるのを待たず、重ねず、180 秒で止める。起票が要る回は 20 秒待って止めてから起票） |
| `argoproj/codex-workspace/deployment.yaml` | incident-watch に巡回の env、ai-ops-metrics に状態ファイルの場所 |
| `argoproj/codex-workspace/ai-ops-metrics/server.py` | `lolice_incident_handoff_*`（数だけ） |
| `argoproj/prometheus-operator/lolice-incident-rules.yaml` | `LoliceIncidentHandoffFailing`（巡回の失敗・停止・stalled が 10 分） |
| `tests/incident/lean/Handoff.lean` | 巡回のモデルと 11 の定理、照合用の 1 手の表の出力 |
| `tests/incident/incident-handoff-test.bb` | 表の全件（到達できる 204 状態 × 通常・票の直後に停止・起票の途中で停止）と仕様 11.3 の例 |

巡回がしないこと: `cause`・`recover`・`confirm`・`postmortem`・`action`・`close`、票のレーン移動・担当変更、本番への操作、LLM の起動。
新しい承認が要る操作は、対応票の担当が blocked で人に戻す（既存の Task Board の仕組み）。

## 確かめ方（三つを分ける）

- 仕様: vault の 11 章（規則・状態図・例の表）。
- モデル: `lean tests/incident/lean/Handoff.lean`（Lean 4.35.0。`native_decide` による到達できる状態の全数確認）。
- 実装との照合: モデルが出した 612 手を一時 vault に組み立てて実装に流す。一致を確かめたのはこの 1 手の全件だけ。
- モデルに入れていないもの: 完了した票を人が開き直す、人が印を書く・消す、相互リンクの票が後から現れる、
  二つの vault の同期、本当に同時に動く process（ロックで直列にしている前提）、Task Board CLI の失敗（直接テスト 1 件）。
- 収集側の指標とアラートの式は、仕様 11.4 から書いた直接テスト（Lean は適用しない: 入力→出力の関数）。

## 配備と配備後の確認

1. PR の gate 通過後に merge → Argo 同期（codex-workspace の Pod 再作成を伴う。hermes-agent は ConfigMap の写しだけ変わる）。
2. `handoff.json` の heartbeat が進み、`lolice_incident_handoff_*` が出ること。
3. INC-6: 票が増えず、BOXP-799 に印、INC-6 に `response_ticket: BOXP-799`・初動が入ること（BOXP-799 のレーン・担当は変わらない）。
4. 訓練: 合成事例を `open --synthetic` → `handoff --synthetic --only SYN-N --assignee boxp --lane Backlog` で起票・再実行で増えない・
   票の直後停止からの回復・Blocked で待つ・Ready で再開・Done で後続票、を本番の vault と本物の Task Board CLI で通し、
   記録を confirm → postmortem → action → close まで進めて対象外になることを確かめる。訓練の票は Done にして残す。
5. vault の仕様 11 章と運用手順の「未反映」を「反映済み」に直す。

## 止め方

`INCIDENT_HANDOFF_ENABLED` を `"false"` にする（起票・催促は別に動く）。

## 追補: 読めない票を黙って飛ばさない（レビュー P2、仕様 11.2 の 10）

`task-tickets` は読めない票を黙って除いていたので、保持票が読めないだけで「保持票が無い」と見なして 2 枚目を起票し、巡回も成功と報告した。
票を 1 枚でも読めなければその回の記録を `error` にし、起票・拾う・カードの戻し・記録の書き換えをしない（`LoliceIncidentHandoffFailing` の対象）。
Lean は適用しない（入力→出力の規則で、順序の規則ではない）。直接テスト `unreadable-ticket-stops-the-pass` は修正前に 10 件失敗。
