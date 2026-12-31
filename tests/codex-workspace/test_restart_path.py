"""BOXP-1030: shorten codex-workspace restart -> runner resume.

Expected results come from the vault spec Projects/codex-workspace-restart/spec.md
(rules R1-R6), not from the manifests:
  R1 new images are pulled on every amd64 node by an Argo CD sync-wave -2 DaemonSet
     before the Deployment (wave 0) replaces the running Pod (R7: the gate is wave -1).
  R2 the prepull DaemonSet replaces all of its Pods at once.
  R3 prepull Pods do nothing: no token, volumes, ports or Service label.
  R4 every tag-referenced image of the Deployment is prepulled with the same string.
  R5 every container stops on SIGTERM (PID 1 python/bash ignore it by default).
  R6 codex-workspace containers use IfNotPresent (tags are sha-pinned).
"""
from pathlib import Path
import os
import signal
import socket
import subprocess
import sys
import tempfile
import time
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
APP = ROOT / 'argoproj/codex-workspace'
DEPLOYMENT = APP / 'deployment.yaml'
PREPULL = APP / 'image-prepull-daemonset.yaml'
KUSTOMIZATION = APP / 'kustomization.yaml'
WAVE = 'argocd.argoproj.io/sync-wave'
WORKSPACE_IMAGE = 'ghcr.io/boxp/arch/codex-workspace'


def load(path):
    return yaml.safe_load(path.read_text())


def deployment_pod():
    return load(DEPLOYMENT)['spec']['template']['spec']


def all_containers(pod):
    return list(pod.get('initContainers') or []) + list(pod.get('containers') or [])


def container(name):
    return next(c for c in deployment_pod()['containers'] if c['name'] == name)


def free_port():
    with socket.socket() as s:
        s.bind(('127.0.0.1', 0))
        return s.getsockname()[1]


def wait_port(port, proc, timeout=10):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if proc.poll() is not None:
            raise AssertionError(f'server exited early: {proc.returncode}')
        try:
            with socket.create_connection(('127.0.0.1', port), timeout=0.2):
                return
        except OSError:
            time.sleep(0.1)
    raise AssertionError(f'port {port} did not open')


def assert_stops_cleanly(test, proc, timeout=5):
    proc.send_signal(signal.SIGTERM)
    try:
        rc = proc.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait()
        test.fail('process did not stop within %ss of SIGTERM' % timeout)
    # 0 = an explicit SIGTERM handler ran. -15 means the default action, which
    # PID 1 in a container never gets (the kernel ignores it), i.e. the 60s
    # grace period would run out and the kubelet would SIGKILL.
    test.assertEqual(rc, 0)


class PrepullTest(unittest.TestCase):
    def setUp(self):
        self.assertIn(PREPULL.name, load(KUSTOMIZATION)['resources'])
        self.ds = load(PREPULL)
        self.pod = self.ds['spec']['template']['spec']

    def test_r1_prepull_runs_before_the_deployment(self):
        self.assertEqual(self.ds['kind'], 'DaemonSet')
        self.assertEqual(self.ds['metadata']['annotations'][WAVE], '-2')
        dep_wave = int((load(DEPLOYMENT)['metadata'].get('annotations') or {}).get(WAVE, '0'))
        self.assertGreater(dep_wave, -1)
        # Same hard placement rule as the Deployment: every node it may land on.
        self.assertEqual(self.pod.get('nodeSelector'), deployment_pod().get('nodeSelector'))
        self.assertNotIn('affinity', self.pod)

    def test_r2_all_nodes_are_replaced_at_once(self):
        strategy = self.ds['spec']['updateStrategy']
        self.assertEqual(strategy['type'], 'RollingUpdate')
        self.assertEqual(strategy['rollingUpdate']['maxUnavailable'], '100%')

    def test_r3_prepull_pods_do_nothing(self):
        labels = self.ds['spec']['template']['metadata']['labels']
        self.assertNotEqual(labels.get('app'), 'codex-workspace')
        self.assertEqual(self.ds['spec']['selector']['matchLabels'], labels)
        self.assertIs(self.pod.get('automountServiceAccountToken'), False)
        self.assertNotIn('volumes', self.pod)
        self.assertNotIn('hostNetwork', self.pod)
        for c in all_containers(self.pod):
            self.assertNotIn('ports', c)
            self.assertNotIn('volumeMounts', c)
            self.assertNotIn('env', c)
            sc = c['securityContext']
            self.assertIs(sc['runAsNonRoot'], True)
            self.assertIs(sc['allowPrivilegeEscalation'], False)
            self.assertIs(sc['readOnlyRootFilesystem'], True)
            self.assertEqual(sc['capabilities'], {'drop': ['ALL']})
            self.assertEqual(c['imagePullPolicy'], 'IfNotPresent')
            self.assertEqual(c['resources']['requests'], {'cpu': '1m', 'memory': '8Mi'})

    def test_r4_every_tagged_deployment_image_is_prepulled(self):
        wanted = {c['image'] for c in all_containers(deployment_pod()) if '@sha256:' not in c['image']}
        prepulled = {c['image'] for c in all_containers(self.pod)}
        self.assertIn(WORKSPACE_IMAGE + ':latest', wanted)  # kustomize images rewrites both
        self.assertEqual(wanted - prepulled, set())
        self.assertEqual(prepulled - wanted, set())


