"""BOXP-816: codex-workspace prefers golyat-4 and can still be placed on another node.

Expected results come from the placement rule in argoproj/codex-workspace/README.md
("Node placement"), not from the manifest: golyat-4 is a preference only, every
amd64 node stays eligible, and nothing pins the Pod to one node.
"""
from pathlib import Path
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
DEPLOYMENT = ROOT / 'argoproj/codex-workspace/deployment.yaml'
HOSTNAME = 'kubernetes.io/hostname'
PREFERRED_NODE = 'golyat-4'


def pod_spec():
    return yaml.safe_load(DEPLOYMENT.read_text())['spec']['template']['spec']


class NodePlacementTest(unittest.TestCase):
    def test_golyat_4_is_preferred_with_the_highest_weight(self):
        node_affinity = (pod_spec().get('affinity') or {}).get('nodeAffinity') or {}
        preferred = node_affinity.get('preferredDuringSchedulingIgnoredDuringExecution') or []
        self.assertEqual(len(preferred), 1)
        self.assertEqual(preferred[0]['weight'], 100)
        self.assertEqual(preferred[0]['preference'], {'matchExpressions': [
            {'key': HOSTNAME, 'operator': 'In', 'values': [PREFERRED_NODE]}]})

    def test_no_rule_makes_one_node_mandatory(self):
        spec = pod_spec()
        self.assertNotIn('nodeName', spec)
        # The only hard rule is the architecture, as before this change.
        self.assertEqual(spec.get('nodeSelector'), {'kubernetes.io/arch': 'amd64'})
        node_affinity = (spec.get('affinity') or {}).get('nodeAffinity') or {}
        self.assertNotIn('requiredDuringSchedulingIgnoredDuringExecution', node_affinity)

    def test_no_other_placement_rule_is_added(self):
        spec = pod_spec()
        self.assertEqual(set(spec.get('affinity') or {}), {'nodeAffinity'})
        for key in ('tolerations', 'topologySpreadConstraints', 'priorityClassName', 'schedulerName'):
            self.assertNotIn(key, spec)


if __name__ == '__main__':
    unittest.main()
