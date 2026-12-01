#!/bin/bash
# 本体コンテナ `unity` の supervisord [program:ops]（イメージの vrchat-unity-ops）が Pod の起動ごとに 1 回呼ぶ。
# 決まった操作を順に 1 回ずつ試す。各操作は自分の id ファイルが none なら何もしないで終わる。
#   1. owner-build.sh（BOXP-865 TD-08）: Owner の空プロジェクトの Windows 向けビルド
#   2. sdk-probe.sh（BOXP-884）: 公開サンプルだけで VRChat SDK の前提をログイン無しで確かめる
OPS_DIR="${VRCHAT_UNITY_OPS_DIR:-/etc/vrchat-unity/ops}"
/bin/bash "$OPS_DIR/owner-build.sh"
/bin/bash "$OPS_DIR/sdk-probe.sh"
exit 0
