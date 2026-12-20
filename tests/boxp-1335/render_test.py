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
        rules = policy['ingress']
        self.assertEqual(len(rules), 1)
        rule = rules[0]
        self.assertEqual(rule['source'], {
            'selector': "app == 'kohako-studio' && component == 'haas-verify'",
            'namespaceSelector': "kubernetes.io/metadata.name == 'kohako-studio'",
        })
        self.assertEqual((rule['action'], rule['protocol'], rule['destination']['ports']), ('Allow', 'TCP', [8080]))

    def test_isolated_verifier(self):
        studio = render('argoproj/kohako-studio')
        name = 'kohako-haas-verify'
        pod = get(studio, 'Deployment', name)['spec']['template']
        labels = pod['metadata']['labels']
        self.assertEqual(labels, {'app':'kohako-studio', 'component':'haas-verify'})
        self.assertEqual(pod['spec']['serviceAccountName'], 'kohako-studio')
        self.assertEqual(get(studio, 'Service', name)['spec']['selector'], labels)
        for service in [s for s in studio if s and s['kind'] == 'Service' and s['metadata']['name'] != name]:
            self.assertFalse(service['spec']['selector'].items() <= labels.items())
        policy = get(studio, 'NetworkPolicy', name)['spec']
        self.assertEqual(len(policy['ingress']), 1)
        self.assertEqual(policy['ingress'][0]['source'], {
            'selector': "app == 'codex-workspace'",
            'namespaceSelector': "kubernetes.io/metadata.name == 'codex-workspace'",
        })
        self.assertTrue(any(r['destination'].get('selector') == "app == 'kohako-stt-haas'"
                            and r['destination']['ports'] == [8080] for r in policy['egress']))
        for app in [studio, render('argoproj/even-g2-lab')]:
            for obj in app:
                if obj and obj['kind'] == 'Deployment' and obj['metadata']['name'] in ('kohako-studio-bff','even-g2-main'):
                    urls = [e['value'] for c in obj['spec']['template']['spec']['containers']
                            for e in c.get('env', []) if e['name'] == 'KOHAKO_STT_URL']
                    self.assertEqual(urls, ['http://kohako-stt.even-g2-lab.svc.cluster.local:8080'])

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
