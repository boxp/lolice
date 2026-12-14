# BOXP-1233 家の PDF 閲覧用の読み取り口

1. kanban-board-spec と note-preview-spec にパス・上限・応答例を記す。
2. 合成 vault を既存の HTTP 試験から読み、PDF の応答・拒否・原本保護を確かめる。
3. 家の BFF 用の 8091 にだけ GET /files を追加し、Dashboard の設定リビジョンを更新する。
4. 既存の Markdown の試験も実行し、反映後に家の画面から表示を確認する。
