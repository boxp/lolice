#!/usr/bin/env bash
# BOXP-864: 削除チェックの許可の入力（仕様 1 章 allow・規則 10 / E26）。
# PR head にあって main にないコミット（BASE..HEAD）のメッセージを全部出す。prune_guard.bb の --allow-file に渡し、
# argocd-prune-allow: 行だけが許可として読まれる。許可は head に結び付くので、PR 本文の編集や実行の並走で
# 古い許可に基づく成功が同じ head に残ることはない（許可を変えるには新しいコミット＝新しい head が要る）。
# 使い方: commit-allow.sh BASE_SHA HEAD_SHA  （git の作業木の中で実行）
set -euo pipefail
base="$1"; head="$2"
git rev-parse --verify --quiet "$base^{commit}" >/dev/null
git rev-parse --verify --quiet "$head^{commit}" >/dev/null
git log --format=%B "$base..$head"
