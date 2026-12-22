"""BOXP-1317: the boxp-prompt-cache plugin is installed, enabled and switched on as the spec says
(vault Projects/hermes-webhook-prompt-cache/spec.md: the switches are the gateway container's
BOXP_WEBHOOK_SHARED_PROMPT_CACHE and BOXP_WEBHOOK_SKILL_AS_DEVELOPER, exactly "true" to act, "false" to roll back)."""
from pathlib import Path
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
APP = ROOT / 'argoproj/hermes-agent'
NAME = 'boxp-prompt-cache'
SWITCHES = ('BOXP_WEBHOOK_SHARED_PROMPT_CACHE', 'BOXP_WEBHOOK_SKILL_AS_DEVELOPER')


class PromptCacheWiringTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.deployment = next(d for d in yaml.safe_load_all((APP / 'deployment.yaml').read_text())
                              if d and d.get('kind') == 'Deployment')
        cls.pod = cls.deployment['spec']['template']['spec']
        cls.kustomization = yaml.safe_load((APP / 'kustomization.yaml').read_text())

    def test_switch_is_on_for_the_gateway_only(self):
        gateway = next(c for c in self.pod['containers'] if c['name'] == 'hermes-agent')
        env = {e['name']: e.get('value') for e in gateway.get('env', [])}
        for switch in SWITCHES:
            self.assertEqual(env.get(switch), 'true', switch)
        for container in self.pod['containers'] + self.pod.get('initContainers', []):
            if container['name'] != 'hermes-agent':
                names = [e['name'] for e in container.get('env', [])]
                for switch in SWITCHES:
                    self.assertNotIn(switch, names, container['name'])

    def test_configmap_carries_exactly_the_plugin_files(self):
        gen = next(g for g in self.kustomization['configMapGenerator']
                   if g['name'] == f'hermes-agent-{NAME}-plugin')
        self.assertEqual(sorted(gen['files']), [f'plugins/{NAME}/__init__.py', f'plugins/{NAME}/plugin.yaml'])
        for f in gen['files']:
            self.assertTrue((APP / f).is_file(), f)

    def test_bootstrap_installs_and_enables_it(self):
        volumes = {v['name']: v for v in self.pod['volumes']}
        self.assertEqual(volumes[f'{NAME}-plugin']['configMap']['name'], f'hermes-agent-{NAME}-plugin')
        boot = next(c for c in self.pod['initContainers'] if c['name'] == 'bootstrap-config')
        mounts = {m['name']: m for m in boot['volumeMounts']}
        self.assertEqual(mounts[f'{NAME}-plugin']['mountPath'], f'/bootstrap-plugins/{NAME}')
        self.assertTrue(mounts[f'{NAME}-plugin'].get('readOnly'))
        script = '\n'.join(boot.get('command', []) + boot.get('args', []))
        self.assertIn(f'cp /bootstrap-plugins/{NAME}/plugin.yaml /bootstrap-plugins/{NAME}/__init__.py', script)
        self.assertIn(f'("{NAME}", "BOXP-1317:', script)


if __name__ == '__main__':
    unittest.main()
