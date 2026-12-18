"""BOXP-1158: the toolsets both Kohako BFFs expect follow the Hermes config plus the toolsets of the
accepted official default plugins (spec rule 12a), the upstream catalog check fails on a default plugin
that is not accepted (rule 12b), and `--write` takes in a new official default (rule 13). Expected values
come from the spec (vault Projects/kohako-home/toolset-check-spec.md), not from the manifests."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
CHECK = ROOT / 'scripts/hermes-default-plugins-check.bb'
CONFIGMAP = 'argoproj/hermes-agent/configmap.yaml'
DEPLOYMENT = 'argoproj/hermes-agent/deployment.yaml'
HOME = ('argoproj/kohako-studio/deployment-bff.yaml', 'bff')
G2 = ('argoproj/even-g2-lab/deployment.yaml', 'kohako-bff')
MOBILE = 'hermes-mobile-app-connector'


def container_env(root, path, container):
    docs = [d for d in yaml.safe_load_all((root / path).read_text()) if d and d.get('kind') == 'Deployment']
    for doc in docs:
        for c in doc['spec']['template']['spec']['containers'] + doc['spec']['template']['spec'].get('initContainers', []):
            if c['name'] == container:
                return {e['name']: e.get('value') for e in c.get('env', [])}
    raise AssertionError(f'{container} not found in {path}')


def bff_toolsets(root, surface):
    value = container_env(root, *surface)['KOHAKO_HERMES_TOOLSETS']
    return [x.strip() for x in value.split(',') if x.strip()]


def accepted(root):
    data = yaml.safe_load((root / CONFIGMAP).read_text())['data']
    return json.loads(data['default_plugins.json'])['accepted']


def expected_toolsets(root):
    """Rule 12a: api_server tools - search + kohako-hikae (when enabled) + kohako-location + kohako-attachments + kohako-phone-relay + accepted default toolsets."""
    configmap = yaml.safe_load((root / CONFIGMAP).read_text())['data']
    api = yaml.safe_load(configmap['config.yaml'])['platform_toolsets']['api_server']
    deployment = yaml.safe_load((root / DEPLOYMENT).read_text())
    spec = deployment['spec']['template']['spec']
    env = {e['name']: e.get('value') for c in spec['containers'] + spec['initContainers'] for e in c.get('env', [])}
    expected = set(api) - {'search'}
    if env.get('KOHAKO_HIKAE_ENABLED') == 'true':
        expected |= {'kohako-hikae'}
    # BOXP-1198: the always-installed kohako-location plugin adds its read-only tool's toolset.
    expected |= {'kohako-location'}
    # BOXP-1289: the always-installed kohako-attachments plugin adds its read-only tool's toolset.
    expected |= {'kohako-attachments'}
    # BOXP-1304: the always-installed kohako-phone-relay plugin adds its tool's toolset.
    expected |= {'kohako-phone-relay'}
    for entry in accepted(root).values():
        expected |= set(entry['toolsets'])
    return expected


class ToolsetsContractTest(unittest.TestCase):
    def test_bff_lists_follow_hermes(self):
        home, g2 = bff_toolsets(ROOT, HOME), bff_toolsets(ROOT, G2)
        self.assertEqual(home, g2)
        self.assertEqual(home, sorted(set(home)))
        deployment = yaml.safe_load((ROOT / DEPLOYMENT).read_text())
        script = deployment['spec']['template']['spec']['initContainers'][0]['command'][2]
        bootstrap = re.search(r'^\s*API_TOOLS = (\[.*\])$', script, re.M)
        configmap = yaml.safe_load((ROOT / CONFIGMAP).read_text())['data']
        self.assertEqual(json.loads(bootstrap.group(1)), yaml.safe_load(configmap['config.yaml'])['platform_toolsets']['api_server'])
        self.assertEqual(set(home), expected_toolsets(ROOT))
        # Owner policy 2026-12-09 (CD-01): the official mobile connector's toolset is expected, not disabled.
        self.assertIn('mobile_device', home)
        self.assertEqual(len(home), 18)


class CatalogCheckTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.root = self.tmp / 'repo'
        for rel in (CONFIGMAP, DEPLOYMENT, HOME[0], G2[0]):
            (self.root / rel).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(ROOT / rel, self.root / rel)
        self.sources = self.tmp / 'sources'
        self.sources.mkdir()

    def source(self, name, files):
        for rel, text in files.items():
            path = self.sources / name / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text)

    def run_check(self, catalog, write=False):
        path = self.tmp / 'catalog.json'
        path.write_text(catalog if isinstance(catalog, str) else json.dumps(catalog))
        env = dict(os.environ, HERMES_PLUGIN_CATALOG_FILE=str(path), HERMES_PLUGIN_SOURCE_DIR=str(self.sources))
        return subprocess.run(['bb', str(CHECK)] + (['--write'] if write else []),
                              text=True, capture_output=True, env=env, cwd=self.root)

    def snapshot(self):
        return {rel: (self.root / rel).read_text() for rel in (CONFIGMAP, HOME[0], G2[0])}

    def entry(self, name, tier='official', default=True):
        return {'name': name, 'default': default, 'tier': tier, 'repo': 'https://github.com/NousResearch/hermes-official-plugins',
                'sha': '0' * 40, 'subdir': name}

    def test_catalog_all_accepted(self):
        res = self.run_check({'entries': [self.entry(MOBILE), self.entry('other', default=False)]})
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertIn(MOBILE, res.stdout)

    def test_catalog_new_default_fails_without_write(self):
        before = self.snapshot()
        res = self.run_check({'entries': [self.entry(MOBILE), self.entry('new-default')]})
        self.assertNotEqual(res.returncode, 0)
        self.assertIn('new-default', res.stdout + res.stderr)
        self.assertEqual(self.snapshot(), before)

    def test_write_takes_in_new_official_default(self):
        """Rule 13 / example: a new official default X with toolset x_tools is accepted and added to both BFFs."""
        self.source('x-plugin', {
            '__init__.py': 'def register(ctx):\n    ctx.register_tool(name="x_one", toolset="x_tools", handler=h)\n'
                           "    ctx.register_tool(name='x_two', toolset='x_tools', handler=h)\n",
            'tests/test_x.py': 'assert kw["toolset"] == "bogus"\nctx.register_tool(toolset="bogus")\n',
            'README.md': 'toolset="readme_only"\n'})
        catalog = {'entries': [self.entry(MOBILE), self.entry('x-plugin')]}
        before_home = bff_toolsets(self.root, HOME)
        res = self.run_check(catalog, write=True)
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertEqual(accepted(self.root)['x-plugin']['toolsets'], ['x_tools'])
        self.assertEqual(accepted(self.root)[MOBILE]['toolsets'], ['mobile_device'])
        for surface in (HOME, G2):
            self.assertEqual(bff_toolsets(self.root, surface), sorted(set(before_home) | {'x_tools'}))
        # The written tree satisfies the static contract (rule 12a) and the check (rule 12b).
        self.assertEqual(set(bff_toolsets(self.root, HOME)), expected_toolsets(self.root))
        self.assertEqual(self.run_check(catalog).returncode, 0)
        # Everything else in the manifests is unchanged.
        for rel, surface in ((HOME[0], HOME), (G2[0], G2)):
            old = (ROOT / rel).read_text().splitlines()
            new = (self.root / rel).read_text().splitlines()
            self.assertEqual(len(old), len(new))
            self.assertEqual([i for i, (a, b) in enumerate(zip(old, new)) if a != b].__len__(), 1)
        old_cm = yaml.safe_load((ROOT / CONFIGMAP).read_text())['data']
        new_cm = yaml.safe_load((self.root / CONFIGMAP).read_text())['data']
        self.assertEqual({k: v for k, v in old_cm.items() if k != 'default_plugins.json'},
                         {k: v for k, v in new_cm.items() if k != 'default_plugins.json'})
        # A second write changes nothing.
        before = self.snapshot()
        self.assertEqual(self.run_check(catalog, write=True).returncode, 0)
        self.assertEqual(self.snapshot(), before)

    def test_write_default_without_toolsets(self):
        self.source('platform-only', {'__init__.py': 'def register(ctx):\n    ctx.register_platform("p")\n'})
        before_home = bff_toolsets(self.root, HOME)
        res = self.run_check({'entries': [self.entry(MOBILE), self.entry('platform-only')]}, write=True)
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertEqual(accepted(self.root)['platform-only']['toolsets'], [])
        self.assertEqual(bff_toolsets(self.root, HOME), before_home)

    def test_write_refuses_non_official_default(self):
        """A verified-tier (third-party) default is not taken in automatically: the check keeps failing."""
        self.source('third', {'__init__.py': 'ctx.register_tool(toolset="third_tools")\n'})
        before = self.snapshot()
        res = self.run_check({'entries': [self.entry(MOBILE), self.entry('third', tier='verified')]}, write=True)
        self.assertNotEqual(res.returncode, 0)
        self.assertIn('third', res.stdout + res.stderr)
        self.assertEqual(self.snapshot(), before)

    def test_write_fails_on_unreadable_source(self):
        before = self.snapshot()
        res = self.run_check({'entries': [self.entry(MOBILE), self.entry('missing-source')]}, write=True)
        self.assertNotEqual(res.returncode, 0)
        self.assertEqual(self.snapshot(), before)

    def test_catalog_unreadable_fails(self):
        for bad in ('not json', '{"entries": "x"}', '{}'):
            res = self.run_check(bad)
            self.assertNotEqual(res.returncode, 0, bad)


if __name__ == '__main__':
    unittest.main()
