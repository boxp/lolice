#!/usr/bin/env python3
"""Requires PyYAML and kustomize; run from repository root."""
import subprocess
import tempfile
from pathlib import Path
import unittest
import yaml


def render(path):
    return list(yaml.safe_load_all(subprocess.check_output(['kustomize', 'build', path], text=True)))


def get(items, kind, name):
    return next((x for x in items if x and x['kind'] == kind and x['metadata']['name'] == name), None)


class HaasTest(unittest.TestCase):
    def test_deployment_and_access(self):
        items = render('argoproj/even-g2-lab')
        self.assertIsNotNone(get(items, 'Deployment', 'kohako-stt'))
        deployment = get(items, 'Deployment', 'kohako-stt-haas')
        self.assertIsNotNone(deployment)
        self.assertEqual(deployment['spec']['replicas'], 1)
        pod = deployment['spec']['template']['spec']
        self.assertEqual(pod['nodeSelector']['kubernetes.io/arch'], 'amd64')
        container = pod['containers'][0]
        self.assertEqual(container['resources']['limits']['cpu'], '2')
        self.assertEqual(container['resources']['limits']['memory'], '2Gi')
        service = get(items, 'Service', 'kohako-stt-haas')
        self.assertEqual(service['spec']['type'], 'ClusterIP')
        policy = get(items, 'NetworkPolicy', 'kohako-stt-haas-network-policy')['spec']
        self.assertEqual(policy['selector'], "app == 'kohako-stt-haas'")
        self.assertIn('Ingress', policy['types'])
        self.assertEqual(policy['ingress'], [
            {'action': 'Allow', 'protocol': 'TCP', 'source': {'namespaceSelector': "kubernetes.io/metadata.name == 'even-g2-lab'", 'selector': "app == 'even-g2-main'"}, 'destination': {'ports': [8080]}},
            {'action': 'Allow', 'protocol': 'TCP', 'source': {'namespaceSelector': "kubernetes.io/metadata.name == 'kohako-studio'", 'selector': "app == 'kohako-studio' && component == 'bff'"}, 'destination': {'ports': [8080]}},
        ])

    def test_verifier_removed_and_whisper_unchanged(self):
        studio = render('argoproj/kohako-studio')
        self.assertFalse(any(obj and obj['metadata']['name'].startswith('kohako-haas-verify')
                             for obj in studio))
        checked = set()
        for app in [studio, render('argoproj/even-g2-lab')]:
            for obj in app:
                if obj and obj['kind'] == 'Deployment' and obj['metadata']['name'] in ('kohako-studio-bff','even-g2-main'):
                    checked.add(obj['metadata']['name'])
                    urls = [e['value'] for c in obj['spec']['template']['spec']['containers']
                            for e in c.get('env', []) if e['name'] == 'KOHAKO_STT_URL']
                    self.assertEqual(urls, ['http://kohako-stt.even-g2-lab.svc.cluster.local:8080'])
                    containers = obj['spec']['template']['spec']['containers']
                    targets = [(c['name'], e.get('value')) for c in containers
                               for e in c.get('env', []) if e['name'] == 'KOHAKO_HAAS_URL']
                    bff = 'kohako-bff' if obj['metadata']['name'] == 'even-g2-main' else 'bff'
                    self.assertEqual(targets, [(bff, 'http://kohako-stt-haas.even-g2-lab.svc.cluster.local:8080')])
                    if obj['metadata']['name'] == 'even-g2-main':
                        self.assertNotIn('KOHAKO_STT_PARTIAL', [e['name'] for c in containers
                                                               for e in c.get('env', [])])

        self.assertEqual(checked, {'kohako-studio-bff', 'even-g2-main'})

    def test_haas_egress_is_scoped(self):
        for path, name in [('argoproj/even-g2-lab', 'even-g2-main-network-policy'), ('argoproj/kohako-studio', 'kohako-studio-bff')]:
            policy = get(render(path), 'NetworkPolicy', name)['spec']
            rules = [r for r in policy['egress'] if r['destination'].get('selector') == "app == 'kohako-stt-haas'"]
            self.assertEqual(rules, [{'action': 'Allow', 'protocol': 'TCP', 'source': {}, 'destination': {'selector': "app == 'kohako-stt-haas'", 'namespaceSelector': "kubernetes.io/metadata.name == 'even-g2-lab'", 'ports': [8080]}}])

    def test_bad_artifact_digest_cannot_publish_file(self):
        pod = get(render('argoproj/even-g2-lab'), 'Deployment', 'kohako-stt-haas')['spec']['template']['spec']
        script = pod['initContainers'][0]['args'][0]
        # Execute the actual fetch function against a harmless local fixture.
        namespace = {}
        exec(script.split("fetch('https://github.com/")[0], namespace)
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / 'source'
            target = Path(tmp) / 'target'
            source.write_bytes(b'not the expected artifact')
            with self.assertRaisesRegex(ValueError, 'checksum mismatch'):
                namespace['fetch'](source.as_uri(), str(target), '0' * 64)
            self.assertFalse(target.exists())
        container = pod['containers'][0]
        self.assertIn('>/dev/null 2>&1', container['command'][-1])
        self.assertTrue(container['volumeMounts'][0]['readOnly'])

if __name__ == '__main__':
    unittest.main()
