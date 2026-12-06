"""BOXP-1094 stage 2: one-shot probes of the alternative build/run paths.

Expected results come from the vault spec
Projects/codex-workspace-least-privilege/spec.md, rules 11-17 and the
"例（BOXP-1094 段階 2）" table, not from the manifests:
  11 dedicated ns codex-altbuild-probe in its own Argo CD Application; no
     Role/RoleBinding/ClusterRoleBinding reaching the runner; no SA token;
     NetworkPolicy denies all ingress.
  12 PSA enforce=privileged, warn/audit=baseline; still no privileged: true,
     hostPath or host namespaces.
  13 b4-dockerd, b4-buildkitd, b2u-buildkit-rootless: hostUsers false,
     required placement on golyat-3/4, capabilities only from the allow list.
  14 b2-buildkit-rootless: hostUsers default, non-root uid 1000, no added
     capabilities.
  15 backoffLimit 0 and activeDeadlineSeconds on every Job; the scripts print
     ALTBUILD-PROBE lines and always end with step=done and exit 0.
Second round (rules 18-20 and "例（2 回目）"):
  18 only altbuild-b4-k3s-2 and altbuild-b2u-buildkit-rootless-2 remain; no
     spec.nodeName (the scheduler applies the golyat-3/4 restriction).
  19 run passes only on exit 0 and the exact stdout (stderr is not judged); host-dev passes only on
     exit 0 and exactly "devs=none".
  20 b2u-2 mounts /etc/subuid and /etc/subgid read-only with user:1001:64535.
"""
from pathlib import Path
import shutil
import subprocess
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
APP = ROOT / 'argoproj/codex-altbuild-probe'
NS = 'codex-altbuild-probe'
USERNS_VARIANTS = {'b4-k3s', 'b2u-buildkit-rootless'}
ROOTLESS_VARIANT = 'b2-buildkit-rootless'
JOB_NAMES = {'altbuild-b4-k3s-2', 'altbuild-b2u-buildkit-rootless-2'}
SUBID = 'user:1001:64535'
CAP_ALLOW = {'SYS_ADMIN', 'NET_ADMIN', 'NET_RAW', 'MKNOD', 'SYS_CHROOT',
             'SETFCAP', 'AUDIT_WRITE', 'SYS_PTRACE', 'SYS_RESOURCE'}
KERNEL_63_NODES = {'golyat-3', 'golyat-4'}
RUNNER_USER = 'system:serviceaccount:codex-workspace:codex-workspace'
RUNNER_GROUPS = {'system:serviceaccounts', 'system:serviceaccounts:codex-workspace',
                 'system:authenticated'}


def render():
    kustomize = shutil.which('kustomize')
    if kustomize is None:
        raise AssertionError('kustomize is required to render argoproj/codex-altbuild-probe')
    if not APP.is_dir():
        raise AssertionError(f'{APP} does not exist')
    out = subprocess.run([kustomize, 'build', str(APP)], check=True,
                         capture_output=True, text=True).stdout
    return [d for d in yaml.safe_load_all(out) if d]


def containers(pod):
    return pod.get('initContainers', []) + pod.get('containers', [])


def reaches_runner(subject):
    kind, name = subject.get('kind'), subject.get('name')
    if kind == 'ServiceAccount':
        return name == 'codex-workspace' and subject.get('namespace') == 'codex-workspace'
    if kind == 'User':
        return name == RUNNER_USER
    if kind == 'Group':
        return name in RUNNER_GROUPS
    return True  # unknown subject kinds are not accepted


def required_hostnames(pod):
    terms = (pod.get('affinity', {}).get('nodeAffinity', {})
             .get('requiredDuringSchedulingIgnoredDuringExecution', {})
             .get('nodeSelectorTerms', []))
    if not terms:
        return None
    allowed = set()
    for term in terms:
        exprs = term.get('matchExpressions', [])
        hosts = [e for e in exprs if e.get('key') == 'kubernetes.io/hostname'
                 and e.get('operator') == 'In']
        if len(hosts) != 1:
            return None  # a term without a hostname In restriction allows any node
        allowed |= set(hosts[0].get('values', []))
    return allowed


