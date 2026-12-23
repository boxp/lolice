日本語でレビューしてください

- ADR の形式と検査は `docs/adr/README.md` に従い、ADR や `.regomark/` を変更したら `.regomark/check.sh` を実行してください。
- push の前に commit して `scripts/prepush-check` を実行し、最後に出る要約を PR の本文に貼ってください（BOXP-1379 の試行）。0 だけが合格です（1 は不合格、2 は前提の誤り、3 は判定できない検査あり）。検査を弱めて通さず、合格しても CI を待ってください。
