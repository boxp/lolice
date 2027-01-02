"""BOXP-1547: ordinary updates wait for a break in the running work (the rollout gate).

Expected results come from the vault spec Projects/codex-workspace-restart/spec.md
(rules R7, R11, R12, R14 and R16), not from the manifests:
  R7   waves: prepull namespace -3, prepull -2, gate -1, everything else after it.
  R11  nobody renews the gate for 5 minutes, or 5 hours passed: it opens by itself.
  R12  a newer image: the gate gives up and Argo CD starts again with the latest revision.
  R14  (its side of the contract) `open` ends the gate at once.
  R16  the gate Pod does nothing: no permission, token or network, not a Service target.
The gate script is run for real with short times. The decision when to open is the
runner's (boxp/arch tests/codex-workspace/task-board-rollout-gate-test.bb).
"""
from pathlib import Path
import os
import shutil
import signal
import subprocess
import tempfile
import time
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
APP = ROOT / 'argoproj/codex-workspace'
NAME = 'codex-workspace-rollout-gate'
NS = 'codex-workspace'
WAVE = 'argocd.argoproj.io/sync-wave'
HOOK = 'argocd.argoproj.io/hook'
POLICY = 'argocd.argoproj.io/hook-delete-policy'
SUPERSEDED = 42


def render():
    out = subprocess.run([shutil.which('kustomize') or 'kustomize', 'build', str(APP)], check=True,
                         capture_output=True, text=True).stdout
    return [d for d in yaml.safe_load_all(out) if d]


def wave(doc):
    return int((doc['metadata'].get('annotations') or {}).get(WAVE, '0'))


