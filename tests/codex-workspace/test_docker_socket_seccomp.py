"""BOXP-1094 stage 3: Docker over a unix socket only (design B1) and seccomp
RuntimeDefault for every non-privileged container (design F2).

Expected results come from the vault spec
Projects/codex-workspace-least-privilege/spec.md, rules 23-28 and the
"例（段階 3 B1・F2）" table, not from the manifests:
  23 dockerd listens only on unix:///run/docker-socket/docker.sock, socket
     group gid 1000, no tcp:// listener.
  24 the emptyDir docker-socket is mounted only by docker, workspace and
     task-board-runner.
  25 DOCKER_HOST of workspace and task-board-runner is that socket; no
     container keeps 127.0.0.1:2375 in env or args.
  26 Pod seccompProfile RuntimeDefault; no non-privileged container overrides it,
     except task-board-runner (rule 29a).
  27 privileged containers (workspace, docker) state Unconfined explicitly.
  28 docker/workspace stay privileged, container names unchanged.
  29a (BOXP-1093, owner choice A) task-board-runner alone states seccomp
     Unconfined and keeps uid 1000, no privilege escalation, all capabilities
     dropped and not privileged.
"""
from pathlib import Path
import shutil
import subprocess
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
APP = ROOT / 'argoproj/codex-workspace'
SOCKET_DIR = '/run/docker-socket'
SOCKET_URL = 'unix:///run/docker-socket/docker.sock'
SOCKET_VOLUME = 'docker-socket'
SOCKET_USERS = {'docker', 'workspace', 'task-board-runner'}
DOCKER_CLIENTS = {'workspace', 'task-board-runner'}
PRIVILEGED = {'docker', 'workspace'}
# Rule 29a: the only non-privileged container allowed to be Unconfined.
UNCONFINED_UNPRIVILEGED = 'task-board-runner'
# Container names before this change (rule 28: unchanged).
EXPECTED_CONTAINERS = {
    'workspace', 'obsidian-sync', 'obsidian-task-board-draft', 'obsidian-git-mirror',
    'docker', 'codex-cron-scheduler', 'kohako-telop-relay', 'task-board-runner',
    'auth-gateway', 'grafana-auth-proxy', 'grafana-mcp', 'task-board-langfuse-exporter',
    'novel-board-runner', 'task-board-event-dispatcher', 'ai-ops-metrics',
    'incident-watch', 'task-board-dashboard',
    'pi-web-trial',  # BOXP-1254: Pi Web trial supervisor (no secrets, no socket, RuntimeDefault)
    'kohako-talk-relay',  # BOXP-1326: proactive talk trial relay (one Haiku call a day, no socket, RuntimeDefault)
    'clef2-auth-proxy',  # BOXP-1315: Workers AI key holder for the review-loop trial (no socket, RuntimeDefault)
}
EXPECTED_INIT = {'fetch-ssh-keys', 'prepare-task-board-langfuse-dirs', 'install-docker-cli'}


def render():
    kustomize = shutil.which('kustomize')
    if kustomize is None:
        raise AssertionError('kustomize is required to render argoproj/codex-workspace')
    out = subprocess.run([kustomize, 'build', str(APP)], check=True,
                         capture_output=True, text=True).stdout
    return [d for d in yaml.safe_load_all(out) if d]


def all_containers(pod):
    return pod.get('initContainers', []) + pod.get('containers', [])


def strings(container):
    """Every env value, arg and command word of a container."""
    out = list(container.get('command', [])) + list(container.get('args', []))
    out += [e.get('value', '') for e in container.get('env', [])]
    return [s for s in out if isinstance(s, str)]


