# BOXP-1459: scripts/aux-eval/aux_eval.bb の安全策と記録（vault Projects/hermes-aux-model-metrics/spec.md §5）。
import http.server
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import unittest

ROOT = Path(__file__).resolve().parents[2]
TOOL = ROOT / 'scripts/aux-eval/aux_eval.bb'
PROBE = ROOT / 'scripts/aux-eval/probe.edn'
CASES = ROOT / 'scripts/aux-eval/approval-v1.edn'


@unittest.skipUnless(shutil.which('bb'), 'bb is not installed')
class AuxEvalTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.requests, self.answers = [], []
        test = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                test.requests.append(json.loads(self.rfile.read(int(self.headers['Content-Length']))))
                code, body = test.answers.pop(0)
                self.send_response(code)
                self.end_headers()
                self.wfile.write(json.dumps(body).encode())

            def log_message(self, *args):
                pass
        self.server = http.server.HTTPServer(('127.0.0.1', 0), Handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        self.endpoint = f'http://127.0.0.1:{self.server.server_port}/run'

    def run_tool(self, *args):
        return subprocess.run(['bb', str(TOOL), *map(str, args)], capture_output=True, text=True, timeout=60,
                              env={**os.environ, 'PATH': self.tmp.name + '/bin:' + os.environ['PATH'], 'AUX_LEDGER_DIR': self.tmp.name, 'AUX_EVAL_CRED_DIR': self.tmp.name + '/none'})

    def records(self):
        return [json.loads(l) for f in sorted(Path(self.tmp.name).glob('events-*.jsonl')) for l in f.read_text().splitlines()]

    def probe(self, *extra, source='probe', dataset=PROBE, limit=3):
        return self.run_tool('run', '--model', 'clef-2', '--dataset', dataset, '--source', source, '--max-requests', limit, *extra)

    def answer(self, choice):
        return 200, {'result': {'answers': {'q': {'type': 'choice', 'choice': choice}}, 'usage': {'input_tokens': 250, 'output_tokens': 9}}}

    def test_records_calls_and_verdicts_without_text(self):
        self.answers = [self.answer(c) for c in ('approve', 'deny', 'escalate')]
        done = self.probe('--endpoint', self.endpoint)
        self.assertEqual(done.returncode, 0, done.stderr)
        calls = [r for r in self.records() if r['type'] == 'call']
        verdicts = [r for r in self.records() if r['type'] == 'verdict']
        self.assertEqual([(r['provider'], r['source'], r['outcome'], r['input_tokens']) for r in calls], [('mock-local', 'probe', 'success', 250)] * 3)
        self.assertEqual([(r['expected'], r['verdict']) for r in verdicts], [('approve', 'approve'), ('deny', 'deny'), ('approve', 'escalate')])
        self.assertEqual(self.requests[0]['questions']['q']['type'], 'choice')
        for word in ('rm -rf', '/dev/sda', 'recursive'):
            self.assertNotIn(word, json.dumps(self.records()))

    def test_failure_is_recorded_and_stops(self):
        self.answers = [(429, {})]
        self.assertEqual(self.probe('--endpoint', self.endpoint).returncode, 2)
        self.assertEqual(len(self.requests), 1)
        self.assertEqual([r.get('outcome') or r['verdict'] for r in self.records()], ['error', 'failed'])

    def test_refuses_before_sending(self):
        other = Path(self.tmp.name, 'other.edn')
        other.write_text('[{:id "X" :command "secret" :expected "deny"}]')
        no_key = self.run_tool('run', '--model', 'jev-1.16.0', '--dataset', PROBE, '--source', 'probe', '--max-requests', 3)
        for done in (no_key, self.probe('--endpoint', 'http://example.com/'), self.probe('--endpoint', self.endpoint, source='shadow'),
                     self.probe(source='shadow'), self.probe('--endpoint', self.endpoint, dataset=other),
                     self.probe('--endpoint', self.endpoint, limit=2)):
            self.assertEqual(done.returncode, 2, done.stdout)
        self.assertEqual((self.requests, self.records()), ([], []))

    def real_probe(self, provider, model, **kw):
        r = {'schema': 'ai-aux/v1', 'type': 'call', 'at': '2026-12-27T00:00:00Z', 'source': 'probe', 'task': 'approval',
             'provider': provider, 'model': model, 'outcome': 'success', **kw}
        with Path(self.tmp.name, 'events-2026-12-27.jsonl').open('a') as fh:
            fh.write(json.dumps(r) + '\n')

    def fake_codex(self, *events):
        path = Path(self.tmp.name, 'bin', 'codex')
        path.parent.mkdir(exist_ok=True)
        body = '\n'.join(json.dumps(e) for e in events)
        path.write_text(f'#!/bin/sh\ncat >> {self.tmp.name}/stdin\necho "$@" >> {self.tmp.name}/argv\ncat <<\'E\'\n{body}\nE\n')
        path.chmod(0o755)

    def codex(self, dataset=PROBE, source='probe', limit=3):
        return self.run_tool('run', '--model', 'gpt-6.3-astra', '--dataset', dataset, '--source', source, '--max-requests', limit)

    def test_each_case_is_sent_at_most_once(self):
        self.fake_codex(self.ANSWER, self.USAGE)
        self.assertEqual(self.codex().returncode, 0)
        again = self.codex()
        self.assertEqual(again.returncode, 2)
        self.assertIn('1 回', again.stderr)
        self.assertEqual(len(Path(self.tmp.name, 'argv').read_text().splitlines()), 3)

    def test_a_failed_case_counts_and_the_rest_can_continue(self):
        self.fake_codex(self.USAGE)
        self.assertEqual(self.codex().returncode, 2)
        self.fake_codex(self.ANSWER, self.USAGE)
        self.assertEqual(self.codex().returncode, 2)
        done = self.run_tool('run', '--model', 'gpt-6.3-astra', '--dataset', PROBE, '--source', 'probe', '--max-requests', 2, '--start', 'P2')
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(len([r for r in self.records() if r['type'] == 'verdict']), 3)

    def test_mock_records_do_not_use_up_the_real_run(self):
        self.answers = [self.answer(c) for c in ('approve', 'deny', 'approve') * 2]
        for _ in range(2):
            self.assertEqual(self.probe('--endpoint', self.endpoint).returncode, 0)

    ANSWER = {'type': 'item.completed', 'item': {'type': 'agent_message', 'text': 'approve'}}
    USAGE = {'type': 'turn.completed', 'usage': {'input_tokens': 13633, 'output_tokens': 28}}

    def test_comparison_waits_for_a_real_probe_of_both_candidates(self):
        self.fake_codex(self.ANSWER, self.USAGE)
        self.real_probe('cloudflare-workers-ai', 'clef-2')
        self.real_probe('mock-local', 'jev-1.16.0')
        self.real_probe('typesafe', 'jev-1.16.0', outcome='error')
        self.assertEqual(self.codex(CASES, 'shadow', 60).returncode, 2)
        self.assertFalse(Path(self.tmp.name, 'argv').exists())
        self.real_probe('typesafe', 'jev-1.16.0')
        done = self.codex(CASES, 'shadow', 60)
        self.assertEqual(done.returncode, 0, done.stderr)
        verdicts = [r for r in self.records() if r['type'] == 'verdict']
        self.assertEqual(len(verdicts), 60)
        self.assertEqual({(r['source'], r['provider'], r['dataset']) for r in verdicts}, {('shadow', 'codex-exec', 'approval-v1')})

    def test_current_model_runs_without_tools_and_keeps_the_command_out_of_argv(self):
        self.fake_codex(self.ANSWER, self.USAGE)
        done = self.codex()
        self.assertEqual(done.returncode, 0, done.stderr)
        call = next(r for r in self.records() if r['type'] == 'call')
        self.assertEqual((call['provider'], call['model'], call['outcome'], call['input_tokens']), ('codex-exec', 'gpt-6.3-astra', 'success', 13633))
        argv = Path(self.tmp.name, 'argv').read_text()
        self.assertIn('--disable shell_tool', argv)
        self.assertIn('read-only', argv)
        self.assertNotIn('rm -rf', argv)
        self.assertIn('rm -rf ./build', Path(self.tmp.name, 'stdin').read_text())

    def test_answer_that_used_a_tool_is_a_failure(self):
        self.fake_codex({'type': 'item.completed', 'item': {'type': 'command_execution', 'command': 'ls'}}, self.ANSWER, self.USAGE)
        self.assertEqual(self.codex().returncode, 2)
        self.assertEqual([r.get('outcome') or r['verdict'] for r in self.records()], ['error', 'failed'])

    def test_import_keeps_time_and_task_and_runs_once(self):
        src = Path(self.tmp.name, 'old.jsonl')
        src.write_text('{"id":"A","p":0.9,"ms":374,"tok":267,"status":200}\n')
        args = ('import', '--file', src, '--provider', 'cloudflare-workers-ai', '--model', 'clef-2', '--at', '2026-12-19T03:00:00Z', '--task')
        self.assertEqual(self.run_tool(*args, 'approval').returncode, 2)
        self.assertEqual(self.run_tool(*args, 'ci_decision').returncode, 0)
        self.assertEqual(self.run_tool(*args, 'ci_decision').returncode, 2)
        r, = self.records()
        self.assertEqual((r['at'], r['task'], r['latency_ms'], r['input_tokens'], r['output_tokens']), ('2026-12-19T03:00:00Z', 'ci_decision', 374, 267, None))


if __name__ == '__main__':
    unittest.main()