class Rendered(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.docs = render()

    def one(self, kind, name):
        found = [d for d in self.docs if d['kind'] == kind and d['metadata']['name'] == name]
        self.assertEqual(len(found), 1, (kind, name))
        return found[0]

    def job(self):
        return self.one('Job', NAME)

    def pod(self):
        return self.job()['spec']['template']['spec']

    def gate(self):
        self.assertEqual([c['name'] for c in self.pod()['containers']], ['gate'])
        self.assertNotIn('initContainers', self.pod())
        return self.pod()['containers'][0]


class OrderTest(Rendered):
    def test_r7_the_gate_is_a_sync_hook_recreated_in_every_sync(self):
        job = self.job()
        self.assertEqual(job['metadata']['namespace'], NS)
        self.assertEqual(job['metadata']['annotations'][HOOK], 'Sync')
        policies = set(job['metadata']['annotations'][POLICY].split(','))
        # HookFailed: a gate that gave up for a newer image leaves no failed Job behind.
        self.assertEqual(policies, {'BeforeHookCreation', 'HookFailed'})

    def test_r7_waves(self):
        self.assertEqual(wave(self.one('Namespace', 'codex-workspace-prepull')), -3)
        self.assertEqual(wave(self.one('DaemonSet', 'codex-workspace-image-prepull')), -2)
        self.assertEqual(wave(self.job()), -1)

    def test_r7_everything_else_comes_after_the_gate(self):
        before = {(d['kind'], d['metadata']['name']) for d in self.docs if wave(d) <= -1}
        self.assertEqual(before, {('Namespace', 'codex-workspace-prepull'),
                                  ('DaemonSet', 'codex-workspace-image-prepull'),
                                  ('NetworkPolicy', NAME), ('Job', NAME)})

    def test_the_gate_uses_the_image_that_was_just_prepulled(self):
        # The runner reads it to tell one update from the next (R12); it is on every node already.
        prepulled = self.one('DaemonSet', 'codex-workspace-image-prepull')['spec']['template']['spec']['containers'][0]
        self.assertEqual(self.gate()['image'], prepulled['image'])
        self.assertEqual(self.gate()['image'], 'ghcr.io/boxp/arch/codex-workspace:latest')  # the image updater rewrites this string
        self.assertEqual(self.gate()['imagePullPolicy'], 'IfNotPresent')

    def test_r12_a_retry_takes_the_latest_revision(self):
        policy = yaml.safe_load((APP / 'application.yaml').read_text())['spec']['syncPolicy']
        self.assertEqual(policy['automated'], {'prune': True, 'selfHeal': True})
        # Without `limit` Argo CD reads 0 and does not retry at all.
        self.assertEqual(policy['retry'], {'limit': 5, 'refresh': True})

    def test_r12_the_application_crd_keeps_every_retry_field(self):
        # A CRD older than Argo CD dropped `retry.refresh`: the difference never went away and
        # argocd-apps synced again every two seconds (2026-12-31).
        policy = yaml.safe_load((APP / 'application.yaml').read_text())['spec']['syncPolicy']
        crd = yaml.safe_load((APP.parent / 'argocd/vendor/argo-cd/manifests/crds/application-crd.yaml').read_text())
        version, = crd['spec']['versions']
        known = version['schema']['openAPIV3Schema']['properties']['spec']['properties']['syncPolicy']['properties']['retry']['properties']
        self.assertLessEqual(set(policy.get('retry', {})), set(known))
        self.assertEqual(known['refresh']['type'], 'boolean')


class HarmlessTest(Rendered):
    def test_r16_no_permission_token_or_service(self):
        labels = self.job()['spec']['template']['metadata']['labels']
        self.assertEqual(labels, {'app': NAME})
        pod = self.pod()
        self.assertIs(pod['automountServiceAccountToken'], False)
        self.assertNotIn('serviceAccountName', pod)
        for key in ('hostNetwork', 'hostPID', 'hostIPC'):
            self.assertFalse(pod.get(key, False), key)
        self.assertEqual([v.get('emptyDir') is not None for v in pod['volumes']], [True])
        gate = self.gate()
        self.assertNotIn('ports', gate)
        self.assertEqual({e['name'] for e in gate['env']},
                         {'GATE_DIR', 'GATE_LEASE_SECONDS', 'GATE_MAX_SECONDS', 'GATE_POLL_SECONDS'})
        for rb in (d for d in self.docs if d['kind'] in ('RoleBinding', 'ClusterRoleBinding')):
            self.assertNotIn(NAME, [s['name'] for s in rb.get('subjects', [])])

    def test_r16_satisfies_the_restricted_profile(self):
        pod, sc = self.pod(), self.gate()['securityContext']
        self.assertEqual(pod['securityContext']['seccompProfile'], {'type': 'RuntimeDefault'})
        self.assertNotEqual(pod['securityContext']['runAsUser'], 0)
        self.assertIs(sc['runAsNonRoot'], True)
        self.assertIs(sc['allowPrivilegeEscalation'], False)
        self.assertIs(sc['readOnlyRootFilesystem'], True)
        self.assertEqual(sc['capabilities'], {'drop': ['ALL']})

    def test_r16_no_network(self):
        # Without its own policy this Pod would have more network than the workspace,
        # and the runner can exec into it.
        policy = self.one('NetworkPolicy', NAME)
        self.assertEqual(policy['apiVersion'], 'networking.k8s.io/v1')
        self.assertEqual(policy['spec'], {'podSelector': {'matchLabels': {'app': NAME}},
                                          'policyTypes': ['Ingress', 'Egress']})
        self.assertLess(wave(policy), wave(self.job()))

    def test_placement_never_blocks_the_gate(self):
        pod = self.pod()
        self.assertEqual(pod['nodeSelector'], {'kubernetes.io/arch': 'amd64'})  # where the image was prepulled
        for rule in pod.get('affinity', {}).values():
            self.assertNotIn('requiredDuringSchedulingIgnoredDuringExecution', rule)


class LimitsTest(Rendered):
    def test_r11_limits(self):
        env = {e['name']: e['value'] for e in self.gate()['env']}
        self.assertEqual(int(env['GATE_LEASE_SECONDS']), 5 * 60)
        self.assertEqual(int(env['GATE_MAX_SECONDS']), 5 * 3600)
        self.assertEqual(self.job()['spec']['activeDeadlineSeconds'], 6 * 3600)

    def test_only_the_superseded_exit_ends_the_job_at_once(self):
        spec = self.job()['spec']
        self.assertEqual(self.pod()['restartPolicy'], 'Never')
        self.assertGreater(spec['backoffLimit'], 0)  # a lost Pod gets a new gate, not a failed sync
        self.assertEqual(spec['podFailurePolicy']['rules'], [
            {'action': 'FailJob', 'onExitCodes': {'containerName': 'gate', 'operator': 'In', 'values': [SUPERSEDED]}},
            {'action': 'Ignore', 'onPodConditions': [{'type': 'DisruptionTarget'}]}])


class ScriptTest(Rendered):
    """The script itself, with seconds instead of minutes and hours."""

    def start(self, lease=60, cap=60):
        self.dir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.dir)
        gate = self.gate()
        self.proc = subprocess.Popen(gate['command'] + gate.get('args', []), stdout=subprocess.PIPE, text=True,
                                     env={'PATH': os.environ['PATH'], 'GATE_DIR': str(self.dir),
                                          'GATE_LEASE_SECONDS': str(lease), 'GATE_MAX_SECONDS': str(cap),
                                          'GATE_POLL_SECONDS': '0.1'})
        self.addCleanup(self.proc.stdout.close)
        self.addCleanup(lambda: self.proc.poll() is None and (self.proc.kill(), self.proc.wait()))
        self.wait_file('hold')
        return time.monotonic()

    def wait_file(self, name):
        for _ in range(100):
            if (self.dir / name).exists():
                return
            time.sleep(0.05)
        self.fail(name + ' was not created')

    def result(self, timeout=5):
        code = self.proc.wait(timeout=timeout)
        return code, self.proc.stdout.read()

    def assert_waiting(self, seconds):
        with self.assertRaises(subprocess.TimeoutExpired):
            self.proc.wait(timeout=seconds)

    def test_r14_open_ends_the_gate(self):
        self.start()
        self.assert_waiting(0.5)
        (self.dir / 'open').write_text('idle waited=12m running=0\n')
        code, out = self.result()
        self.assertEqual(code, 0)
        self.assertIn('idle waited=12m running=0', out)

    def test_r12_superseded_gives_up(self):
        self.start()
        (self.dir / 'superseded').touch()
        self.assertEqual(self.result()[0], SUPERSEDED)

    def test_open_wins_over_superseded(self):
        self.start()
        # Both files appear between two looks of the script.
        self.proc.send_signal(signal.SIGSTOP)
        (self.dir / 'superseded').touch()
        (self.dir / 'open').write_text('cap\n')
        self.proc.send_signal(signal.SIGCONT)
        self.assertEqual(self.result()[0], 0)

    def test_r11_opens_when_nobody_renews(self):
        began = self.start(lease=2)
        code, out = self.result(timeout=8)
        self.assertEqual(code, 0)
        self.assertIn('no-runner', out)
        self.assertGreater(time.monotonic() - began, 1.5)

    def test_r11_stays_closed_while_the_runner_renews(self):
        self.start(lease=2)
        for _ in range(8):
            (self.dir / 'hold').touch()
            self.assert_waiting(0.5)

    def test_r11_the_gate_has_its_own_limit(self):
        self.start(lease=60, cap=2)
        for _ in range(3):
            (self.dir / 'hold').touch()
            time.sleep(0.3)
        code, out = self.result(timeout=8)
        self.assertEqual(code, 0)
        self.assertIn('gate-limit', out)

    def test_stops_on_sigterm(self):
        self.start()
        self.proc.send_signal(signal.SIGTERM)
        self.assertNotEqual(self.result()[0], 0)  # not "open": the update must not go in because a node drains


if __name__ == '__main__':
    unittest.main()
