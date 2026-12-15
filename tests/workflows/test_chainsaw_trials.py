"""Run the actual detect step against representative PR file lists."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = (ROOT / '.github/workflows/chainsaw.yaml').read_text()
LIST = '.github/actions/static-tests/action.yml'


class TrialTest(unittest.TestCase):
    def detect(self, *paths):
        script = WORKFLOW.split('          echo "Changed files:"', 1)[1].split('\n  # 静的ゲート', 1)[0]
        with tempfile.TemporaryDirectory() as d:
            files = Path(d) / 'paths'
            files.write_text('\n'.join(paths) + '\n')
            output = Path(d) / 'output'
            result = subprocess.run(
                ['bash', '-e', '-c', textwrap.dedent(script).replace('/tmp/changed_files.txt', str(files))],
                cwd=ROOT, env=dict(os.environ, GITHUB_OUTPUT=str(output)),
                capture_output=True, text=True, check=True)
            values = dict(line.split('=', 1) for line in output.read_text().splitlines())
            return json.loads(values['components']), values['calico_upgrade'], result.stdout + result.stderr

    def test_static_only_and_mixed(self):
        for path in [LIST, 'tests/workflows/test_sd_switch.py']:
            components, calico, log = self.detect(path)
            self.assertEqual((components, calico), ([], 'false'))
            self.assertIn('BOXP-1274', log)
        self.assertEqual(self.detect(LIST, 'argoproj/calico/x', 'argoproj/kohako-studio/x')[:2],
                         (['kohako-studio'], 'true'))

    def test_execution_changes(self):
        for path in ['.github/workflows/chainsaw.yaml', 'tests/workflows/require-isolated-kind.sh']:
            components, calico, _ = self.detect(path)
            self.assertIn('argocd', components)
            self.assertEqual(calico, 'true')

    def test_required_trials(self):
        self.assertIn('uses: ./.github/actions/static-tests', WORKFLOW)
        for component, script in [('kohako-studio', 'run-static'), ('prometheus-operator', 'run-docker')]:
            self.assertIn(f"contains(fromJSON(needs.detect.outputs.components), '{component}')", WORKFLOW)
            self.assertIn(f'bash tests/chainsaw/{component}/{script}.sh', WORKFLOW)
        self.assertIn('      - grafana-docker\n', WORKFLOW)

    def test_docker_adapter_reuses_data_and_mounts_only_on_upgrade(self):
        script = """
            set -eu
            docker() { echo "$*" >> "$WORK/calls"; }
            source tests/chainsaw/prometheus-operator/docker-adapter.sh
            GRAFANA_NETWORK=ci GRAFANA_CONTAINER=grafana GRAFANA_DATA=volume
            GRAFANA_TEST_KIND=datasource ADMIN_PASSWORD=test
            echo grafana:test > "$WORK/image"
            echo 'apiVersion: 1' > "$WORK/datasources.yaml"
            apply_fixture
            apply_fixture with-provisioning
        """
        with tempfile.TemporaryDirectory() as d:
            subprocess.run(['bash', '-c', script], cwd=ROOT, check=True, env=dict(os.environ, WORK=d))
            runs = [line for line in (Path(d) / 'calls').read_text().splitlines() if line.startswith('run ')]
            self.assertEqual(len(runs), 2)
            for run in runs:
                self.assertIn('volume:/var/lib/grafana', run)
                self.assertTrue(run.endswith('grafana:test'))
            self.assertNotIn('/etc/grafana/provisioning', runs[0])
            self.assertIn('/etc/grafana/provisioning/datasources:ro', runs[1])
