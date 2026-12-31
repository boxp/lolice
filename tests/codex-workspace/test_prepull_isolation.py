"""BOXP-1094: move the image prepull DaemonSet out of the runner's reach (design A1).

Expected results come from the vault spec
Projects/codex-workspace-least-privilege/spec.md, rules 6-10 and the
"例（BOXP-1094）" table, not from the manifests:
  6  DaemonSet codex-workspace-image-prepull lives in ns codex-workspace-prepull.
  7  that namespace enforces/audits/warns PSA restricted, and the prepull Pod
     satisfies restricted (seccomp RuntimeDefault, non-root, no escalation,
     all capabilities dropped, no host namespaces, no volumes).
  8  no Role/RoleBinding targets that namespace.
  9  same Argo CD Application: DaemonSet sync-wave -2 (BOXP-1547), the new Namespace a lower wave.
  10 every other namespaced resource stays in ns codex-workspace.
The API-server side (PSA admission, runner SA can-i) is checked by
tests/chainsaw/codex-workspace/prepull-isolation.
"""
from pathlib import Path
import shutil
import subprocess
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
APP = ROOT / 'argoproj/codex-workspace'
WAVE = 'argocd.argoproj.io/sync-wave'
PREPULL_NS = 'codex-workspace-prepull'
MAIN_NS = 'codex-workspace'
DS_NAME = 'codex-workspace-image-prepull'
CLUSTER_SCOPED = {
    'Namespace', 'ClusterRole', 'ClusterRoleBinding', 'StorageClass',
    'ValidatingAdmissionPolicy', 'ValidatingAdmissionPolicyBinding',
}


def render():
    kustomize = shutil.which('kustomize')
    if kustomize is None:
        raise AssertionError('kustomize is required to render argoproj/codex-workspace')
    out = subprocess.run([kustomize, 'build', str(APP)], check=True,
                         capture_output=True, text=True).stdout
    return [d for d in yaml.safe_load_all(out) if d]


def containers(pod):
    return pod.get('initContainers', []) + pod.get('containers', [])


RUNNER_USER = f'system:serviceaccount:{MAIN_NS}:codex-workspace'
# Groups the runner SA token belongs to (any binding to these reaches the runner).
RUNNER_GROUPS = {'system:serviceaccounts', f'system:serviceaccounts:{MAIN_NS}', 'system:authenticated'}


def reaches_runner(subject):
    kind, name = subject.get('kind'), subject.get('name')
    if kind == 'ServiceAccount':
        return name == 'codex-workspace' and subject.get('namespace') == MAIN_NS
    if kind == 'User':
        return name == RUNNER_USER
    if kind == 'Group':
        return name in RUNNER_GROUPS
    return False


def runner_bound_cluster_roles(docs):
    return {crb['roleRef']['name'] for crb in docs
            if crb['kind'] == 'ClusterRoleBinding'
            and any(reaches_runner(s) for s in crb.get('subjects', []))}


