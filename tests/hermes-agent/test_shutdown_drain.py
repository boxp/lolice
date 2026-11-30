"""BOXP-857: a deploy must let an in-flight Hermes cron job finish instead of SIGKILLing it.

Expected values come from the spec (vault Projects/BOXP-857/spec.md), not from the manifest:
- longest completed cron run in Nov 2026 was 370s (Morning Report); 18:00 evening summary <= 176s.
- Hermes v0.23.4 stop path: watchdog leash = restart_drain_timeout + 60s; cron wait =
  min(cron_drain_timeout, leash - 10s cleanup reserve); after stop() the shutdown tail waits up
  to 65s for the cron ticker thread and 35s for housekeeping.
"""
from pathlib import Path
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]

LONGEST_CRON_RUN_S = 370
WATCHDOG_GRACE_S = 60
CLEANUP_RESERVE_S = 10
CRON_TICKER_EXIT_WAIT_S = 65
HOUSEKEEPING_EXIT_WAIT_S = 35


class ShutdownDrainTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        docs = yaml.safe_load((ROOT / 'argoproj/hermes-agent/deployment.yaml').read_text())
        cls.pod = docs['spec']['template']['spec']
        cls.strategy = docs['spec']['strategy']
        gateway = [c for c in cls.pod['containers'] if c['name'] == 'hermes-agent']
        assert len(gateway) == 1
        cls.env = {e['name']: e.get('value') for e in gateway[0].get('env', [])}

    def seconds(self, name):
        self.assertIn(name, self.env, f'{name} must be set on the hermes-agent container')
        return float(self.env[name])

    def test_cron_wait_covers_longest_run(self):
        cron_drain = self.seconds('HERMES_CRON_DRAIN_TIMEOUT')
        restart_drain = self.seconds('HERMES_RESTART_DRAIN_TIMEOUT')
        effective = min(cron_drain, restart_drain + WATCHDOG_GRACE_S - CLEANUP_RESERVE_S)
        self.assertGreaterEqual(effective, LONGEST_CRON_RUN_S + 30)

    def test_spec_values(self):
        self.assertEqual(self.seconds('HERMES_CRON_DRAIN_TIMEOUT'), 420)
        self.assertEqual(self.seconds('HERMES_RESTART_DRAIN_TIMEOUT'), 370)
        self.assertEqual(self.pod.get('terminationGracePeriodSeconds'), 600)

    def test_pod_grace_outlasts_gateway_stop(self):
        leash = self.seconds('HERMES_RESTART_DRAIN_TIMEOUT') + WATCHDOG_GRACE_S
        worst_stop = leash + CRON_TICKER_EXIT_WAIT_S + HOUSEKEEPING_EXIT_WAIT_S
        grace = self.pod.get('terminationGracePeriodSeconds', 30)
        self.assertGreater(grace, worst_stop)
        # Bounded: a deploy is never held indefinitely (spec rule 3).
        self.assertLessEqual(grace, 600)

    def test_single_writer_strategy_unchanged(self):
        # The PVC is RWO: the old Pod must be gone before the new one starts (spec scope).
        self.assertEqual(self.strategy['type'], 'Recreate')


if __name__ == '__main__':
    unittest.main()
