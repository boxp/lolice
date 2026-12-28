"""Guard the External Secrets Application against the CRD annotation limit.

ESO chart 0.20.4 and later ship ``secretstores`` / ``clustersecretstores``
CRDs larger than 256 KiB. Argo CD's default client-side apply stores the whole
manifest in ``kubectl.kubernetes.io/last-applied-configuration`` and fails with
``metadata.annotations: Too long: may not be more than 262144 bytes``.
Upstream requires Server-Side Apply (BOXP-256). This test fails closed when the
Application drops that sync option, which no kind-based chart install detects
because Helm never writes the last-applied annotation.

Requires Mike Farah yq v4 on PATH, as the workflow's preparation steps do.
"""
from pathlib import Path
import shutil
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[2]
APPLICATION = ROOT / 'argoproj/external-secrets-operator/application.yaml'
# Kubernetes rejects annotations whose total size exceeds this many bytes.
ANNOTATION_LIMIT = 262144
# First chart version whose SecretStore CRDs exceed the limit (294,659 B).
FIRST_OVERSIZED_CHART = (0, 20, 4)


def yq(expression, path=APPLICATION):
    binary = shutil.which('yq')
    if binary is None:
        raise RuntimeError('Mike Farah yq v4 is required on PATH; this guard must not be skipped')
    result = subprocess.run([binary, '-r', expression, str(path)],
                            capture_output=True, text=True, check=True)
    return result.stdout.strip()


class EsoApplicationSyncOptionsTest(unittest.TestCase):
    def test_chart_version_is_fixed(self):
        version = yq('.spec.sources[] | select(.chart == "external-secrets") | .targetRevision')
        self.assertRegex(version, r'^\d+\.\d+\.\d+$')

    def test_oversized_crd_chart_uses_server_side_apply(self):
        version = yq('.spec.sources[] | select(.chart == "external-secrets") | .targetRevision')
        parsed = tuple(int(part) for part in version.split('.'))
        if parsed < FIRST_OVERSIZED_CHART:
            self.skipTest(f'chart {version} predates the oversized CRDs')
        options = yq('.spec.syncPolicy.syncOptions // [] | .[]').splitlines()
        self.assertIn('ServerSideApply=true', options,
                      f'ESO chart {version} ships CRDs over {ANNOTATION_LIMIT} bytes; '
                      'Argo CD must apply them with ServerSideApply=true')

    def test_k8s_external_secret_avoids_server_side_apply(self):
        # 本番の実体は managedFields に v1beta1 が残り、3.0.0 の CRD では SSA できない (BOXP-1423)。
        options = yq('.metadata.annotations["argocd.argoproj.io/sync-options"]',
                     ROOT / 'argoproj/k8s/external-secret.yaml')
        self.assertIn('ServerSideApply=false', options.split(','))

    def test_apps_with_stale_managed_fields_disable_server_side_diff(self):
        # 比較方式はアプリ単位でしか選べず、SSA のアプリは既定で server-side diff になる。
        # v1beta1 が残る ExternalSecret の dry-run が失敗し、アプリ全体が Unknown になる (BOXP-1423)。
        for app in ('k8s', 'longhorn'):
            with self.subTest(app=app):
                options = yq('.metadata.annotations["argocd.argoproj.io/compare-options"]',
                             ROOT / f'argoproj/{app}/application.yaml')
                self.assertIn('ServerSideDiff=false', options.split(','))
