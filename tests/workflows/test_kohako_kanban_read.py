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
        self.media = Path(tmp.name) / 'media'
        os.environ['KOHAKO_NOTE_MEDIA_ROOT'] = str(self.media)
        self.addCleanup(os.environ.pop, 'KOHAKO_NOTE_MEDIA_ROOT', None)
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

    def request(self, path, method='GET', headers=None):
        conn = http.client.HTTPConnection('127.0.0.1', self.httpd.server_address[1], timeout=5)
        conn.request(method, path, headers=headers or {})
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


class KohakoNoteReadTest(KohakoKanbanReadTest):
    """Vault Markdown and PDF preview on the private read port."""

    def test_pdf_bytes_headers_read_only_and_log(self):
        import contextlib
        import io
        data = b'%PDF-1.7\n\xff\x00private-content'
        original = self.vault / 'Projects/a/owner.PDF'
        original.write_bytes(data)
        (self.vault / 'alias.pdf').symlink_to(original)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            conn = http.client.HTTPConnection('127.0.0.1', self.httpd.server_port, timeout=5)
            self.addCleanup(conn.close)
            conn.request('GET', '/files?path=Projects%2Fa%2Fowner.PDF')
            response = conn.getresponse()
            self.assertEqual(response.status, 200)
            self.assertEqual(response.getheader('Content-Type'), 'application/pdf')
            self.assertEqual(response.getheader('Cache-Control'), 'private, no-store')
            self.assertEqual(response.read(), data)
            self.assertEqual(self.request('/files?path=alias.pdf'), (200, data))
            for method in ('POST', 'PUT', 'DELETE', 'PATCH'):
                self.assertEqual(self.request('/files?path=alias.pdf', method)[0], 405)
        self.assertEqual(original.read_bytes(), data)
        for marker in ('owner', 'alias', 'private-content'):
            self.assertNotIn(marker, out.getvalue())

    def test_media_is_read_only_from_its_own_root(self):
        """BOXP-1441: expected values from note-preview-spec.md「素材置き場（vault の外）」."""
        import contextlib
        import io
        folder = self.media / 'Projects/a/media'
        folder.mkdir(parents=True)
        (folder / 'clip.WEBM').write_bytes(b'synthetic-movie')
        (folder / 'inside.png').symlink_to(folder / 'real.png')
        (folder / 'real.png').write_bytes(b'png')
        outside = self.media.parent / 'secret.png'
        outside.write_bytes(b'outside')
        (folder / 'escape.png').symlink_to(outside)
        (folder / 'alias.png').symlink_to(folder / 'note.md')
        (folder / 'note.md').write_text('note')
        (folder / '.hidden.png').write_bytes(b'hidden')
        (self.vault / 'vault-only.png').write_bytes(b'vault')
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(self.request('/media?path=Projects/a/media/clip.WEBM'), (200, b'synthetic-movie'))
            self.assertEqual(self.request('/media?path=Projects/a/media/inside.png'), (200, b'png'))
            for path in ('Projects/a/media/none.png', 'Projects/a/media/escape.png', 'Projects/a/media/alias.png',
                         'Projects/a/media/note.md', 'Projects/a/media/.hidden.png', 'Projects/a/media', 'vault-only.png',
                         '../secret.png', 'Projects/../../secret.png', str(outside), 'x.svg', '', 'a.png&path=b.png'):
                status, body = self.request('/media?path=' + path)
                self.assertEqual(status, 404, path)
                self.assertNotIn(b'outside', body)
            self.assertEqual(self.request('/media')[0], 404)
            self.assertEqual(self.request('/files?path=Projects/a/media/clip.WEBM')[0], 404)
            for method in ('POST', 'PUT', 'DELETE', 'PATCH'):
                self.assertEqual(self.request('/media?path=Projects/a/media/clip.WEBM', method)[0], 405)
        self.assertNotIn('clip', out.getvalue())

    def test_media_limits(self):
        self.media.mkdir()
        for name, limit in (('a.png', 5 * 1024 * 1024), ('a.webm', 30 * 1024 * 1024), ('a.wav', 30 * 1024 * 1024)):
            with (self.media / name).open('wb') as f:
                f.truncate(limit)
            status, data = self.request('/media?path=' + name)
            self.assertEqual((status, len(data)), (200, limit))
            with (self.media / name).open('ab') as f:
                f.write(b'x')
            self.assertEqual(self.request('/media?path=' + name)[0], 413)

    def test_pdf_limit(self):
        path = self.vault / 'large.pdf'
        limit = 30 * 1024 * 1024
        with path.open('wb') as f:
            f.truncate(limit)
        status, data = self.request('/files?path=large.pdf')
        self.assertEqual((status, len(data)), (200, limit))
        with path.open('ab') as f:
            f.write(b'x')
        self.assertEqual(self.request('/files?path=large.pdf')[0], 413)

    def test_pdf_requires_single_visible_vault_pdf_and_real_target(self):
        for name in ('../outside.pdf', '.obsidian/hidden.pdf', 'good.pdf'):
            (self.vault / name).write_bytes(b'private-content')
        for alias, target in [('external', '../outside.pdf'), ('hidden', '.obsidian/hidden.pdf'),
                              ('markdown', 'Projects/a/design.md')]:
            (self.vault / (alias + '.pdf')).symlink_to(self.vault / target)
        for name in ('external.pdf', 'hidden.pdf', 'markdown.pdf', '../outside.pdf', '.obsidian/hidden.pdf',
                     'Projects/a/design.md', 'good.pdf&path=good.pdf', '', 'missing.pdf', './good.pdf'):
            status, body = self.request('/files?path=' + name)
            self.assertEqual(status, 404, name)
            self.assertNotIn(b'private-content', body)
        self.assertEqual(self.note('?path=good.pdf')[0], 404)


    def setUp(self):
        super().setUp()
        root = self.vault.parent
        (self.vault / 'Projects' / 'a').mkdir(parents=True)
        (self.vault / 'Projects' / 'b').mkdir(parents=True)
        (self.vault / 'Projects' / '.hidden').mkdir(parents=True)
        (self.vault / '.obsidian').mkdir()
        (self.vault / 'Infrastructure' / 'x').mkdir(parents=True)
        (self.vault / 'Projects' / 'a' / 'design.md').write_text('# 設計\n')
        (self.vault / 'Projects' / 'a' / 'UPPER.MD').write_text('upper')
        (self.vault / 'Projects' / 'b' / 'real.md').write_text('real body')
        (self.vault / 'Projects' / '.hidden' / 'a.md').write_text('hidden')
        (self.vault / '.obsidian' / 'workspace.md').write_text('hidden')
        (self.vault / '.obsidian' / 'app.json').write_text('{"hidden": 1}')
        (self.vault / 'Infrastructure' / 'x' / 'a.env').write_text('TOKEN=hidden')
        (self.vault / 'Projects' / 'a' / 'board.canvas').write_text('hidden')
        (self.vault / 'Projects' / 'a' / 'dir.md').mkdir()
        (root / 'outside.md').write_text('outside')
        (self.vault / 'Projects' / 'a' / 'link.md').symlink_to(root / 'outside.md')
        (self.vault / 'Projects' / 'a' / 'inner.md').symlink_to(self.vault / 'Projects' / 'b' / 'real.md')
        (self.vault / 'Projects' / 'a' / 'cfg.md').symlink_to(self.vault / '.obsidian' / 'app.json')

    def note(self, query, method='GET'):
        status, body = self.request('/notes' + query, method)
        return status, body

    def test_original_note_bytes_use_the_same_limits(self):
        raw = b'a\xff\n'
        entry = self.vault / 'raw.md'
        entry.write_bytes(raw)
        headers = {'Accept': 'application/octet-stream'}
        self.assertEqual(self.request('/notes?path=raw.md', headers=headers), (200, raw))
        self.assertEqual(json.loads(self.note('?path=raw.md')[1])['text'], 'a\ufffd\n')
        for path in ['../secret.md', 'Projects/a/link.md', 'wrong.png', 'raw.md&path=raw.md']:
            self.assertEqual(self.request('/notes?path=' + path, headers=headers)[0], 404)
        entry.write_bytes(b'x' * (2 * 1024 * 1024 + 1))
        self.assertEqual(self.request('/notes?path=raw.md', headers=headers)[0], 413)

    def test_note_returns_path_and_full_text(self):
        status, body = self.note('?path=Projects/a/design.md')
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body), {'path': 'Projects/a/design.md', 'text': '# 設計\n'})

    def test_uppercase_extension_and_url_encoding(self):
        self.assertEqual(json.loads(self.note('?path=Projects/a/UPPER.MD')[1])['text'], 'upper')
        status, body = self.note('?path=Projects%2Fa%2Fdesign.md')
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body)['path'], 'Projects/a/design.md')

    def test_symlink_inside_vault_returns_target_text(self):
        status, body = self.note('?path=Projects/a/inner.md')
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body), {'path': 'Projects/a/inner.md', 'text': 'real body'})

    def test_rejected_paths_are_404_without_body(self):
        long_path = 'a' * 1498 + '.md'
        for query in ('?path=Projects/a/none.md', '?path=../secret.md', '?path=Projects/../../secret.md',
                      '?path=../outside.md', '?path=/etc/passwd.md', '?path=a%5Cb.md', '?path=a//b.md',
                      '?path=.obsidian/workspace.md', '?path=Projects/.hidden/a.md', '?path=Projects/./a/design.md',
                      '?path=Infrastructure/x/a.env', '?path=Projects/a/board.canvas', '?path=Projects/a',
                      '?path=Projects/a/link.md', '?path=Projects/a/cfg.md', '?path=Projects/a/dir.md',
                      '', '?path=', '?path=Projects/a/design.md&path=Projects/b/real.md',
                      '?path=Projects/a/design.md%00.md', '?path=Projects/a/de%0Asign.md',
                      '?path=' + long_path, '?other=Projects/a/design.md'):
            status, body = self.note(query)
            self.assertEqual(status, 404, query)
            self.assertNotIn(b'hidden', body, query)
            self.assertNotIn(b'outside', body, query)
            self.assertNotIn(b'real body', body, query)

    def test_length_limit_is_1500(self):
        def make(total):
            # segments of at most 100 characters so each name fits the filesystem
            body = total - len('.md')
            parts = []
            while body > 0:
                size = min(100, body)
                if body - size == 1:
                    size -= 1
                parts.append('d' * size)
                body -= size + 1
            path = '/'.join(parts) + '.md'
            self.assertEqual(len(path), total)
            (self.vault / path).parent.mkdir(parents=True, exist_ok=True)
            (self.vault / path).write_text('long ok')
            return path
        self.assertEqual(self.note('?path=' + make(1500))[0], 200)
        self.assertEqual(self.note('?path=' + make(1501))[0], 404)

    def test_too_large_note_is_413_not_truncated(self):
        (self.vault / 'Projects' / 'a' / 'big.md').write_bytes(b'a' * (2 * 1024 * 1024 + 1))
        status, body = self.note('?path=Projects/a/big.md')
        self.assertEqual(status, 413)
        self.assertNotIn(b'aaaa', body)
        (self.vault / 'Projects' / 'a' / 'edge.md').write_bytes(b'a' * (2 * 1024 * 1024))
        status, body = self.note('?path=Projects/a/edge.md')
        self.assertEqual(status, 200)
        self.assertEqual(len(json.loads(body)['text']), 2 * 1024 * 1024)

    def test_notes_is_read_only(self):
        for method in ('POST', 'PUT', 'DELETE', 'PATCH'):
            self.assertEqual(self.note('?path=Projects/a/design.md', method)[0], 405, method)
        self.assertEqual((self.vault / 'Projects' / 'a' / 'design.md').read_text(), '# 設計\n')

    def test_note_path_and_text_are_not_logged(self):
        import contextlib
        import io
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.note('?path=Projects/a/design.md')
            self.note('?path=Projects/a/none.md')
        self.assertNotIn('design', out.getvalue())
        self.assertNotIn('Projects', out.getvalue())
        self.assertNotIn('設計', out.getvalue())




