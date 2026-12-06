"""BOXP-1094 stage 2 clean-up, step 1: the probe contents are removed.

Expected results come from the vault spec
Projects/codex-workspace-least-privilege/spec.md, rule 21 and
"例（後片付け 1 段目）", not from the manifests:
  21 `kustomize build argoproj/codex-altbuild-probe` renders nothing (no
     Namespace, NetworkPolicy, ConfigMap, Job or script), so Argo CD prunes
     the namespace. The Application stays registered in the parent
     argocd-apps until step 2 removes it with an argocd-prune-allow commit.
The measured probes (rules 11-20) and their results stay in the spec and in
git history (#1773, #1774).
"""
from pathlib import Path
import shutil
import subprocess
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
APP = ROOT / 'argoproj/codex-altbuild-probe'
NS = 'codex-altbuild-probe'


def kustomize_build(path):
    kustomize = shutil.which('kustomize')
    if kustomize is None:
        raise AssertionError('kustomize is required')
    out = subprocess.run([kustomize, 'build', str(path)], check=True,
                         capture_output=True, text=True).stdout
    return [d for d in yaml.safe_load_all(out) if d]


class AltbuildProbeRemovedContents(unittest.TestCase):
    def test_rule21_child_renders_nothing(self):
        self.assertEqual(kustomize_build(APP), [])

    def test_rule21_no_probe_files_left(self):
        left = sorted(p.relative_to(APP).as_posix() for p in APP.rglob('*') if p.is_file())
        self.assertEqual(left, ['application.yaml', 'kustomization.yaml'])


class AltbuildProbeApplicationKept(unittest.TestCase):
    def test_rule21_application_still_in_parent(self):
        app = yaml.safe_load((APP / 'application.yaml').read_text())
        self.assertEqual(app['metadata']['name'], NS)
        self.assertEqual(app['spec']['source']['path'], 'argoproj/codex-altbuild-probe')
        self.assertTrue(app['spec']['syncPolicy']['automated']['prune'])
        # 0 件の render を自動同期で prune させるには allowEmpty が要る
        # （無いと Argo CD は全削除になる自動同期を拒否し、ns が残る）。
        self.assertTrue(app['spec']['syncPolicy']['automated'].get('allowEmpty'))
        parent = kustomize_build(ROOT / 'argoproj')
        self.assertIn(('Application', 'argocd', NS),
                      {(d['kind'], d['metadata'].get('namespace'), d['metadata']['name'])
                       for d in parent})


if __name__ == '__main__':
    unittest.main()
