"""BOXP-1158: the toolsets both Kohako BFFs expect follow the Hermes config (spec rule 12a), and the
upstream catalog check fails on an undecided default plugin (rule 12b). Expected values come from the
spec (vault Projects/kohako-home/toolset-check-spec.md), not from the manifests."""
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
CHECK = ROOT / 'scripts/hermes-default-plugins-check.bb'


def container_env(path, container):
    docs = [d for d in yaml.safe_load_all((ROOT / path).read_text()) if d and d.get('kind') == 'Deployment']
    for doc in docs:
        for c in doc['spec']['template']['spec']['containers'] + doc['spec']['template']['spec'].get('initContainers', []):
            if c['name'] == container:
                return {e['name']: e.get('value') for e in c.get('env', [])}
    raise AssertionError(f'{container} not found in {path}')


def bff_toolsets(path, container):
    value = container_env(path, container)['KOHAKO_HERMES_TOOLSETS']
    return {x.strip() for x in value.split(',') if x.strip()}


class ToolsetsContractTest(unittest.TestCase):
    def setUp(self):
        self.configmap = yaml.safe_load((ROOT / 'argoproj/hermes-agent/configmap.yaml').read_text())['data']
        self.hermes = yaml.safe_load(self.configmap['config.yaml'])
        deployment = yaml.safe_load((ROOT / 'argoproj/hermes-agent/deployment.yaml').read_text())
        self.script = deployment['spec']['template']['spec']['initContainers'][0]['command'][2]
        self.hermes_env = {e['name']: e.get('value') for c in deployment['spec']['template']['spec']['containers']
                           + deployment['spec']['template']['spec']['initContainers'] for e in c.get('env', [])}

    def test_bff_lists_follow_hermes(self):
        home = bff_toolsets('argoproj/kohako-studio/deployment-bff.yaml', 'bff')
        g2 = bff_toolsets('argoproj/even-g2-lab/deployment.yaml', 'kohako-bff')
        self.assertEqual(home, g2)
        api = self.hermes['platform_toolsets']['api_server']
        bootstrap = re.search(r'^\s*API_TOOLS = (\[.*\])$', self.script, re.M)
        self.assertEqual(json.loads(bootstrap.group(1)), api)
        expected = set(api) - {'search'}
        if self.hermes_env.get('KOHAKO_HIKAE_ENABLED') == 'true':
            expected |= {'kohako-hikae'}
        self.assertEqual(home, expected)
        # No undecided or disabled default plugin toolset is expected by a BFF.
        self.assertNotIn('mobile_device', home)

    def run_check(self, catalog):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'catalog.json'
            path.write_text(catalog)
            env = dict(os.environ, HERMES_PLUGIN_CATALOG_FILE=str(path))
            return subprocess.run(['bb', str(CHECK)], text=True, capture_output=True, env=env, cwd=ROOT)

    def test_catalog_all_decided(self):
        catalog = {'entries': [{'name': 'hermes-mobile-app-connector', 'default': True, 'tier': 'official'},
                               {'name': 'other', 'tier': 'official'}]}
        res = self.run_check(json.dumps(catalog))
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertIn('hermes-mobile-app-connector', res.stdout)

    def test_catalog_new_default_fails(self):
        catalog = {'entries': [{'name': 'hermes-mobile-app-connector', 'default': True},
                               {'name': 'new-default', 'default': True, 'tier': 'verified'}]}
        res = self.run_check(json.dumps(catalog))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn('new-default', res.stdout + res.stderr)

    def test_catalog_unreadable_fails(self):
        for bad in ('not json', '{"entries": "x"}', '{}'):
            res = self.run_check(bad)
            self.assertNotEqual(res.returncode, 0, bad)


if __name__ == '__main__':
    unittest.main()
