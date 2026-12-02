# BOXP-903: Blocked を本人だけが解除できる票に限る — flag on

1. runner 第1〜6段（boxp/arch #15979/#15984/#15987/#15989/#15990/#15991）は既定 off で配備済み。
2. Hermes が `<票>-<run>-waiting` を本人通知しない受け口（lolice#1608）を先に merge・配備し、PVC 上の route を読み戻す。
3. その後に本 PR で `CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY=on` にする（merge 順序: #1608 → 本PR）。
4. 配備後、runner・Board・監視通知で本人不要の待ちが Blocked にならず Waiting/担当 Ready に分類されることを確認。切戻しは off に戻すだけ。
