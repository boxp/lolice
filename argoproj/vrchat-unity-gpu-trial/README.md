# vrchat-unity-gpu-trial（BOXP-920 TD-09、一時）

本番の vrchat-unity（golyat-4、Xvfb＋llvmpipe）では Unity の UI Toolkit（VRChat SDK パネル・上部ツールバー）が描けない。
実 GPU で描けば直るかを、既存の Unity に触れずに golyat-3 の内蔵 GPU（Alder Lake-N、HWE 6.8 の i915）で確かめる隔離環境。
仕様は Obsidian `Projects/vrchat-avatar-on-lolice/gpu-trial-spec.md`。承認は BOXP-920 CD-08・CD-09。

- 段階1（この PR）: `job-gpu-probe.yaml` が 1 回だけ、特権なしのコンテナから render ノード・Vulkan の物理デバイスと Xvfb への画面出し・EGL の GL_RENDERER を調べ、結果を終了メッセージに書く（Unity は起動しない）。
  読み方: `kubectl get pod -n vrchat-unity-gpu-trial -l app=gpu-probe -o jsonpath='{.items[0].status.containerStatuses[0].state.terminated.message}'`
- GPU は `intel-device-plugins/intel-gpu-plugin-golyat-3-trial`（golyat-3 だけ）が `gpu.intel.com/i915` として登録する。共有の `lolice.io/gpu-worker` ラベルは使わない。
- 試験: `bash argoproj/vrchat-unity-gpu-trial/probe-test.sh`
- 読み終えたら Job を次の PR で外す。段階2（Unity の隔離起動）は段階1 の結果で決める（仕様 §3）。本人のログイン・Build・アップロードの代行はしない。
