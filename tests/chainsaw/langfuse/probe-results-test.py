"""Synthetic logs only. No network access."""
from pathlib import Path
import subprocess
import sys

script = Path(__file__).with_name("probe-results.py")
# Columns are manager, transfer, restore, store. Skip the diagonal.
matrix = {"capture": "+---", "manager": "x++-", "transfer": "-x-+",
          "restore": "--x-", "store": "---x"}
peers = ["manager", "transfer", "restore", "store"]
lines = [f"probe {slot} {role} {peer} {'connected' if mark == '+' else 'timeout'} {slot}"
         for slot in range(1, 43) for role, row in matrix.items()
         for peer, mark in zip(peers, row) if mark != "x"]


def check(records, code):
    result = subprocess.run([sys.executable, script], input="\n".join(records), text=True)
    if result.returncode != code:
        sys.exit("unexpected verdict")


check(lines, 0)
check(lines[1:], 1)
check(lines + ["probe 0 store manager connected 0"], 1)
check(lines + lines, 1)
check([line.replace("timeout", "error") for line in lines], 1)
check([line.replace("connected", "timeout") for line in lines], 1)
check([line.replace("timeout", "connected") if line.startswith("probe 1 ") else line
       for line in lines], 1)
