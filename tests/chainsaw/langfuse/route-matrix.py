"""Synthetic TCP probes in isolated-routes.sh only. No cluster or Calico installation."""
import errno
import json
import os
from pathlib import Path
import socket
import subprocess

if not __debug__ or os.getppid() != 1 or os.readlink("/proc/self/ns/net") == os.environ["OUTER_NET"]:
    raise SystemExit("requires isolated-routes.sh")
assert {name for _, name in socket.if_nameindex()} <= {"lo", "tunl0"}
policies = json.loads(Path("policies.json").read_text())
roles = ["capture", "manager", "restore", "transfer", "store"]
addresses = {"boxp-1285-" + role: f"127.0.0.{i + 2}" for i, role in enumerate(roles)}
addresses["langfuse-minio"] = "127.0.0.7"
capture, manager, restore, transfer, store, minio = addresses.values()
other = "127.0.0.8"
api = {("10.96.0.1", 443)} | {(f"192.168.10.{i}", 6443) for i in (102, 103, 104)}
google = {("142.250.1.1", 443), ("142.250.1.2", 443)}
expected = {
    capture: {(minio, 9000), (manager, 8443)} | api,
    manager: {(restore, 8445), (transfer, 8444)},
    restore: set(),
    transfer: {(store, 8446)},
    store: api | google,
    other: set(),
}
targets = set.union(*expected.values()) | {(capture, 8443), (other, 443), (other, 53),
                                          ("142.250.1.3", 443), (minio, 9001)}
targets |= {(ip, port + 1) for ip, port in targets}


def probe(allowed):
    count = 0
    for src in expected:
        for dst in sorted(targets):
            with socket.socket() as client:
                client.settimeout(1)
                client.bind((src, 0))
                code = client.connect_ex(dst)
                if dst in allowed[src]:
                    assert code == 0, (src, dst, code)
                    listeners[dst].accept()[0].close()
                    count += 1
                else:
                    assert code == errno.ECONNREFUSED, (src, dst, code)
    print("connected", count, "refused", len(expected) * len(targets) - count)


def nft(commands):
    subprocess.run(["nft", "-f", "-"], input=commands, text=True, check=True)


listeners = {}
for target in targets:
    listener = socket.socket()
    listener.bind(target)
    listener.listen()
    listeners[target] = listener
probe(dict.fromkeys(expected, targets))


# Model the two directions independently for initial IPv4 TCP SYNs only.
# The namespace and label assignments are fixed by the static routes test.
def endpoint(peer):
    return addresses[peer["selector"].split("'")[1]]


def rules(policies):
    commands = ["add table inet rehearsal"]
    for priority, direction in enumerate(("egress", "ingress")):
        prefix = f"add rule inet rehearsal {direction} tcp flags & (syn | ack) == syn"
        commands.append(f"add chain inet rehearsal {direction} {{ type filter hook output priority {priority}; }}")
        for policy in policies:
            subject = addresses[policy["metadata"]["name"]]
            rules = policy["spec"][direction]
            assert rules[-1] == {"action": "Deny"}
            for rule in rules[:-1]:
                assert rule["action"] == "Allow" and rule["protocol"] == "TCP"
                dst = rule["destination"]
                ports = dst["ports"]
                assert len(ports) == 1
                if direction == "egress":
                    src = subject
                    nets = dst["nets"] if "nets" in dst else [endpoint(dst)]
                else:
                    src = endpoint(rule["source"])
                    nets = [subject]
                for net in nets:
                    commands.append(f"{prefix} ip saddr {src} ip daddr {net} tcp dport {ports[0]} accept")
            side = "saddr" if direction == "egress" else "daddr"
            commands.append(f"{prefix} ip {side} {subject} reject with tcp reset")
    # The unlabelled peer probes ingress only. Give it no path to unrelated destinations.
    commands.append(f"add rule inet rehearsal egress tcp flags & (syn | ack) == syn ip saddr {other} "
                    "ip daddr != { 127.0.0.2, 127.0.0.3, 127.0.0.4, 127.0.0.5, 127.0.0.6 } reject with tcp reset")
    return "\n".join(commands) + "\n"


nft(rules(policies))
probe(expected)
# Replace the full table atomically. No extra blanket reject may mask a missing policy.
closed = json.loads(Path("withdrawal.json").read_text())
nft("delete table inet rehearsal\n" + rules(closed))
probe(dict.fromkeys(expected, set()))
for listener in listeners.values():
    listener.close()
nft("delete table inet rehearsal\n")
assert not subprocess.check_output(["nft", "list", "ruleset"]).strip()