class PrepullIsolation(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.docs = render()

    def find(self, kind, name):
        return [d for d in self.docs if d['kind'] == kind and d['metadata']['name'] == name]

    def test_r6_daemonset_only_in_prepull_namespace(self):
        found = self.find('DaemonSet', DS_NAME)
        self.assertEqual([d['metadata'].get('namespace') for d in found], [PREPULL_NS])

    def test_r7_namespace_enforces_restricted(self):
        ns = self.find('Namespace', PREPULL_NS)
        self.assertEqual(len(ns), 1)
        labels = ns[0]['metadata'].get('labels', {})
        for mode in ('enforce', 'audit', 'warn'):
            self.assertEqual(labels.get(f'pod-security.kubernetes.io/{mode}'), 'restricted', mode)

    def test_r7_prepull_pod_satisfies_restricted(self):
        pod = self.find('DaemonSet', DS_NAME)[0]['spec']['template']['spec']
        psc = pod.get('securityContext', {})
        for key in ('hostNetwork', 'hostPID', 'hostIPC'):
            self.assertFalse(pod.get(key, False), key)
        self.assertEqual(pod.get('volumes', []), [])
        self.assertFalse(pod.get('automountServiceAccountToken', True))
        for c in containers(pod):
            sc = c.get('securityContext', {})
            seccomp = sc.get('seccompProfile', psc.get('seccompProfile', {})).get('type')
            self.assertEqual(seccomp, 'RuntimeDefault', c['name'])
            self.assertTrue(sc.get('runAsNonRoot', psc.get('runAsNonRoot')), c['name'])
            self.assertNotEqual(sc.get('runAsUser', psc.get('runAsUser')), 0, c['name'])
            self.assertIs(sc.get('allowPrivilegeEscalation'), False, c['name'])
            self.assertFalse(sc.get('privileged', False), c['name'])
            self.assertEqual(sc.get('capabilities', {}).get('drop'), ['ALL'], c['name'])
            self.assertEqual(sc.get('capabilities', {}).get('add', []), [], c['name'])
            self.assertEqual(c.get('ports', []), [], c['name'])

    def test_r8_no_rbac_into_prepull_namespace(self):
        bound = [d for d in self.docs if d['kind'] in ('Role', 'RoleBinding')
                 and d['metadata'].get('namespace') == PREPULL_NS]
        self.assertEqual(bound, [])
        for crb in (d for d in self.docs if d['kind'] == 'ClusterRoleBinding'):
            # cluster-wide bindings to the runner SA must stay read-only (see test below)
            self.assertEqual(crb['roleRef']['kind'], 'ClusterRole')

    def test_r8_cluster_roles_bound_to_runner_are_read_only(self):
        bound = runner_bound_cluster_roles(self.docs)
        for role in (d for d in self.docs if d['kind'] == 'ClusterRole' and d['metadata']['name'] in bound):
            for rule in role.get('rules', []):
                self.assertTrue(set(rule.get('verbs', [])) <= {'get', 'list', 'watch'},
                                (role['metadata']['name'], rule))

    def test_r8_runner_detection_covers_user_and_group_subjects(self):
        # spec rule 8 is about the runner's effective access: a binding through its
        # User name or one of its groups reaches it just like a direct SA subject.
        def crb(subject):
            return {'kind': 'ClusterRoleBinding', 'metadata': {'name': 'x'},
                    'roleRef': {'kind': 'ClusterRole', 'name': 'writer'}, 'subjects': [subject]}
        for subject in ({'kind': 'Group', 'name': 'system:serviceaccounts'},
                        {'kind': 'Group', 'name': f'system:serviceaccounts:{MAIN_NS}'},
                        {'kind': 'Group', 'name': 'system:authenticated'},
                        {'kind': 'User', 'name': RUNNER_USER},
                        {'kind': 'ServiceAccount', 'name': 'codex-workspace', 'namespace': MAIN_NS}):
            self.assertEqual(runner_bound_cluster_roles([crb(subject)]), {'writer'}, subject)
        for subject in ({'kind': 'Group', 'name': 'system:serviceaccounts:other'},
                        {'kind': 'ServiceAccount', 'name': 'codex-workspace', 'namespace': 'other'}):
            self.assertEqual(runner_bound_cluster_roles([crb(subject)]), set(), subject)

    def test_r9_sync_waves(self):
        ds = self.find('DaemonSet', DS_NAME)[0]
        ns = self.find('Namespace', PREPULL_NS)[0]
        ds_wave = int(ds['metadata'].get('annotations', {}).get(WAVE, '0'))
        ns_wave = int(ns['metadata'].get('annotations', {}).get(WAVE, '0'))
        self.assertEqual(ds_wave, -2)
        self.assertLess(ns_wave, ds_wave)

    def test_r10_everything_else_stays_in_main_namespace(self):
        others = [(d['kind'], d['metadata']['name'], d['metadata'].get('namespace'))
                  for d in self.docs
                  if d['kind'] not in CLUSTER_SCOPED
                  and not (d['kind'] == 'DaemonSet' and d['metadata']['name'] == DS_NAME)]
        self.assertTrue(others)
        self.assertEqual([o for o in others if o[2] != MAIN_NS], [])


if __name__ == '__main__':
    unittest.main()
