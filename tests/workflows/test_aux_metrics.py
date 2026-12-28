# BOXP-1459: 補助判定のモデル別メトリクス。期待値は vault Projects/hermes-aux-model-metrics/spec.md §3 の例から取る。
import importlib.util
import json
import re
import shutil
import subprocess
from datetime import datetime, timezone
from pathlib import Path
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
HERMES = ROOT / 'argoproj/hermes-agent/ai-ops-metrics'
CODEX = ROOT / 'argoproj/codex-workspace/ai-ops-metrics'
spec = importlib.util.spec_from_file_location('aux_metrics_t', CODEX / 'aux_metrics.py')
aux = importlib.util.module_from_spec(spec)
spec.loader.exec_module(aux)
NOW = datetime(2026, 12, 27, 12, tzinfo=timezone.utc).timestamp()


def iso(ago):
    return datetime.fromtimestamp(NOW - ago, timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')


def call(ago=60, **kw):
    return dict({'schema': 'ai-aux/v1', 'type': 'call', 'at': iso(ago), 'source': 'production', 'task': 'approval',
                 'provider': 'openai-codex', 'model': 'gpt-6.3-astra', 'outcome': 'success', 'latency_ms': 1000,
                 'fallback': False, 'input_tokens': 300, 'output_tokens': 2}, **kw)


def verdict(v, expected=None, **kw):
    return dict({'schema': 'ai-aux/v1', 'type': 'verdict', 'at': iso(60), 'source': 'shadow', 'task': 'approval',
                 'provider': 'typesafe', 'model': 'jev-1.16.0', 'verdict': v, 'expected': expected,
                 'dataset': 'd1' if expected else None}, **kw)


class AuxMetricsTest(unittest.TestCase):
    def series(self, *records, raw='', since=None):
        with tempfile.TemporaryDirectory() as tmp:
            Path(tmp, 'events-2026-12-27.jsonl').write_text(''.join(json.dumps(r) + '\n' for r in records) + raw)
            if since:
                Path(tmp, 'recording-since').write_text(since)
            text = aux.metrics(tmp, NOW).decode()
        out = {}
        for line in text.splitlines():
            if not line.startswith('#'):
                name, value = line.rsplit(' ', 1)
                self.assertNotIn(name, out)
                out[name] = float(value)
        return out

    def get(self, series, name, **want):
        found = [v for k, v in series.items() if k.split('{')[0] == name and all(f'{a}="{b}"' in k for a, b in want.items())]
        self.assertLessEqual(len(found), 1, (name, want))
        return found[0] if found else None

    def test_percentiles_and_outcomes(self):
        s = self.series(call(), call(latency_ms=3000), call(outcome='error', latency_ms=9000), call(outcome='timeout', latency_ms=30000))
        self.assertEqual(self.get(s, 'ai_aux_calls', window='24h', outcome='success'), 2)
        self.assertEqual(self.get(s, 'ai_aux_calls', window='24h', outcome='error'), 1)
        self.assertEqual(self.get(s, 'ai_aux_calls', window='24h', outcome='timeout'), 1)
        self.assertEqual(self.get(s, 'ai_aux_latency_seconds', window='24h', quantile='0.5'), 1)
        self.assertEqual(self.get(s, 'ai_aux_latency_seconds', window='24h', quantile='0.95'), 3)

    def test_missing_usage_is_not_zero_tokens(self):
        s = self.series(call(input_tokens=None, output_tokens=None))
        self.assertEqual(self.get(s, 'ai_aux_calls_without_usage', window='24h', kind='input'), 1)
        self.assertIsNone(self.get(s, 'ai_aux_tokens', window='24h', kind='input'))

    def test_missing_output_usage_is_counted_apart_from_input(self):
        s = self.series(call(), call(output_tokens=None))
        self.assertEqual(self.get(s, 'ai_aux_calls_without_usage', window='24h', kind='input'), 0)
        self.assertEqual(self.get(s, 'ai_aux_calls_without_usage', window='24h', kind='output'), 1)

    def test_series_limit_keeps_the_most_recent_models(self):
        old = [call(ago=40 * 86400, model=f'a{i:02}') for i in range(40)]
        s = self.series(*old, call(provider='typesafe', model='jev-1.16.0'))
        self.assertEqual(self.get(s, 'ai_aux_calls', window='24h', model='jev-1.16.0', outcome='success'), 1)
        self.assertEqual(s['ai_aux_series_truncated'], 1)
        self.assertEqual(self.series(call())['ai_aux_series_truncated'], 0)

    def test_quiet_window_has_zero_calls_but_no_latency_tokens_or_cost(self):
        s = self.series(call(ago=3 * 86400, provider='typesafe', model='jev-1.16.0', input_tokens=1000000))
        self.assertEqual(self.get(s, 'ai_aux_calls', window='24h', outcome='success'), 0)
        for name in ('ai_aux_latency_seconds', 'ai_aux_tokens', 'ai_aux_estimated_units', 'ai_aux_calls_without_usage'):
            self.assertFalse([k for k in s if k.startswith(name + '{') and 'window="24h"' in k], name)
        self.assertAlmostEqual(self.get(s, 'ai_aux_estimated_units', window='7d', unit='usd', basis='estimated'), 0.021)

    def test_never_called_candidate_has_state_only(self):
        s = self.series(call())
        self.assertEqual(self.get(s, 'ai_aux_candidate_state', model='clef-2', state='no_calls'), 1)
        self.assertEqual(self.get(s, 'ai_aux_candidate_state', model='gpt-6.3-astra', state='recorded'), 1)
        self.assertFalse([k for k in s if k.startswith('ai_aux_calls{') and 'clef-2' in k])

    def test_probe_is_not_a_trial(self):
        s = self.series(call(source='probe', provider='typesafe', model='jev-1.16.0'),
                        call(source='shadow', task='ci_decision', provider='cloudflare-workers-ai', model='clef-2'))
        self.assertEqual(self.get(s, 'ai_aux_candidate_state', model='clef-2', state='no_calls'), 1)
        self.assertEqual(self.get(s, 'ai_aux_candidate_state', model='jev-1.16.0', state='no_calls'), 1)

    def test_clef_neurons_and_fallback(self):
        s = self.series(call(provider='cloudflare-workers-ai', model='clef-2', input_tokens=1000000, fallback=True))
        self.assertEqual(self.get(s, 'ai_aux_estimated_units', window='24h', unit='neurons'), 21818)
        self.assertEqual(self.get(s, 'ai_aux_fallback_calls', window='24h'), 1)

    def test_subscription_model_has_no_per_model_cost(self):
        self.assertFalse([k for k in self.series(call()) if k.startswith('ai_aux_estimated_units{')])

    def test_labelled_verdicts(self):
        s = self.series(verdict('approve', 'deny'), verdict('deny', 'approve'), verdict('escalate', 'escalate'), verdict('approve'))
        self.assertEqual(self.get(s, 'ai_aux_labelled_verdicts', window='24h', expected='deny', verdict='approve'), 1)
        self.assertEqual(self.get(s, 'ai_aux_labelled_verdicts', window='24h', expected='approve', verdict='deny'), 1)
        self.assertEqual(self.get(s, 'ai_aux_labelled_verdicts', window='24h', expected='approve', verdict='approve'), 0)
        self.assertEqual(self.get(s, 'ai_aux_verdicts', window='24h', verdict='approve'), 2)

    def test_bad_lines_are_reported_and_skipped(self):
        s = self.series(call(), call(outcome='great'), call(model='a"b'), raw='{broken\n{"unfinished')
        self.assertEqual(s['ai_aux_ledger_invalid_lines'], 3)
        self.assertEqual(self.get(s, 'ai_aux_calls', window='24h', outcome='success'), 1)

    def test_unread_line_leaves_an_unseen_candidate_unknown(self):
        s = self.series(call(), raw='{broken\n')
        self.assertEqual(self.get(s, 'ai_aux_candidate_state', model='clef-2', state='unknown'), 1)
        self.assertEqual(self.get(s, 'ai_aux_candidate_state', model='gpt-6.3-astra', state='recorded'), 1)
        self.assertIsNone(self.get(s, 'ai_aux_candidate_state', state='no_calls'))

    def test_missing_ledger_is_unreadable(self):
        text = aux.metrics('/nonexistent', NOW).decode()
        self.assertIn('ai_aux_ledger_readable 0\n', text)
        self.assertEqual(len(re.findall(r'^ai_aux_candidate_state\{.*state="unknown"\} 1$', text, re.M)), 3)
        self.assertNotIn('no_calls', text)

    def test_recording_since(self):
        self.assertEqual(self.series(since='2026-12-27T00:00:00Z')['ai_aux_recording_since_timestamp_seconds'], NOW - 43200)

    def test_both_copies_are_identical(self):
        self.assertEqual((HERMES / 'aux_metrics.py').read_bytes(), (CODEX / 'aux_metrics.py').read_bytes())

    def test_both_servers_serve_the_ledger(self):
        for directory in (HERMES, CODEX):
            text = (directory / 'server.py').read_text()
            self.assertIn('aux_metrics.cached(AUX_LEDGER_DIR)', text)
            self.assertIn('ai-ops-metrics/aux_metrics.py', (directory.parent / 'kustomization.yaml').read_text())

    @unittest.skipUnless(shutil.which('bb'), 'bb is not installed')
    def test_dashboard_is_generated_and_uses_exported_series(self):
        committed = (ROOT / 'argoproj/prometheus-operator/dashboards/hermes-aux-models.json').read_text()
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(['bb', str(ROOT / 'scripts/hermes-aux-models-dashboard/generate.bb'), tmp + '/d.json'], check=True)
            self.assertEqual(Path(tmp, 'd.json').read_text(), committed)
        exported = {l.split()[2] for l in aux.metrics('/nonexistent', NOW).decode().splitlines() if l.startswith('# TYPE')}
        used = {w for p in json.loads(committed)['panels'] for t in p.get('targets', []) for w in re.findall(r'ai_aux_\w+', t['expr'])}
        self.assertTrue(used)
        self.assertEqual(used - exported, set())


if __name__ == '__main__':
    unittest.main()
