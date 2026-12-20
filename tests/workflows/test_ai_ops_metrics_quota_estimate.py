# BOXP-1314: 週枠消費の推定（ai-ops/quota-estimate.prom）を ai-ops-metrics が配信する（tests/workflows の unittest step で実行）。
# ファイルが無い・古いことを隠さず file_present / file_age_seconds で出す（収集の停止を「異常なし」と取り違えない）。
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

path = Path(__file__).resolve().parents[2] / 'argoproj/codex-workspace/ai-ops-metrics/server.py'
spec = importlib.util.spec_from_file_location('ai_ops_metrics_quota_estimate', path)
server = importlib.util.module_from_spec(spec)
spec.loader.exec_module(server)


class QuotaEstimateMetricsTest(unittest.TestCase):
    def get(self, quota_path):
        handler = object.__new__(server.Handler)
        handler.path = '/metrics'
        with patch.object(server, 'PATH', '/nonexistent/metrics.prom'), patch.object(server, 'PREPAID_DIR', ''), \
                patch.object(server, 'SUBSCRIPTION_PATH', ''), patch.object(server, 'TICKETS_DIR', ''), \
                patch.object(server, 'AGENT_AUTH_PATH', ''), patch.object(server, 'WAIT_PATH', ''), \
                patch.object(server, 'OBSIDIAN_GIT_MIRROR_PATH', ''), patch.object(server, 'DELIVERY_PATH', ''), \
                patch.object(server, 'INCIDENTS_DIR', ''), patch.object(server, 'TICKET_RUNS_DIR', ''), \
                patch.object(server, 'QUOTA_ESTIMATE_PATH', quota_path), patch.object(handler, '_send') as send:
            handler.do_GET()
        return send.call_args.args[1].decode()

    def test_served_with_file_health(self):
        with tempfile.TemporaryDirectory() as tmp:
            prom = Path(tmp) / 'quota-estimate.prom'
            prom.write_text('ai_quota_estimate_status{provider="codex",name="primary",status="ok"} 1')
            out = self.get(str(prom))
        self.assertIn('ai_quota_estimate_status{provider="codex",name="primary",status="ok"} 1\n', out)
        self.assertIn('ai_quota_estimate_metrics_file_present 1\n', out)

    def test_missing_file_is_reported_not_hidden(self):
        out = self.get('/nonexistent/quota-estimate.prom')
        self.assertIn('ai_quota_estimate_metrics_file_present 0\n', out)
        self.assertIn('ai_quota_estimate_metrics_file_age_seconds -1\n', out)

    def test_disabled(self):
        self.assertNotIn('ai_quota_estimate', self.get(''))


if __name__ == '__main__':
    unittest.main()
