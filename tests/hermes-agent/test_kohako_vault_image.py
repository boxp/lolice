"""BOXP-1485: size limits and transport of the kohako-vault-image plugin.

Expected values come from the vault note Projects/kohako-home/note-preview-spec.md
"資料の画像は 1 枚 30 MiB まで（BOXP-1485）". Only synthetic files are used.
"""
import asyncio
import base64
import importlib.util
import os
import sys
import tempfile
import types
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PNG = b'\x89PNG\r\n\x1a\n'
LEGACY = 5242880
RAW = 31457280

spec = importlib.util.spec_from_file_location(
    'kohako_vault_image', ROOT / 'argoproj/hermes-agent/plugins/kohako-vault-image/__init__.py')
plugin = importlib.util.module_from_spec(spec)
spec.loader.exec_module(plugin)


class Response:
    def __init__(self, status=200, headers=None, body=None):
        self.status, self.headers, self.body = status, dict(headers or {}), body
        self.chunks, self.ended, self.fail_at = [], False, None

    async def prepare(self, request):
        self.fail_at = getattr(request, 'fail_at', None)

    async def write(self, data):
        if self.fail_at is not None and len(self.chunks) >= self.fail_at:
            raise ConnectionResetError('client left')
        self.chunks.append(bytes(data))

    async def write_eof(self):
        self.ended = True


class VaultImage(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.vault = Path(tmp.name) / 'vault'
        (self.vault / 'attachments').mkdir(parents=True)
        self.outside = Path(tmp.name) / 'outside.png'
        self.outside.write_bytes(PNG)
        web = types.SimpleNamespace(
            json_response=lambda body, status=200, headers=None: Response(status, headers, body),
            StreamResponse=Response)
        saved = {k: sys.modules.get(k) for k in ('aiohttp',)}
        sys.modules['aiohttp'] = types.SimpleNamespace(web=web)
        env = os.environ.get('OBSIDIAN_VAULT_PATH')
        os.environ['OBSIDIAN_VAULT_PATH'] = str(self.vault)

        def restore():
            if saved['aiohttp'] is None:
                sys.modules.pop('aiohttp', None)
            else:
                sys.modules['aiohttp'] = saved['aiohttp']
            if env is None:
                os.environ.pop('OBSIDIAN_VAULT_PATH', None)
            else:
                os.environ['OBSIDIAN_VAULT_PATH'] = env
        self.addCleanup(restore)

    def image(self, name, size, head=PNG):
        path = self.vault / 'attachments' / name
        with open(path, 'wb') as f:
            f.write(head)
            f.truncate(size)
            f.seek(size - 1)
            f.write(b'Z')
        return path

    def get(self, path, authorized=True, **query):
        fail_at = query.pop('fail_at', None)
        adapter = types.SimpleNamespace(
            _api_key='k', _check_auth=lambda r: None if authorized else Response(401))
        request = types.SimpleNamespace(query={'path': path, **query}, fail_at=fail_at)
        return asyncio.run(plugin.handle(adapter, request))

    def test_default_stays_at_5_mib_json(self):
        path = self.image('a.png', LEGACY)
        r = self.get('attachments/a.png')
        self.assertEqual((r.status, r.body['mime']), (200, 'image/png'))
        self.assertEqual(base64.b64decode(r.body['data']), path.read_bytes())
        self.image('b.png', LEGACY + 1)
        self.assertEqual(self.get('attachments/b.png').status, 404)
        self.assertEqual(self.get('attachments/b.png', raw='0').status, 404)

    def test_raw_streams_the_original_up_to_30_mib(self):
        for size in (LEGACY + 1, RAW):
            path = self.image('a.png', size)
            r = self.get('attachments/a.png', raw='1')
            self.assertEqual(r.status, 200)
            self.assertEqual(r.headers, {'Content-Type': 'image/png', 'Content-Length': str(size),
                                         'Cache-Control': 'no-store'})
            self.assertTrue(r.ended)
            self.assertLessEqual(max(map(len, r.chunks)), 1024 * 1024)
            self.assertEqual(b''.join(r.chunks), path.read_bytes())

    def test_raw_above_30_mib_is_413(self):
        self.image('a.png', RAW + 1)
        r = self.get('attachments/a.png', raw='1')
        self.assertEqual((r.status, r.body), (413, {'error': 'too_large'}))

    def test_raw_keeps_the_vault_boundary_and_the_signature_check(self):
        self.image('text.png', 100, b'not an image')
        self.image('jpeg.png', 100, b'\xff\xd8\xff')
        (self.vault / 'attachments/link.png').symlink_to(self.outside)
        (self.vault / 'linked').symlink_to(self.outside.parent)
        (self.vault / 'attachments/dir.png').mkdir()
        for path in ('attachments/text.png', 'attachments/jpeg.png', 'attachments/link.png', 'linked/outside.png',
                     'attachments/dir.png', '../outside.png', str(self.outside), '.obsidian/a.png',
                     'attachments/none.png', 'attachments/a.svg', None):
            self.assertEqual(self.get(path, raw='1').status, 404, path)

    def test_raw_needs_the_api_key(self):
        self.image('a.png', 100)
        self.assertEqual(self.get('attachments/a.png', authorized=False, raw='1').status, 401)

    def test_file_is_closed_when_the_client_leaves(self):
        self.image('a.png', LEGACY)
        before = len(os.listdir('/proc/self/fd'))
        with self.assertRaises(ConnectionResetError):
            self.get('attachments/a.png', raw='1', fail_at=1)
        self.assertEqual(len(os.listdir('/proc/self/fd')), before)


if __name__ == '__main__':
    unittest.main()