class KohakoFilesTest(KohakoKanbanReadTest):
    def test_listing_filters_and_follows_safe_folders(self):
        (self.vault / 'a.MD').write_text('a')
        (self.vault / 'b.pdf').write_bytes(b'pdf')
        (self.vault / 'alias.md').symlink_to(self.vault / 'a.MD')
        (self.vault / 'alias-dir').symlink_to(self.vault / 'D')
        (self.vault / 'c.png').write_bytes(b'\x89PNG\r\n\x1a\n')
        (self.vault / 'wrong.png').write_bytes(b'missing signature')
        (self.vault / 'alias.png').symlink_to(self.vault / 'c.png')
        (self.vault / 'images').mkdir()
        (self.vault / 'images' / 'linked.png').symlink_to(self.vault / 'c.png')
        (self.vault / '.hidden.md').write_text('hidden')
        (self.vault / 'other.txt').write_text('x')
        (self.vault / 'D').mkdir()
        (self.vault / 'D' / 'd.md').write_text('d')
        (self.vault / 'empty').mkdir()
        (self.vault / 'escape.md').symlink_to(self.vault.parent / 'secret.md')
        (self.vault / 'loop').symlink_to(self.vault)
        status, body = self.request('/folders?path=')
        self.assertEqual(status, 200)
        entries = json.loads(body)['entries']
        by_name = {x['name']: x for x in entries}
        self.assertEqual(by_name['a.MD']['mtimeMs'], (self.vault / 'a.MD').stat().st_mtime_ns // 1_000_000)
        self.assertNotIn('mtimeMs', by_name['D'])
        self.assertNotIn('mtimeMs', by_name['alias.md'])
        nested = json.loads(self.request('/folders?path=alias-dir')[1])['entries']
        self.assertNotIn('mtimeMs', nested[0])
        self.assertEqual(self.request('/folders?path=c.png')[0], 404)
        self.assertEqual(self.request('/folders?path=&path=')[0], 404)
        self.assertEqual(self.request('/folders?path=', 'POST')[0], 405)
        self.assertEqual({(x['name'], x['kind']) for x in entries}, {('Boards', 'folder'), ('Tickets', 'folder'), ('a.MD', 'markdown'), ('alias.md', 'markdown'), ('alias-dir', 'folder'), ('b.pdf', 'pdf'), ('c.png', 'image'), ('D', 'folder')})
        self.assertEqual(self.request('/folders?path=..%2Fsecret')[0], 404)
        self.assertEqual(self.request('/folders?path=missing')[0], 404)

    def test_mtime_failure_does_not_hide_allowed_file(self):
        from unittest.mock import patch
        (self.vault / 'a.md').write_text('a')
        real_stat = os.stat
        def failing_stat(path, *args, **kwargs):
            if path == 'a.md' and kwargs.get('dir_fd') is not None:
                raise OSError('unavailable')
            return real_stat(path, *args, **kwargs)
        with patch.object(os, 'stat', side_effect=failing_stat):
            status, body = self.request('/folders?path=')
        self.assertEqual(status, 200)
        self.assertEqual(next(x for x in json.loads(body)['entries'] if x['name'] == 'a.md'),
                         {'name': 'a.md', 'kind': 'markdown'})

    def test_too_many_entries_are_not_truncated(self):
        (self.vault / 'many').mkdir()
        for i in range(2001):
            (self.vault / 'many' / f'{i}.md').touch()
        status, body = self.request('/folders?path=many')
        self.assertEqual(status, 413)
        self.assertNotIn(b'entries', body)


if __name__ == '__main__':
    unittest.main()
