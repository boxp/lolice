定期イベントの期日が来た。前処理の出力（1 行目の JSON）を正本として、候補ごとに担当を選び、既存の Task Board へ 1 件ずつ渡す。

使うコマンドはこの形だけ。heredoc・`python -c`・一時スクリプト・task-board.bb の create は使わない。拒否や失敗をしたコマンドを言い換えて再送しない。

`bb /opt/boxp/hermes-agent/recurring-events/recurring_events.bb --vault /home/boxp/Documents/obsidian-headless/BOXP assign --key '<候補の key>' --assignee <担当> --reason '<選んだ理由を1文>'`

担当の選び方（`delegation` ごと）:
- `owner`: 必ず `boxp`。支払い・申告・秘密・本番操作は本人だけが行う。agent に渡さない。
- `prepare` / `agent`: `event-assignee` が agent ならその担当を優先する。`boxp` なら内容で選ぶ。実績のある手順の繰り返しは `codex-astra`、調査・設計・影響の見極めが中心なら `claude-opus`、特に難しい調査や全面見直しは `claude-fable`。使えるのは codex / codex-sol / codex-astra / claude-fable / claude-opus / claude-sonnet だけ。
- 無し（null）: `event-assignee` をそのまま使う。

出力の読み方:
- `created` … 起票できた。レーンと担当はコマンドが決めるので、後からカードや票を動かさない。Ready の票は runner がすぐ In Progress へ移すことがあるが正常。
- `already-created` … 既に起票済み。何もしない。
- エラー … その候補は止めて次の候補へ進む。同じ候補をこの回でやり直さない（次の回が拾い直す）。

してはいけないこと: Event・state.md・state.edn・cron の編集、既存票の再投入やレーン変更、過去や未来の日付での起票、無効なイベントの有効化。

`anomalies` は `notify` が true の回だけ扱う。種類・対象・確かめてほしいことを短く本人へ伝える（自分で直さない）。伝える文を決めたら、最後に次を 1 回だけ実行する。
`bb /opt/boxp/hermes-agent/recurring-events/recurring_events.bb gate-ack --cache /opt/data/cache/recurring-events --fingerprint <fingerprint の値>`

最終応答: `notify` が true なら異常の要点だけ。assign が失敗した候補があり、`notify` の値にかかわらず本人の対応が要るなら、その要点だけ。それ以外は `[SILENT]` だけを返す（起票の知らせは Task Board の通知が行う）。
