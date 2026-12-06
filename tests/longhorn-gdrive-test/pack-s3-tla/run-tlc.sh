#!/usr/bin/env bash
# Run TLC on PackS3 (BOXP-1091). Needs Java 11+ and tla2tools.jar (TLA2TOOLS_JAR).
# Model checking is manual (not CI): see README.md for the last result.
set -euo pipefail
cd "$(dirname "$0")"
jar="${TLA2TOOLS_JAR:?set TLA2TOOLS_JAR to tla2tools.jar}"
cfg="${1:-PackS3.cfg}"
exec java -XX:+UseParallelGC -cp "$jar" tlc2.TLC -workers "${TLC_WORKERS:-4}" -deadlock -config "$cfg" PackS3.tla