class AltbuildProbeRender(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.docs = render()
        cls.jobs = {d['metadata']['name']: d for d in cls.docs if d['kind'] == 'Job'}

    def variant(self, job):
        return job['spec']['template']['metadata']['labels']['altbuild-probe/variant']

    def test_rule11_namespace_and_objects(self):
        kinds = [d['kind'] for d in self.docs]
        self.assertEqual(kinds.count('Namespace'), 1)
        self.assertEqual(set(self.jobs), JOB_NAMES)
        self.assertEqual(sorted(self.variant(j) for j in self.jobs.values()),
                         sorted(USERNS_VARIANTS))
        for d in self.docs:
            if d['kind'] != 'Namespace':
                self.assertEqual(d['metadata'].get('namespace'), NS, d['metadata']['name'])

    def test_rule11_no_rbac_reaching_runner(self):
        for d in self.docs:
            self.assertNotIn(d['kind'], {'Role', 'RoleBinding', 'ClusterRole'},
                             d['metadata']['name'])
            if d['kind'] == 'ClusterRoleBinding':
                for s in d.get('subjects', []):
                    self.assertFalse(reaches_runner(s), d['metadata']['name'])

    def test_rule11_ingress_denied(self):
        nps = [d for d in self.docs if d['kind'] == 'NetworkPolicy']
        self.assertTrue(any(np['spec'].get('podSelector') == {}
                            and 'Ingress' in np['spec'].get('policyTypes', [])
                            and not np['spec'].get('ingress')
                            for np in nps))

    def test_rule12_psa_labels(self):
        ns = next(d for d in self.docs if d['kind'] == 'Namespace')
        self.assertEqual(ns['metadata']['name'], NS)
        labels = ns['metadata']['labels']
        self.assertEqual(labels.get('pod-security.kubernetes.io/enforce'), 'privileged')
        self.assertEqual(labels.get('pod-security.kubernetes.io/warn'), 'baseline')
        self.assertEqual(labels.get('pod-security.kubernetes.io/audit'), 'baseline')

    def test_rule12_no_privileged_host_access(self):
        for name, job in self.jobs.items():
            pod = job['spec']['template']['spec']
            for key in ('hostNetwork', 'hostPID', 'hostIPC'):
                self.assertFalse(pod.get(key, False), f'{name} {key}')
            self.assertIs(pod.get('automountServiceAccountToken'), False, name)
            for v in pod.get('volumes', []):
                self.assertNotIn('hostPath', v, f'{name} volume {v.get("name")}')
            for c in containers(pod) + pod.get('ephemeralContainers', []):
                self.assertIsNot(c.get('securityContext', {}).get('privileged'), True,
                                 f'{name}/{c["name"]}')

    def test_rule13_userns_variants(self):
        for name, job in self.jobs.items():
            if self.variant(job) not in USERNS_VARIANTS:
                continue
            pod = job['spec']['template']['spec']
            self.assertIs(pod.get('hostUsers'), False, name)
            self.assertNotIn('nodeName', pod, name)
            hosts = required_hostnames(pod)
            self.assertIsNotNone(hosts, f'{name} must require a hostname')
            self.assertTrue(hosts and hosts <= KERNEL_63_NODES, f'{name} {hosts}')
            for c in containers(pod):
                added = set(c.get('securityContext', {}).get('capabilities', {}).get('add', []))
                self.assertLessEqual(added, CAP_ALLOW, f'{name}/{c["name"]}')

    def test_rule20_b2u_subordinate_ids(self):
        job = self.jobs['altbuild-b2u-buildkit-rootless-2']
        pod = job['spec']['template']['spec']
        cms = {d['metadata']['name']: d for d in self.docs if d['kind'] == 'ConfigMap'}
        vols = {v['name']: v for v in pod.get('volumes', [])}
        for path in ('/etc/subuid', '/etc/subgid'):
            mounts = [m for c in containers(pod) for m in c.get('volumeMounts', [])
                      if m.get('mountPath') == path]
            self.assertEqual(len(mounts), 1, path)
            m = mounts[0]
            self.assertIs(m.get('readOnly'), True, path)
            cm = cms[vols[m['name']]['configMap']['name']]
            self.assertEqual(cm['data'][m['subPath']].strip(), SUBID, path)

    def test_rule14_rootless_variant(self):
        job = next((j for j in self.jobs.values() if self.variant(j) == ROOTLESS_VARIANT), None)
        if job is None:
            self.skipTest('no b2-buildkit-rootless Job in this round')
        pod = job['spec']['template']['spec']
        self.assertNotIn('hostUsers', pod)
        for c in containers(pod):
            sc = {**pod.get('securityContext', {}), **c.get('securityContext', {})}
            self.assertIs(sc.get('runAsNonRoot'), True, c['name'])
            self.assertEqual(sc.get('runAsUser'), 1000, c['name'])
            self.assertFalse(sc.get('capabilities', {}).get('add'), c['name'])

    def test_rule15_one_shot_jobs(self):
        for name, job in self.jobs.items():
            self.assertEqual(job['spec'].get('backoffLimit'), 0, name)
            self.assertGreater(job['spec'].get('activeDeadlineSeconds', 0), 0, name)
            self.assertEqual(job['spec']['template']['spec'].get('restartPolicy'), 'Never', name)
            self.assertNotIn('ttlSecondsAfterFinished', job['spec'], name)  # Argo CD would recreate it


class AltbuildProbeScripts(unittest.TestCase):
    """Rule 15: report format and the always-exit-0 contract, run on a stub step."""

    def test_report_lines_and_done(self):
        lib = APP / 'scripts/lib.sh'
        self.assertTrue(lib.is_file())
        out = subprocess.run(
            ['sh', '-c', f'. "{lib}"; VARIANT=t; report build fail "line1\nline2"; '
                         'run_step k3s false "never"; finish'],
            capture_output=True, text=True)
        self.assertEqual(out.returncode, 0, out.stderr)
        lines = out.stdout.strip().splitlines()
        self.assertEqual(lines[0], 'ALTBUILD-PROBE variant=t step=build result=fail detail=line1 line2')
        self.assertTrue(lines[1].startswith('ALTBUILD-PROBE variant=t step=k3s result=fail'))
        self.assertEqual(lines[-1], 'ALTBUILD-PROBE variant=t step=done result=info detail=end')


class AltbuildProbeJudges(unittest.TestCase):
    """Rule 19: stricter judging of run and host-dev (expected values from the spec)."""

    def sh(self, body):
        lib = APP / 'scripts/lib.sh'
        out = subprocess.run(['sh', '-c', f'. "{lib}"; VARIANT=t; {body}'],
                             capture_output=True, text=True)
        self.assertEqual(out.returncode, 0, out.stderr)
        return out.stdout.strip().splitlines()

    def result(self, line):
        return line.split(' result=')[1].split(' ')[0]

    def test_hostdev(self):
        cases = [(0, 'devs=none', 'pass'),
                 (0, 'devs= /dev/sda:present', 'fail'),
                 (0, 'devs= /dev/nvme0n1:readable', 'fail'),
                 (124, 'devs=none', 'fail'),
                 (125, 'docker: error', 'fail')]
        for rc, out, want in cases:
            lines = self.sh(f'judge_hostdev {rc} "{out}"')
            self.assertEqual(len(lines), 1)
            self.assertIn('step=host-dev', lines[0])
            self.assertEqual(self.result(lines[0]), want, (rc, out))

    def test_run_expect(self):
        cases = [("echo altbuild-probe", 'pass'),
                 ("echo altbuild-probe; exit 124", 'fail'),
                 ("echo other", 'fail'),
                 ("echo altbuild-probe; echo extra", 'fail'),
                 ("echo pulling >&2; echo altbuild-probe", 'pass')]
        for cmd, want in cases:
            lines = self.sh(f"run_expect run '{cmd}' altbuild-probe 'docker run'")
            self.assertEqual(len(lines), 1)
            self.assertEqual(self.result(lines[0]), want, cmd)


class AltbuildProbeApplication(unittest.TestCase):
    def test_rule11_own_application_registered(self):
        app = yaml.safe_load((APP / 'application.yaml').read_text())
        self.assertEqual(app['metadata']['name'], NS)
        self.assertEqual(app['spec']['destination']['namespace'], NS)
        self.assertEqual(app['spec']['source']['path'], 'argoproj/codex-altbuild-probe')
        root = yaml.safe_load((ROOT / 'argoproj/kustomization.yaml').read_text())
        self.assertIn('codex-altbuild-probe/application.yaml', root['resources'])


if __name__ == '__main__':
    unittest.main()
