"""BOXP-982: raw Markdown read port for the kohako-home board (Dashboard sidecar :8091).

Expected values come from the current spec note
Projects/kohako-home/kanban-board-spec.md (section "codex-workspace の読み取り口").
Loads ``server.py`` and ``kohako_board.py`` from the Dashboard ConfigMap and talks to
the kanban handler over HTTP on a fixture vault.

Requires Mike Farah yq v4 on PATH, as the workflow's preparation steps do.
"""
import http.client
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import ThreadingHTTPServer

ROOT = Path(__file__).resolve().parents[2]
CONFIGMAP = ROOT / 'argoproj/codex-workspace/dashboard-configmap.yaml'
BOARD = '## Ready\n- [ ] [[Tickets/BOXP-1|BOXP-1: a]]\n'


def configmap_value(key):
    binary = shutil.which('yq')
    if binary is None:
        raise RuntimeError('Mike Farah yq v4 is required on PATH; this guard must not be skipped')
    result = subprocess.run([binary, '-r', f'.data["{key}"]', str(CONFIGMAP)],
                            capture_output=True, text=True, check=True)
    return result.stdout


class KohakoKanbanReadTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        app = Path(tmp.name) / 'app'
        app.mkdir()
        for key in ('server.py', 'kohako_board.py'):
            (app / key).write_text(configmap_value(key))
        self.vault = Path(tmp.name) / 'vault'
        (self.vault / 'Boards').mkdir(parents=True)
        (self.vault / 'Tickets').mkdir()
        (self.vault / 'Boards' / 'Task Board.md').write_text(BOARD)
        (self.vault / 'Tickets' / 'BOXP-1.md').write_text('---\nid: BOXP-1\n---\n\n# t\r\n\n## Notes\n\n- 全文\n')
        (Path(tmp.name) / 'secret.md').write_text('outside')
        os.environ['KOHAKO_VAULT_ROOT'] = str(self.vault)
        self.addCleanup(os.environ.pop, 'KOHAKO_VAULT_ROOT', None)
        sys.path.insert(0, str(app))
        self.addCleanup(sys.path.remove, str(app))
        for name in ('server', 'kohako_board'):
            sys.modules.pop(name, None)
        spec = importlib.util.spec_from_file_location('server', app / 'server.py')
        self.server_module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.server_module)
        self.httpd = ThreadingHTTPServer(('127.0.0.1', 0), self.server_module.KohakoKanbanHandler)
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()
        self.addCleanup(self.httpd.server_close)
        self.addCleanup(self.httpd.shutdown)

    def request(self, path, method='GET'):
        conn = http.client.HTTPConnection('127.0.0.1', self.httpd.server_address[1], timeout=5)
        conn.request(method, path)
        response = conn.getresponse()
        body = response.read()
        conn.close()
        return response.status, body

    def test_board_returns_file_text_as_is(self):
        status, body = self.request('/board')
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body), {'text': BOARD})

    def test_ticket_returns_id_and_full_text(self):
        status, body = self.request('/tickets/BOXP-1')
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body), {'id': 'BOXP-1', 'text': (self.vault / 'Tickets' / 'BOXP-1.md').read_text(newline='')})

    def test_missing_ticket_is_404(self):
        self.assertEqual(self.request('/tickets/BOXP-2')[0], 404)

    def test_only_ticket_id_shape_is_served(self):
        for path in ('/tickets/BOXP-1.md', '/tickets/BOXP-1/../../secret', '/tickets/..%2F..%2Fsecret',
                     '/tickets/BOXP-1234567', '/tickets/boxp-1', '/tickets/', '/Boards/Task%20Board.md',
                     '/api/kohako/board', '/'):
            status, body = self.request(path)
            self.assertEqual(status, 404, path)
            self.assertNotIn(b'outside', body)

    def test_too_large_file_is_500_not_truncated(self):
        (self.vault / 'Tickets' / 'BOXP-3.md').write_bytes(b'a' * (2 * 1024 * 1024 + 1))
        status, body = self.request('/tickets/BOXP-3')
        self.assertEqual(status, 500)
        self.assertNotIn(b'aaaa', body)

    def test_exactly_limit_is_served(self):
        (self.vault / 'Tickets' / 'BOXP-4.md').write_bytes(b'a' * (2 * 1024 * 1024))
        status, body = self.request('/tickets/BOXP-4')
        self.assertEqual(status, 200)
        self.assertEqual(len(json.loads(body)['text']), 2 * 1024 * 1024)

    def test_healthz_and_non_get(self):
        self.assertEqual(self.request('/healthz')[0], 200)
        for method in ('POST', 'PUT', 'DELETE', 'PATCH'):
            self.assertEqual(self.request('/board', method)[0], 405, method)
        self.assertEqual((self.vault / 'Boards' / 'Task Board.md').read_text(), BOARD)


if __name__ == '__main__':
    unittest.main()
