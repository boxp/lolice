#!/bin/bash
# 本体コンテナ `unity` の supervisord [program:ops]（イメージの vrchat-unity-ops）が Pod の起動ごとに 1 回呼ぶ。
# 決まった操作を順に 1 回ずつ試す。各操作は自分の id ファイルが none なら何もしないで終わる。
#   1. owner-build.sh（BOXP-865 TD-08）: Owner の空プロジェクトの Windows 向けビルド
#   2. sdk-probe.sh（BOXP-884）: 公開サンプルだけで VRChat SDK の前提をログイン無しで確かめる
#   3. intake.sh（BOXP-884）: staging のプロジェクトをクラスタ内で受け取り、照合してから /work/projects に置く
#   4. project-import.sh（BOXP-884 TD-05）: 搬入済みの実プロジェクトの初回取り込み・コンパイル・代表 prefab・SDK パネル
#   5. avatar-build.sh（BOXP-915 段階 3）: SampleScene 内の現用アバター 1 体だけを未ログインで Build（アップロードなし）
#   6. upload-prep.sh（BOXP-920 段階 4 の準備）: 同じ 1 体を照合しランクを記録、SDK パネルを開いた Editor を Owner のために残す
#      （ログイン・Build・アップロード・同意はしない。結果がある id は次の起動時に事後確認だけ）
OPS_DIR="${VRCHAT_UNITY_OPS_DIR:-/etc/vrchat-unity/ops}"
/bin/bash "$OPS_DIR/owner-build.sh"
/bin/bash "$OPS_DIR/sdk-probe.sh"
/bin/bash "$OPS_DIR/intake.sh"
/bin/bash "$OPS_DIR/project-import.sh"
/bin/bash "$OPS_DIR/avatar-build.sh"
/bin/bash "$OPS_DIR/upload-prep.sh"
exit 0
