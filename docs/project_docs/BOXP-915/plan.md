# BOXP-915: 現用 VRChat アバターの Windows 向けビルドをログイン手前まで検証する

正本: vault `Projects/vrchat-avatar-on-lolice/plan.md` 段階 3、仕様 `Projects/vrchat-avatar-on-lolice/avatar-build-spec.md`。

## 対象

- `Assets/Scenes/SampleScene.unity` 内で名前が完全一致する `一箱-春浦-2024-05-30-001-PS-FTTemplate(VRChat)` 1 体
  （PrefabInstance の名前上書き、シーン側 blueprintId `avtr_6b1ce8f3…`。BOXP-914 で照合）。
- 代表 prefab 6 件・似た名前の別候補には置き換えない。名前が 1 件でなければ・blueprintId 接頭辞が違えばビルドしない。

## やること

1. `ops/avatar-build.sh` と `ops/BoxpAvatarBuild.cs` を追加し、`ops/avatar-build-id` で 1 回だけ動かす（既存の project-import と同じ型）。
2. 画面付き Editor でシーンを開き、SDK パネルを開いて公開 API `TryGetBuilder` → `Build(GameObject)`（ビルドだけ）を呼ぶ。
3. 結果（対象の照合、成果物の内部パス・サイズ・所要時間、logged-in、失敗時のエラー）を summary に書き、
   次の Pod 起動時に init `cli-build` が termination message に出す。

## しないこと

VRChat ログイン（代理を含む）、`BuildAndUpload`・アップロード・著作権同意、SDK の改変、シーンの保存（変わったら開始前のコピーから戻す）、
staging 原本の変更、成果物・購入素材の PVC 外への送信。SDK がログインを要求したら `login required` を書いて止まり、
Owner が noVNC で行う操作を示す。このとき Editor は閉じず（Editor 側は `login-required:` 行を書いて hold・終了をしない、
スクリプト側は `gui_wait_state` が `login-hold` を返したら Editor を閉じずに待ちを終える）、SDK パネルを開いたまま
Owner がログインする直前の状態を残す（codex review P1 への対応）。

## 確認

- `tests/vrchat-unity/avatar-build-test.sh`（仕様の例を期待値に、実装前に失敗を確認）
- `tests/vrchat-unity/cli-build-term-log-test.sh` に avatar-build の要約表示を追加（main で FAIL、本変更で PASS）
- Lean / TLA+: 使わない（id ごと 1 回きりの直線手順と、結果ファイルの行の入出力判定。並行実行・再試行なし）
