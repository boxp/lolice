"""BOXP-857 rule 6: every container in the Hermes Pod must exit promptly on SIGTERM.

ai-ops-metrics runs `python /app/server.py` as PID1, where an uncaught SIGTERM is ignored, so the
old Pod used to linger until the 600s grace period SIGKILLed it on every deploy (spec
Projects/BOXP-857/spec.md, rule 6). PID1 semantics are reproduced by starting the server with
SIGTERM inherited as SIG_IGN: only an explicit handler in server.py makes it exit.
"""
from pathlib import Path
import os
import signal
import socket
import subprocess
import sys
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
SERVER = ROOT / 'argoproj/hermes-agent/ai-ops-metrics/server.py'
EXIT_WITHIN_S = 5


def free_port():
    with socket.socket() as s:
        s.bind(('127.0.0.1', 0))
        return s.getsockname()[1]


class AiOpsMetricsSigtermTest(unittest.TestCase):
    def test_exits_on_sigterm_even_when_ignored_by_default(self):
        port = free_port()
        env = dict(os.environ, PORT=str(port), AI_OPS_METRICS_FILE='/nonexistent/metrics.prom')
        proc = subprocess.Popen(
            [sys.executable, str(SERVER)], env=env,
            preexec_fn=lambda: signal.signal(signal.SIGTERM, signal.SIG_IGN),
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            deadline = time.monotonic() + 10
            while True:
                try:
                    socket.create_connection(('127.0.0.1', port), timeout=0.5).close()
                    break
                except OSError:
                    self.assertIsNone(proc.poll(), 'server exited before listening')
                    self.assertLess(time.monotonic(), deadline, 'server did not start listening')
                    time.sleep(0.1)
            proc.send_signal(signal.SIGTERM)
            try:
                proc.wait(timeout=EXIT_WITHIN_S)
            except subprocess.TimeoutExpired:
                self.fail(f'server.py ignored SIGTERM for {EXIT_WITHIN_S}s (PID1 would hold the Pod until SIGKILL)')
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait()


if __name__ == '__main__':
    unittest.main()