class DockerSocketAndSeccomp(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        docs = render()
        deps = [d for d in docs if d['kind'] == 'Deployment'
                and d['metadata']['name'] == 'codex-workspace']
        assert len(deps) == 1, deps
        cls.pod = deps[0]['spec']['template']['spec']
        cls.by_name = {c['name']: c for c in all_containers(cls.pod)}

    # rule 23
    def test_r23_dockerd_listens_only_on_unix_socket(self):
        args = self.by_name['docker'].get('args', [])
        self.assertIn(f'--host={SOCKET_URL}', args)
        self.assertEqual([a for a in args if a.startswith('--host=') or a == '-H'],
                         [f'--host={SOCKET_URL}'])
        self.assertFalse([a for a in args if 'tcp://' in a], args)
        self.assertIn('--group=1000', args)

    # rule 24
    def test_r24_socket_volume_only_in_three_containers(self):
        vols = {v['name']: v for v in self.pod.get('volumes', [])}
        self.assertIn(SOCKET_VOLUME, vols)
        self.assertIn('emptyDir', vols[SOCKET_VOLUME])
        users = {c['name'] for c in all_containers(self.pod)
                 if any(m['name'] == SOCKET_VOLUME for m in c.get('volumeMounts', []))}
        self.assertEqual(users, SOCKET_USERS)
        for name in SOCKET_USERS:
            mounts = [m for m in self.by_name[name]['volumeMounts'] if m['name'] == SOCKET_VOLUME]
            self.assertEqual([m['mountPath'] for m in mounts], [SOCKET_DIR], name)

    # rule 25
    def test_r25_docker_host_is_socket_and_no_tcp_2375(self):
        for name in DOCKER_CLIENTS:
            env = {e['name']: e.get('value') for e in self.by_name[name].get('env', [])}
            self.assertEqual(env.get('DOCKER_HOST'), SOCKET_URL, name)
        for c in all_containers(self.pod):
            for s in strings(c):
                self.assertNotIn(':2375', s, c['name'])
            env = {e['name']: e.get('value') for e in c.get('env', [])}
            if 'DOCKER_HOST' in env:
                self.assertEqual(env['DOCKER_HOST'], SOCKET_URL, c['name'])

    # rule 26
    def test_r26_pod_runtime_default_and_no_override_on_unprivileged(self):
        self.assertEqual(self.pod.get('securityContext', {}).get('seccompProfile'),
                         {'type': 'RuntimeDefault'})
        for c in all_containers(self.pod):
            sc = c.get('securityContext', {})
            if sc.get('privileged') or c['name'] == UNCONFINED_UNPRIVILEGED:
                continue
            prof = sc.get('seccompProfile')
            self.assertIn(prof, (None, {'type': 'RuntimeDefault'}), c['name'])

    # rule 27
    def test_r27_privileged_containers_state_unconfined(self):
        privileged = {c['name'] for c in all_containers(self.pod)
                      if c.get('securityContext', {}).get('privileged')}
        self.assertEqual(privileged, PRIVILEGED)
        for name in PRIVILEGED:
            self.assertEqual(self.by_name[name]['securityContext'].get('seccompProfile'),
                             {'type': 'Unconfined'}, name)

    # rule 29a
    def test_r29a_runner_alone_unconfined_and_otherwise_restricted(self):
        sc = self.by_name[UNCONFINED_UNPRIVILEGED]['securityContext']
        self.assertEqual(sc.get('seccompProfile'), {'type': 'Unconfined'})
        self.assertFalse(sc.get('privileged', False))
        self.assertEqual(sc.get('runAsUser'), 1000)
        self.assertTrue(sc.get('runAsNonRoot'))
        self.assertIs(sc.get('allowPrivilegeEscalation'), False)
        self.assertEqual(sc.get('capabilities'), {'drop': ['ALL']})
        self.assertNotIn('appArmorProfile', sc)
        unconfined = {c['name'] for c in all_containers(self.pod)
                      if c.get('securityContext', {}).get('seccompProfile')
                      == {'type': 'Unconfined'}}
        self.assertEqual(unconfined, PRIVILEGED | {UNCONFINED_UNPRIVILEGED})

    # rule 28
    def test_r28_containers_unchanged(self):
        self.assertEqual({c['name'] for c in self.pod['containers']}, EXPECTED_CONTAINERS)
        self.assertEqual({c['name'] for c in self.pod.get('initContainers', [])}, EXPECTED_INIT)
        self.assertIn('docker-graph-storage',
                      [m['name'] for m in self.by_name['docker']['volumeMounts']])


if __name__ == '__main__':
    unittest.main()
