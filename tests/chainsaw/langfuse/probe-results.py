"""Inspect the complete, unprefixed logs of all five probe Pods on stdin."""
import sys
from collections import defaultdict

roles = ("capture", "manager", "transfer", "restore", "store")
allowed = {("capture", "manager"), ("manager", "transfer"),
           ("manager", "restore"), ("transfer", "store")}
expected = {(a, b): "connected" if (a, b) in allowed else "timeout"
            for a in roles for b in roles[1:] if a != b}
slots = defaultdict(dict)
for line in sys.stdin:
    tag, start, source, target, result, end = line.split()
    edge = source, target
    slot = int(start)
    if tag != "probe" or edge not in expected or edge in slots[slot]:
        sys.exit("unexpected or duplicate observation")
    if result not in {"connected", "timeout", "error"}:
        sys.exit("unknown result")
    if result == "connected" and edge not in allowed:
        sys.exit(f"unexpected connection {source} -> {target}")
    slots[slot][edge] = result if start == end else "late"

for edge in expected:
    seen = sorted(s for s in slots if edge in slots[s])
    if len(seen) != 42 or seen[-1] - seen[0] != 41:
        sys.exit("incomplete observation window")
good = {s for s in slots if slots[s] == expected}
if not any({s+1, s+2} <= good for s in good):
    sys.exit("no three consecutive complete matches")
print(f"matching slots={len(good)}, each 4 connected / 12 timeout")
