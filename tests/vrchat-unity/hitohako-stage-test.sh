#!/bin/bash
# 一回限りの台本（argoproj/vrchat-unity/hitohako/HitohakoStage.cs）の、更新と読むだけの段の試験（BOXP-1519）。hitohako-line-test.sh の例と並びの全部を、台本の本物の入口から流す。
# run.sh は、計画はいつも全部、着は残りだけを渡す。続きの回（1体目だけ済んだ後など）と、成否が分からない体だけを読む回も通る。流し方は hitohako-line-test.sh と同じ（本番と同じイメージの中）。hitohako/ と一緒に外す
STAGE_SRC="${STAGE_SRC:-$(cd "$(dirname "$0")/../../argoproj/vrchat-unity/hitohako" && pwd)/HitohakoStage.cs}" exec bash "$(dirname "$0")/hitohako-line-test.sh" "$@"
