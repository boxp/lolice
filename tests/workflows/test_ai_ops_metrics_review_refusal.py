# BOXP-1156: 必須レビューの安全判定停止（provider-refusal）のモデル別計数。
# 期待値は vault Projects/codex-review-refusal-monitoring/spec.md の「例」から取る。PR・票はすべて架空。
import importlib.util
import json
import os
from pathlib import Path
import tempfile
import time
import unittest
from unittest import mock

path = Path(__file__).resolve().parents[2] / 'argoproj/codex-workspace/ai-ops-metrics/server.py'
spec = importlib.util.spec_from_file_location('ai_ops_metrics_review_refusal', path)
server = importlib.util.module_from_spec(spec)
spec.loader.exec_module(server)

HOUR = 3600


def iso(t):
    return time.strftime('%Y-%m-%dT%H:%M:%S', time.gmtime(t)) + '.123456789Z'


class ReviewRefusalTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.runs = Path(tmp.name) / 'runs'
        self.runs.mkdir()
        self.now = int(time.time())
        self.n = 0

    def rec(self, pr, ago_hours=1, exit_code=0, code=None, model='gpt-test-a', ticket='BOXP-9001', extra=None):
        self.n += 1
        d = self.runs / ticket / f'run-{self.n}'
        d.mkdir(parents=True)
        row = {'schema': 'codex-review-usage/v0', 'pr_url': f'https://github.com/example/repo/pull/{pr}',
               'exit_code': exit_code, 'recorded_at': iso(self.now - ago_hours * HOUR)}
        if model is not None:
            row['model'] = model
        if code is not None:
            row['review_failure_code'] = code
        if extra:
            row.update(extra)
        f = d / f'codex-review-example__repo-{pr}-usage.jsonl'
        with f.open('a') as fh:
            fh.write(json.dumps(row) + '\n')
        return f

    def output(self):
        return server.review_refusal_metrics(str(self.runs), self.now).decode()

    def value(self, out, series):
        for line in out.splitlines():
            if line.startswith(series + ' '):
                return float(line.split(' ', 1)[1])
        self.fail(f'{series} not in output:\n{out}')

    def attempts(self, out, model, result, window='24h'):
        return self.value(out, f'codex_review_attempts{{model="{model}",result="{result}",window="{window}"}}')

    def prs(self, out, model, window='24h'):
        return self.value(out, f'codex_review_provider_refusal_prs{{model="{model}",window="{window}"}}')

    def test_example1_counts_by_result(self):
        self.rec(1, exit_code=1, code='cyber_policy')
        self.rec(2)
        self.rec(2)
        out = self.output()
        self.assertEqual(self.attempts(out, 'gpt-test-a', 'ok'), 2)
        self.assertEqual(self.attempts(out, 'gpt-test-a', 'provider_refusal'), 1)
        self.assertEqual(self.attempts(out, 'gpt-test-a', 'other_failure'), 0)
        self.assertEqual(self.prs(out, 'gpt-test-a'), 1)
        self.assertEqual(self.value(out, 'codex_review_usage_scan_ok'), 1)

    def test_example2_same_pr_counts_once(self):
        self.rec(1, exit_code=1, code='cyber_policy')
        self.rec(1, exit_code=1, code='cyber_policy')
        out = self.output()
        self.assertEqual(self.attempts(out, 'gpt-test-a', 'provider_refusal'), 2)
        self.assertEqual(self.prs(out, 'gpt-test-a'), 1)

    def test_example3_two_prs_any_refusal_code(self):
        self.rec(1, exit_code=1, code='cyber_policy')
        self.rec(2, exit_code=1, code='bio_policy')
        self.rec(3, exit_code=1, code='misalignment_policy_violation')
        out = self.output()
        self.assertEqual(self.prs(out, 'gpt-test-a'), 3)

    def test_example4_counted_per_model(self):
        self.rec(1, exit_code=1, code='cyber_policy', model='gpt-test-a')
        self.rec(2, exit_code=1, code='cyber_policy', model='gpt-test-b')
        out = self.output()
        self.assertEqual(self.prs(out, 'gpt-test-a'), 1)
        self.assertEqual(self.prs(out, 'gpt-test-b'), 1)

    def test_example5_windows(self):
        self.rec(1, ago_hours=25, exit_code=1, code='cyber_policy')
        self.rec(2, ago_hours=1, exit_code=1, code='cyber_policy')
        self.rec(3, ago_hours=24 * 7 + 1, exit_code=1, code='cyber_policy')
        out = self.output()
        self.assertEqual(self.prs(out, 'gpt-test-a', '24h'), 1)
        self.assertEqual(self.prs(out, 'gpt-test-a', '7d'), 2)
        self.assertEqual(self.attempts(out, 'gpt-test-a', 'provider_refusal', '7d'), 2)

    def test_example6_missing_model_and_code_is_not_refusal(self):
        self.rec(1, exit_code=1, model=None)
        out = self.output()
        self.assertEqual(self.attempts(out, 'unknown', 'other_failure'), 1)
        self.assertEqual(self.attempts(out, 'unknown', 'provider_refusal'), 0)
        self.assertEqual(self.prs(out, 'unknown'), 0)

    def test_example7_other_codes_are_other_failure(self):
        self.rec(1, exit_code=1, code='server_overloaded')
        self.rec(2, exit_code=1, code='input_too_large')
        out = self.output()
        self.assertEqual(self.attempts(out, 'gpt-test-a', 'other_failure'), 2)
        self.assertEqual(self.prs(out, 'gpt-test-a'), 0)

    def test_example8_invalid_lines_are_counted_and_skipped(self):
        f = self.rec(1, exit_code=1, code='cyber_policy')
        with f.open('a') as fh:
            fh.write('{not json\n')
            fh.write(json.dumps({'pr_url': 'x', 'exit_code': 0, 'model': 'gpt-test-a'}) + '\n')
            fh.write(json.dumps({'pr_url': 'x', 'exit_code': 0, 'recorded_at': iso(self.now + 3600)}) + '\n')
        out = self.output()
        self.assertEqual(self.value(out, 'codex_review_usage_invalid_lines'), 3)
        self.assertEqual(self.attempts(out, 'gpt-test-a', 'provider_refusal'), 1)

    def test_example9_unreadable_runs_dir(self):
        out = server.review_refusal_metrics(str(self.runs / 'missing'), self.now).decode()
        self.assertEqual(self.value(out, 'codex_review_usage_scan_ok'), 0)
        self.assertNotIn('codex_review_attempts{', out)

    def test_example11_invalid_model_label(self):
        self.rec(1, model='gpt 6/"x"')
        self.rec(2, model='')
        out = self.output()
        self.assertEqual(self.attempts(out, 'invalid', 'ok'), 1)
        self.assertEqual(self.attempts(out, 'unknown', 'ok'), 1)

    def test_no_pr_or_ticket_or_body_in_output(self):
        self.rec(4242, exit_code=1, code='cyber_policy', ticket='BOXP-777', extra={'thread_id': 'secret-thread'})
        out = self.output()
        for needle in ('4242', 'github.com', 'BOXP-777', 'secret-thread', 'example'):
            self.assertNotIn(needle, out)
        self.assertGreater(self.value(out, 'codex_review_usage_generated_timestamp_seconds'), 0)

    def test_non_ticket_dirs_and_other_files_ignored(self):
        self.rec(1, exit_code=1, code='cyber_policy', ticket='test-workspace')
        d = self.runs / 'BOXP-9002' / 'run-x'
        d.mkdir(parents=True)
        (d / 'events.jsonl').write_text(json.dumps({'exit_code': 1, 'review_failure_code': 'cyber_policy',
                                                    'recorded_at': iso(self.now), 'pr_url': 'p'}) + '\n')
        out = self.output()
        self.assertNotIn('codex_review_attempts{', out)

    def test_old_files_are_not_read(self):
        f = self.rec(1, exit_code=1, code='cyber_policy')
        old = self.now - 9 * 24 * HOUR
        os.utime(f, (old, old))
        out = self.output()
        self.assertNotIn('codex_review_attempts{', out)

    def test_model_cardinality_is_capped(self):
        for i in range(server.REVIEW_MODEL_LIMIT + 3):
            self.rec(i, model=f'gpt-test-{i:02d}')
        out = self.output()
        self.assertEqual(self.value(out, 'codex_review_usage_models_truncated'), 1)
        self.assertEqual(self.attempts(out, 'other', 'ok'), 3)

    def failing_open(self, target, exc):
        real = open

        def fake(path, *a, **kw):
            if str(path) == str(target):
                raise exc
            return real(path, *a, **kw)
        return mock.patch.object(server, 'open', fake, create=True)

    def failing_scandir(self, target, exc):
        real = os.scandir

        def fake(path):
            if str(path) == str(target):
                raise exc
            return real(path)
        return mock.patch.object(server.os, 'scandir', fake)

    def test_example12_unreadable_file_or_run_dir_sets_scan_not_ok(self):
        self.rec(1, exit_code=1, code='cyber_policy')
        bad = self.rec(2, exit_code=1, code='cyber_policy')
        with self.failing_open(bad, PermissionError(13, 'denied')):
            out = self.output()
        self.assertEqual(self.value(out, 'codex_review_usage_scan_ok'), 0)
        self.assertEqual(self.attempts(out, 'gpt-test-a', 'provider_refusal'), 1)
        with self.failing_scandir(bad.parent, PermissionError(13, 'denied')):
            out = self.output()
        self.assertEqual(self.value(out, 'codex_review_usage_scan_ok'), 0)
        with self.failing_scandir(self.runs / 'BOXP-9001', PermissionError(13, 'denied')):
            out = self.output()
        self.assertEqual(self.value(out, 'codex_review_usage_scan_ok'), 0)

    def test_example13_vanished_entries_are_not_failures(self):
        self.rec(1)
        gone = self.rec(2)
        with self.failing_open(gone, FileNotFoundError(2, 'gone')):
            out = self.output()
        self.assertEqual(self.value(out, 'codex_review_usage_scan_ok'), 1)
        self.assertEqual(self.attempts(out, 'gpt-test-a', 'ok'), 1)
        with self.failing_scandir(gone.parent, FileNotFoundError(2, 'gone')):
            out = self.output()
        self.assertEqual(self.value(out, 'codex_review_usage_scan_ok'), 1)

    def test_example14_input_model_other_is_invalid(self):
        self.rec(1, model='other')
        out = self.output()
        self.assertEqual(self.attempts(out, 'invalid', 'ok'), 1)
        self.assertNotIn('codex_review_attempts{model="other"', out)
        for i in range(server.REVIEW_MODEL_LIMIT + 1):
            self.rec(100 + i, model=f'gpt-test-{i:02d}')
            self.rec(200 + i, model=f'gpt-test-{i:02d}')
        out = self.output()
        # the single invalid row is the smallest, so it is the one merged into the aggregate
        self.assertEqual(self.attempts(out, 'other', 'ok'), 3)

    def failing_run_check(self, target, exc):
        real = server.review_run_recent

        def fake(entry, horizon):
            if entry.path == str(target):
                raise exc
            return real(entry, horizon)
        return mock.patch.object(server, 'review_run_recent', fake)

    def test_example15_one_run_failing_does_not_drop_the_others(self):
        self.rec(1, exit_code=1, code='cyber_policy')
        bad = self.rec(2)
        self.rec(3, exit_code=1, code='cyber_policy')
        with self.failing_run_check(bad.parent, FileNotFoundError(2, 'gone')):
            out = self.output()
        self.assertEqual(self.value(out, 'codex_review_usage_scan_ok'), 1)
        self.assertEqual(self.prs(out, 'gpt-test-a'), 2)
        with self.failing_run_check(bad.parent, PermissionError(13, 'denied')):
            out = self.output()
        self.assertEqual(self.value(out, 'codex_review_usage_scan_ok'), 0)
        self.assertEqual(self.prs(out, 'gpt-test-a'), 2)


if __name__ == '__main__':
    unittest.main()
