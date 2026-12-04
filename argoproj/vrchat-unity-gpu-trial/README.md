# vrchat-unity-gpu-trial（BOXP-920 TD-09、一時）

本番の vrchat-unity（golyat-4、Xvfb＋llvmpipe）では Unity の UI Toolkit（VRChat SDK パネル・上部ツールバー）が描けない。
実 GPU で描けば直るかを、既存の Unity に触れずに golyat-3 の内蔵 GPU（Alder Lake-N、HWE 6.8 の i915）で確かめる隔離環境。
仕様は Obsidian `Projects/vrchat-avatar-on-lolice/gpu-trial-spec.md`。承認は BOXP-920 CD-08・CD-09。

- 段階1（済み、Job は外した）: `job-gpu-probe.yaml`（`probe.py`） が 1 回だけ、特権なしのコンテナから render ノード・Vulkan の物理デバイスと Xvfb への画面出し・EGL の GL_RENDERER を調べ、結果を終了メッセージに書く（Unity は起動しない）。
  読み方: `kubectl get pod -n vrchat-unity-gpu-trial -l app=gpu-probe -o jsonpath='{.items[0].status.containerStatuses[0].state.terminated.message}'`
- GPU は `intel-device-plugins/intel-gpu-plugin-golyat-3-trial`（golyat-3 だけ）が `gpu.intel.com/i915` として登録する。共有の `lolice.io/gpu-worker` ラベルは使わない。
- 段階1 の結果: `result: gpu-ok`（EGL・Vulkan とも Intel ADL-N）、ただし `vk-xlib-present: no`（Xvfb へ Vulkan で出せない）→段階2b。
- 段階2b（済み、Job は外した。結果 `vgl-ok`、Mesa Intel ADL-N・4.6 Core）: `job-vgl-probe.yaml`（`vgl_probe.py`、検証用イメージ `vrchat-unity-gpu-trial`）が Xvfb 上の `glxinfo -B` を素のままと `vglrun -d <同じ GPU の /dev/dri/cardN、無ければ egl>` 付きで比べ（VirtualGL は `-d` を primary ノードと照合するため render ノードは渡さない）、VirtualGL 経由の OpenGL が llvmpipe でなく Intel で描くかを終了メッセージに書く（仕様 §5.2）。
  読み方: `kubectl get pod -n vrchat-unity-gpu-trial -l app=vgl-probe -o jsonpath='{.items[0].status.containerStatuses[0].state.terminated.message}'`
- 試験: `bash argoproj/vrchat-unity-gpu-trial/probe-test.sh`、`bash argoproj/vrchat-unity-gpu-trial/vgl-probe-test.sh`
- 読み終えたら Job を次の PR で外す。段階2（Unity の隔離起動）は段階1 の結果で決める（仕様 §3）。本人のログイン・Build・アップロードの代行はしない。
- 段階3（BOXP-920 CD-10、仕様 §6）: 本人限定の一時入口 `https://vrchat-unity-gpu-trial.b0xp.io/vnc.html?autoconnect=1&resize=remote`（arch `terraform/cloudflare/b0xp.io/vrchat-unity/gpu-trial.tf`、GitHub ログイン＋本人の email のみ）から、golyat-3 の隔離 Unity（`deployment.yaml`）を開く。Hub は VirtualGL 経由で起動し、Hub から開く Editor が実 GPU で描く。
  - init `trial-init` が公開サンプル（VRChat 公式 VPM の SDK 3 つ、sdk-probe と同じ sha256）だけの試験プロジェクト `/work/TrialProject` を 1 回だけ作る。読み方: `kubectl get pod -n vrchat-unity-gpu-trial -l app=unity-editor -o jsonpath='{.items[0].status.initContainerStatuses[0].state.terminated.message}'`
  - 本人の手順: Hub にサインイン（Personal ライセンスを 1 つ一時使用）→ Projects → Add → Add project from disk で `/work/TrialProject` → 開いて上部ツールバーと VRChat SDK → Show Control Panel のパネルが描けるかを見る（VRChat にはログインしない）→ 試験後に Hub の Preferences → Licenses から Return license・Sign out。
  - 試験: `bash argoproj/vrchat-unity-gpu-trial/trial-init-test.sh`
  - 試験後はこの名前空間・`intel-gpu-plugin-golyat-3-trial`・入口（`gpu-trial.tf`）を外す。代理ログイン・Build・アップロード・現用環境への適用はしない。