class PullPolicyTest(unittest.TestCase):
    def test_r6_workspace_image_is_not_re_resolved_on_every_start(self):
        pod = deployment_pod()
        names = [c['name'] for c in all_containers(pod) if c['image'].startswith(WORKSPACE_IMAGE + ':')]
        self.assertGreater(len(names), 10)
        for c in all_containers(pod):
            if c['image'].startswith(WORKSPACE_IMAGE + ':'):
                self.assertEqual(c.get('imagePullPolicy'), 'IfNotPresent', c['name'])

    def test_r6_deployed_tag_is_sha_pinned(self):
        source = load(APP / '.argocd-source-codex-workspace.yaml')
        images = source['kustomize']['images']
        self.assertTrue(any(i.startswith(WORKSPACE_IMAGE + '=' + WORKSPACE_IMAGE + ':sha-') for i in images), images)


class GracefulStopTest(unittest.TestCase):
    def test_r5_ai_ops_metrics_stops_on_sigterm(self):
        port = free_port()
        with tempfile.TemporaryDirectory() as tmp:
            env = dict(os.environ, PORT=str(port), HOME=tmp)
            proc = subprocess.Popen([sys.executable, '-B', str(APP / 'ai-ops-metrics/server.py')],
                                    env=env, cwd=tmp, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            wait_port(port, proc)
            assert_stops_cleanly(self, proc)

    def test_r5_dashboard_stops_on_sigterm(self):
        files = load(APP / 'dashboard-configmap.yaml')['data']
        ports = [free_port() for _ in range(3)]
        with tempfile.TemporaryDirectory() as tmp:
            app = Path(tmp) / 'app'
            app.mkdir()
            for name, body in files.items():
                (app / name).write_text(body)
            env = dict(os.environ, PORT=str(ports[0]), KOHAKO_BOARD_PORT=str(ports[1]),
                       KOHAKO_KANBAN_PORT=str(ports[2]), TASK_BOARD_ROOT=tmp, HOME=tmp,
                       PYTHONDONTWRITEBYTECODE='1')
            proc = subprocess.Popen([sys.executable, str(app / 'server.py')], env=env, cwd=tmp,
                                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            wait_port(ports[0], proc)
            assert_stops_cleanly(self, proc)

    def test_r5_task_board_draft_watch_stops_on_sigterm(self):
        c = container('obsidian-task-board-draft')
        self.assertEqual(c['command'][:2], ['/bin/bash', '-ec'])
        for script_present in (False, True):
            with self.subTest(script_present=script_present), tempfile.TemporaryDirectory() as tmp:
                if script_present:
                    (Path(tmp) / 'Scripts').mkdir()
                    (Path(tmp) / 'Scripts/task-board-draft-watch.sh').write_text(
                        'while true; do sleep 1; done\n')
                env = dict(os.environ, OBSIDIAN_VAULT_PATH=tmp, HOME=tmp)
                proc = subprocess.Popen(c['command'], env=env, stdout=subprocess.DEVNULL,
                                        stderr=subprocess.DEVNULL, start_new_session=True)
                time.sleep(0.5)
                try:
                    assert_stops_cleanly(self, proc, timeout=3)
                finally:
                    try:
                        os.killpg(proc.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass


    def test_r5_task_board_draft_import_in_progress_completes(self):
        # R5a: an import already running when SIGTERM arrives finishes (vault data
        # is not cut mid-write); no new import starts; the wrapper then exits 0.
        c = container('obsidian-task-board-draft')
        with tempfile.TemporaryDirectory() as tmp:
            scripts = Path(tmp) / 'Scripts'
            scripts.mkdir()
            marker = Path(tmp) / 'imported'
            (scripts / 'task-board-draft-import.sh').write_text(
                f'sleep 2\necho done >> {marker}\n')
            (scripts / 'task-board-draft-watch.sh').write_text(
                f'while true; do bash {scripts}/task-board-draft-import.sh || true; sleep 0.1; done\n')
            env = dict(os.environ, OBSIDIAN_VAULT_PATH=tmp, HOME=tmp)
            proc = subprocess.Popen(c['command'], env=env, stdout=subprocess.DEVNULL,
                                    stderr=subprocess.DEVNULL, start_new_session=True)
            time.sleep(0.7)
            try:
                assert_stops_cleanly(self, proc, timeout=6)
                self.assertEqual(marker.read_text() if marker.exists() else '', 'done\n')
                left = subprocess.run(['pgrep', '-g', str(proc.pid)], capture_output=True, text=True)
                self.assertEqual(left.stdout.strip(), '')
            finally:
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass


if __name__ == '__main__':
    unittest.main()
