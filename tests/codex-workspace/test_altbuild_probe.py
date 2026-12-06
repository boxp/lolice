"""BOXP-1094 stage 2 clean-up, step 2: the probe Application is removed.

Expected results come from the vault spec
Projects/codex-workspace-least-privilege/spec.md, rule 22 and
"例（後片付け 2 段目）", not from the manifests:
  22 After step 1 (rule 21) pruned the namespace in production, the
     Application `codex-altbuild-probe` is removed from the parent
     argocd-apps: the parent render has no Application of that name, the
     directory argoproj/codex-altbuild-probe is gone, and the other
     Applications (codex-workspace among them) stay.
The measured probes (rules 11-20) and their results stay in the spec and in
git history (#1773, #1774, #1775).
"""
from pathlib import Path
import shutil
import subprocess
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
APP_DIR = ROOT / 'argoproj/codex-altbuild-probe'
NAME = 'codex-altbuild-probe'


def kustomize_build(path):
    kustomize = shutil.which('kustomize')
    if kustomize is None:
        raise AssertionError('kustomize is required')
    out = subprocess.run([kustomize, 'build', str(path)], check=True,
                         capture_output=True, text=True).stdout
    return [d for d in yaml.safe_load_all(out) if d]


class AltbuildProbeApplicationRemoved(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.parent = kustomize_build(ROOT / 'argoproj')
        cls.apps = {d['metadata']['name'] for d in cls.parent
                    if d.get('kind') == 'Application'}

    def test_rule22_application_not_in_parent(self):
        self.assertNotIn(NAME, self.apps)
        # 名前以外で同じ参照先を指す Application も残さない。
        paths = set()
        for d in self.parent:
            if d.get('kind') != 'Application':
                continue
            spec = d.get('spec', {})
            for src in [spec.get('source')] + list(spec.get('sources') or []):
                if src and src.get('path'):
                    paths.add(src['path'])
        self.assertNotIn('argoproj/codex-altbuild-probe', paths)

    def test_rule22_directory_removed(self):
        self.assertFalse(APP_DIR.exists())

    def test_rule22_other_applications_kept(self):
        self.assertIn('codex-workspace', self.apps)
        self.assertIn('argocd-apps', self.apps)


if __name__ == '__main__':
    unittest.main()
