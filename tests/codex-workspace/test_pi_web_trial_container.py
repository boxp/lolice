"""BOXP-1254: the Pi Web trial starts by itself after the codex-workspace Pod is re-created.

Expected results come from the spec (vault: Projects/pi-web-agent-trial/spec.md, section
「起動・停止と Pod 再作成後の自動起動」), not from the implementation:
- a dedicated container runs the launcher's supervisor, separate from the shared agent containers;
- it gets no secrets and no extra privileges (same user and limits as the other sidecars);
- it never takes the Pod out of its Services (no readinessProbe) and its loop never exits on its own;
- the Service / NetworkPolicy of port 4319 are unchanged by the move.
The wrapper loop is also run with a stand-in launcher to check that it waits when the launcher is
missing and stops its child on SIGTERM.
"""
from pathlib import Path
import os
import signal
import subprocess
import tempfile
import time
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
DEPLOYMENT = ROOT / 'argoproj/codex-workspace/deployment.yaml'
SERVICE = ROOT / 'argoproj/codex-workspace/service-pi-web-trial.yaml'
LAUNCHER = '/home/boxp/.local/share/pi-web-trial/bin/pi-web-trial'
AGENT_CONTAINERS = ('workspace', 'codex-cron-scheduler', 'task-board-runner')


def pod_spec():
    return yaml.safe_load(DEPLOYMENT.read_text())['spec']['template']['spec']


def container(name):
    return next(c for c in pod_spec()['containers'] if c['name'] == name)


class PiWebTrialContainer(unittest.TestCase):
    def test_dedicated_container_runs_the_supervisor(self):
        c = container('pi-web-trial')
        self.assertTrue(c['image'].startswith('ghcr.io/boxp/arch/codex-workspace'))
        self.assertEqual(c['command'][:2], ['/usr/bin/tini', '--'])
        script = c['command'][-1]
        self.assertIn(LAUNCHER, script)
        self.assertIn('supervise', script)
        self.assertNotIn(c['name'], AGENT_CONTAINERS)

    def test_no_secrets_and_no_extra_privileges(self):
        c = container('pi-web-trial')
        self.assertNotIn('envFrom', c)
        for e in c.get('env', []):
            self.assertNotIn('valueFrom', e, e['name'])
            self.assertNotRegex(e['name'], r'(TOKEN|KEY|SECRET|PASSWORD)')
        self.assertEqual([m['name'] for m in c['volumeMounts']], ['home'])
        sc = c['securityContext']
        self.assertTrue(sc['runAsNonRoot'])
        self.assertEqual((sc['runAsUser'], sc['runAsGroup']), (1000, 1000))
        self.assertFalse(sc['allowPrivilegeEscalation'])
        self.assertEqual(sc['capabilities']['drop'], ['ALL'])
        self.assertIn('limits', c['resources'])
        self.assertNotIn('ports', c)  # 4319 stays a numeric targetPort, no new exposure

    def test_never_takes_the_pod_out_of_services(self):
        c = container('pi-web-trial')
        self.assertNotIn('readinessProbe', c)
        self.assertNotIn('startupProbe', c)

    def test_service_unchanged(self):
        svc = yaml.safe_load(SERVICE.read_text())
        self.assertEqual(svc['spec']['type'], 'ClusterIP')
        self.assertEqual(svc['spec']['ports'], [{'name': 'pi-web-trial', 'port': 4319, 'targetPort': 4319}])


class WrapperLoop(unittest.TestCase):
    """Runs the container's bash loop with LAUNCHER replaced by a temporary stand-in."""

    def run_loop(self, launcher):
        script = container('pi-web-trial')['command'][-1].replace(LAUNCHER, str(launcher))
        script = script.replace('sleep 30', 'sleep 1')
        return subprocess.Popen(['bash', '-c', script], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True)

    def test_missing_launcher_waits_and_sigterm_exits_zero(self):
        with tempfile.TemporaryDirectory() as d:
            p = self.run_loop(Path(d) / 'missing')
            time.sleep(1.5)
            self.assertIsNone(p.poll())
            p.send_signal(signal.SIGTERM)
            out, _ = p.communicate(timeout=10)
            self.assertEqual(p.returncode, 0)
            self.assertIn('is not installed; waiting', out)

    def test_sigterm_stops_the_supervisor(self):
        with tempfile.TemporaryDirectory() as d:
            launcher = Path(d) / 'pi-web-trial'
            marker = Path(d) / 'terminated'
            launcher.write_text(
                '#!/bin/bash\n'
                'case "$1" in\n'
                '  supervise)\n'
                f'    trap "touch {marker}; exit 0" TERM\n'
                '    while :; do sleep 0.1; done ;;\n'
                'esac\n')
            os.chmod(launcher, 0o755)
            p = self.run_loop(launcher)
            time.sleep(1)
            self.assertIsNone(p.poll())
            p.send_signal(signal.SIGTERM)
            p.communicate(timeout=10)
            self.assertEqual(p.returncode, 0)
            self.assertTrue(marker.exists())


if __name__ == '__main__':
    unittest.main()
