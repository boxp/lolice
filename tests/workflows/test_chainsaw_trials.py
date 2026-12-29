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


class SelectionTest(unittest.TestCase):
    def detect(self, *paths):
        script = WORKFLOW.split('          echo "Changed files:"', 1)[1].split('\n  # 静的ゲート', 1)[0]
        with tempfile.TemporaryDirectory() as d:
            files = Path(d) / 'paths'
            files.write_text('\n'.join(paths) + '\n')
            output = Path(d) / 'output'
            subprocess.run(
                ['bash', '-e', '-c', textwrap.dedent(script).replace('/tmp/changed_files.txt', str(files))],
                cwd=ROOT, env=dict(os.environ, GITHUB_OUTPUT=str(output)),
                capture_output=True, text=True, check=True)
            values = dict(line.split('=', 1) for line in output.read_text().splitlines())
            self.studio_render = values.get('studio_render')
            self.grafana = values.get('grafana')
            return json.loads(values['components']), values['calico_upgrade']

    def test_static_only_and_mixed(self):
        for path in [LIST, 'tests/workflows/test_sd_switch.py']:
            self.assertEqual(self.detect(path), ([], 'false'))
        self.assertEqual(self.detect(LIST, 'argoproj/calico/x', 'argoproj/kube-vip/x'),
                         (['kube-vip'], 'true'))

    def test_studio_is_static_only(self):
        # Studio の描画検査は static-policy だけで走り、kind は起動しない。
        for path in ['argoproj/kohako-studio/x', 'tests/kohako-studio/render-check.py']:
            self.assertEqual(self.detect(path), ([], 'false'))
            self.assertEqual(self.studio_render, 'true')
        self.assertEqual(self.detect('argoproj/kohako-studio/x', 'argoproj/kube-vip/x')[0], ['kube-vip'])
        self.assertEqual(self.studio_render, 'true')
        for path in ['argoproj/kube-vip/x', LIST, 'docs/kohako-studio/x', 'argoproj/kohako-studio-x/y']:
            self.detect(path)
            self.assertEqual(self.studio_render, 'false')

    def test_grafana_is_docker_only(self):
        # Grafana の起動と通知停止の検査は Docker だけで走り、kind は起動しない。
        for path in ['argoproj/prometheus-operator/overlays/grafana.yaml', 'tests/prometheus-operator/run-docker.sh']:
            self.assertEqual(self.detect(path), ([], 'false'))
            self.assertEqual(self.grafana, 'true')
        self.assertEqual(self.detect('argoproj/prometheus-operator/x', 'argoproj/kube-vip/x')[0], ['kube-vip'])
        self.assertEqual(self.grafana, 'true')
        for path in ['argoproj/kube-vip/x', LIST, 'docs/prometheus-operator/x', 'argoproj/prometheus-operator-crd/y']:
            self.detect(path)
            self.assertEqual(self.grafana, 'false')

    def test_removed_suite_is_not_selected(self):
        for suite in ['kohako-studio', 'prometheus-operator']:
            self.assertEqual(self.detect(f'tests/chainsaw/{suite}/chainsaw-test.yaml')[0], [])

    def test_execution_changes(self):
        for path in ['.github/workflows/chainsaw.yaml', 'tests/workflows/require-isolated-kind.sh']:
            components, calico = self.detect(path)
            self.assertIn('argocd', components)
            self.assertEqual(calico, 'true')

    def test_required_checks(self):
        self.assertIn('uses: ./.github/actions/static-tests', WORKFLOW)
        grafana = WORKFLOW.split('\n  grafana-docker:', 1)[1].split('\n  chainsaw:', 1)[0]
        self.assertIn("    if: needs.detect.outputs.grafana == 'true'\n", grafana)
        self.assertIn('        check: [datasource, mute]\n', grafana)
        self.assertIn('run: bash tests/prometheus-operator/run-docker.sh ${{ matrix.check }}\n', grafana)
        self.assertIn('      grafana: ${{ steps.detect.outputs.grafana }}\n', WORKFLOW)
        static = WORKFLOW.split('\n  static-policy:', 1)[1].split('\n  renovate-config-validator:', 1)[0]
        self.assertIn("        if: needs.detect.outputs.studio_render == 'true'\n"
                      '        run: bash tests/kohako-studio/render-check.sh\n', static)
        self.assertIn('      studio_render: ${{ steps.detect.outputs.studio_render }}\n', WORKFLOW)
        self.assertIn('      - static-policy\n', WORKFLOW)
        self.assertIn('      - grafana-docker\n', WORKFLOW)

    def test_docker_adapter_reuses_data_and_mounts_only_on_upgrade(self):
        script = """
            set -eu
            docker() { echo "$*" >> "$WORK/calls"; }
            source tests/prometheus-operator/docker-runtime.sh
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

    def test_grafana_check_failure_prints_logs_and_fails(self):
        # 途中の段階が失敗したら、その段階で止めてログを出し、失敗を返す。
        for phase in ['prepare', 'upgrade']:
            with self.subTest(phase=phase), tempfile.TemporaryDirectory() as d:
                root = Path(d)
                checks = root / 'tests/prometheus-operator'
                checks.mkdir(parents=True)
                (checks / 'run-docker.sh').write_text((ROOT / 'tests/prometheus-operator/run-docker.sh').read_text())
                (checks / 'grafana-datasource-upgrade.sh').write_text(
                    'echo "phase:$1"\n[ "$1" != "$FAIL_PHASE" ]\n')
                docker = root / 'docker'
                docker.write_text('#!/bin/sh\nexit 0\n')
                docker.chmod(0o755)
                result = subprocess.run(
                    ['bash', str(checks / 'run-docker.sh'), 'datasource'], capture_output=True, text=True,
                    env=dict(os.environ, PATH=f'{d}{os.pathsep}{os.environ["PATH"]}', FAIL_PHASE=phase, TMPDIR=d))
                self.assertNotEqual(result.returncode, 0)
                ran = [line for line in result.stdout.splitlines() if line.startswith('phase:')]
                self.assertEqual(ran[-2:], [f'phase:{phase}', 'phase:diagnose'])
                self.assertNotIn('phase:restart', ran)
