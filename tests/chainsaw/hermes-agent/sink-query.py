"""OTLP sink の受信記録 (/tmp/requests.jsonl) を判定する。kubectl exec -i ... python - <mode> [args]。

判定結果は exit code で返す (0: 成立 / 非 0: 不成立)。
"""
import json
import os
import sys

REQUESTS = "/tmp/requests.jsonl"


def rows():
    with open(REQUESTS) as requests:
        return [json.loads(line) for line in requests]


def no_requests():
    assert not os.path.exists(REQUESTS) or os.path.getsize(REQUESTS) == 0


def authenticated_marker_received(authorization):
    if not os.path.exists(REQUESTS):
        sys.exit(1)
    sys.exit(not any(r["authorization"] == authorization and "cleanbodymarker" in r["body"] for r in rows()))


{
    "no-requests": no_requests,
    "authenticated-marker": authenticated_marker_received,
}[sys.argv[1]](*sys.argv[2:])
