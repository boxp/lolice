"""BOXP-1459: the temporary Clef 2 and Jev measurement relays (vault Projects/hermes-aux-model-metrics/spec.md 5.1).

Expected results come from the spec: only POST on one path is forwarded, with the relay's key replacing the
caller's; bodies over 8KB are refused; the 64th request is refused and 404s are not counted; nothing is
retried; only the relay holds the key. A fake upstream and a made-up key are used, without any network.
"""
import json
from pathlib import Path
import subprocess
import tempfile
import time
import unittest
import uuid

import yaml

ROOT = Path(__file__).resolve().parents[2]
BASE = ROOT / 'argoproj/aux-eval'
PYTHON = 'python:3.12-slim@sha256:6b25cbe6577518889d553cdd5a5da97d259348d8f6e45b527dd731caaba27a07'
KEY = 'cfut_SYNTHETICboxp1459notarealkey000000deadbeef'
RELAY = 'http://127.0.0.1:8080'

SERVER = '''
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
import json
class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    def reply(self):
        length = int(self.headers.get('Content-Length') or 0)
        body = self.rfile.read(length).decode() if length else ''
        with open('/tmp/received.jsonl', 'a') as f:
            f.write(json.dumps({'method': self.command, 'path': self.path, 'host': self.headers.get('Host'),
                                'body': body, 'authorization': self.headers.get_all('Authorization') or []}) + '\\n')
        out = json.dumps({'result': {'answers': {'q': 0.37}}, 'success': True}).encode()
        self.send_response(503 if 'fail' in body else 200); self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(out))); self.end_headers(); self.wfile.write(out)
    do_GET = do_POST = do_PUT = do_DELETE = reply
    def log_message(self, *args): pass
ThreadingHTTPServer(('127.0.0.1', 3000), Handler).serve_forever()
'''

CLIENT = '''
import json, sys, urllib.request, urllib.error
method, url, headers, body = sys.argv[1], sys.argv[2], json.loads(sys.argv[3]), sys.argv[4]
request = urllib.request.Request(url, data=body.encode() if body else None, method=method, headers=headers)
try:
    with urllib.request.urlopen(request, timeout=20) as r: print(json.dumps([r.status, dict(r.headers), r.read().decode()]))
except urllib.error.HTTPError as e: print(json.dumps([e.code, dict(e.headers), e.read().decode()]))
'''


def docker(*args):
    return subprocess.check_output(['docker', *args], text=True, stderr=subprocess.PIPE).strip()


class Base:
    @classmethod
    def resources(cls):
        docs = [d for d in yaml.safe_load_all((BASE / cls.FILE).read_text()) if d]
        return {(d['kind'], d['metadata']['name']): d for d in docs}

    @classmethod
    def relay(cls):
        return cls.resources()['Deployment', cls.NAME + '-relay']['spec']['template']['spec']

    @classmethod
    def envoy_config(cls):
        return yaml.safe_load(cls.resources()['ConfigMap', cls.NAME + '-relay']['data']['envoy.yaml'])

    def test_only_the_relay_holds_the_key_outside_the_workspace_namespaces(self):
        # The workspace service account can exec into codex-workspace and hermes-agent.
        self.assertEqual({d['metadata']['namespace'] for d in self.resources().values()}, {'aux-eval'})
        secret = self.resources()['ExternalSecret', self.NAME]
        self.assertEqual([d['remoteRef']['key'] for d in secret['spec']['data']], [self.SSM])
        self.assertEqual(self.relay()['containers'][0]['env'][0]['valueFrom']['secretKeyRef']['name'], self.NAME)
        self.assertFalse(self.relay()['automountServiceAccountToken'])
        bindings = [p for p in (ROOT / 'argoproj').rglob('*.yaml')
                    if 'RoleBinding' in p.read_text() and 'namespace: aux-eval' in p.read_text()]
        self.assertEqual(bindings, [])

    def test_only_the_workspace_reaches_the_relay_and_it_only_leaves_for_https(self):
        policy = self.resources()['NetworkPolicy', self.NAME + '-relay']['spec']
        self.assertEqual([r['source'] for r in policy['ingress']],
                         [{'selector': "app == 'codex-workspace'", 'namespaceSelector': "kubernetes.io/metadata.name == 'codex-workspace'"}])
        self.assertEqual([r['destination']['ports'] for r in policy['egress']], [[53], [53], [443]])
        self.assertIn('192.178.0.0/16', policy['egress'][2]['destination']['notNets'])

    def test_upstream_is_the_provider_over_verified_tls_and_nothing_is_logged(self):
        config = self.envoy_config()
        cluster = config['static_resources']['clusters'][0]
        address = cluster['load_assignment']['endpoints'][0]['lb_endpoints'][0]['endpoint']['address']['socket_address']
        self.assertEqual(address, {'address': self.HOST, 'port_value': 443})
        tls = cluster['transport_socket']['typed_config']
        self.assertEqual(tls['sni'], self.HOST)
        validation = tls['common_tls_context']['validation_context']
        self.assertEqual(validation['match_typed_subject_alt_names'][0]['matcher'], {'exact': self.HOST})
        self.assertTrue(validation['trusted_ca']['filename'])
        self.assertNotIn('admin', config)
        self.assertNotIn('access_log', json.dumps(config))

    def setUp(self):
        self.ids = []
        self.addCleanup(lambda: subprocess.run(['docker', 'rm', '-f', *self.ids], capture_output=True))
        config = self.envoy_config()
        cluster = config['static_resources']['clusters'][0]
        del cluster['transport_socket'], cluster['dns_lookup_family']
        cluster['type'] = 'STATIC'
        cluster['load_assignment']['endpoints'][0]['lb_endpoints'][0]['endpoint']['address']['socket_address'] = {
            'address': '127.0.0.1', 'port_value': 3000}
        self.backend = docker('create', '--name', 'boxp1459-' + uuid.uuid4().hex[:12], '--network', 'none', PYTHON, 'python3', '/server.py')
        self.ids.append(self.backend)
        with tempfile.TemporaryDirectory() as directory:
            for name, text in (('server.py', SERVER), ('client.py', CLIENT)):
                Path(directory, name).write_text(text)
                docker('cp', str(Path(directory, name)), self.backend + ':/' + name)
        docker('start', self.backend)
        container = self.relay()['containers'][0]
        context = container['securityContext']
        self.assertEqual(container['args'][:2], ['-c', '/etc/envoy/envoy.yaml'])
        self.envoy = docker('create', '--network', 'container:' + self.backend, '-e', container['env'][0]['name'] + '=' + KEY,
                            '--user', '%d:%d' % (context['runAsUser'], context['runAsGroup']), '--read-only', '--cap-drop', 'ALL',
                            '--entrypoint', container['command'][0], container['image'],
                            '--config-yaml', yaml.safe_dump(config), *container['args'][2:])
        self.ids.append(self.envoy)
        docker('start', self.envoy)
        for _ in range(60):
            try:
                if self.call('GET', '/ready-check')[0] == 404:
                    return
            except (subprocess.CalledProcessError, ValueError):
                pass
            time.sleep(0.5)
        self.fail('the relay did not start')

    def call(self, method, path, body='', headers=None):
        return json.loads(docker('exec', self.backend, 'python3', '/client.py', method, RELAY + path, json.dumps(headers or {}), body))

    def received(self):
        return [json.loads(l) for l in docker('exec', self.backend, 'sh', '-c', 'cat /tmp/received.jsonl 2>/dev/null || true').splitlines()]

    def test_forwards_one_route_with_its_own_key_and_never_retries(self):
        seen = [self.call('POST', self.PATH, '{"model":"clef-2"}', {'Authorization': 'Bearer caller'})]
        self.assertEqual(seen[0][0], 200)
        self.assertEqual([(r['method'], r['path'], r['host'], r['authorization']) for r in self.received()],
                         [('POST', self.UPSTREAM, self.HOST, ['Bearer ' + KEY])])
        for method, path in (('GET', self.PATH), ('PUT', self.PATH), ('POST', self.PATH + '/x'), ('POST', self.UPSTREAM)):
            seen.append(self.call(method, path, '' if method == 'GET' else '{}'))
            self.assertEqual(seen[-1][0], 404, (method, path))
        seen.append(self.call('POST', self.PATH, 'x' * 8193))
        self.assertEqual(seen[-1][0], 413)
        self.assertEqual(len(self.received()), 1)
        self.assertEqual(self.call('POST', self.PATH, 'fail')[0], 503)
        self.assertEqual(len(self.received()), 2)
        logs = subprocess.run(['docker', 'logs', self.envoy], capture_output=True, text=True)
        self.assertNotIn(KEY, json.dumps(seen) + logs.stdout + logs.stderr)

    def test_the_64th_request_is_refused_and_404s_are_not_counted(self):
        for _ in range(3):
            self.assertEqual(self.call('GET', '/other')[0], 404)
        self.assertEqual([self.call('POST', self.PATH, '{}')[0] for _ in range(64)], [200] * 63 + [429])
        self.assertEqual(len(self.received()), 63)


class Clef2Test(Base, unittest.TestCase):
    FILE, NAME, PATH, HOST = 'clef2.yaml', 'aux-eval-clef2', '/clef-2', 'api.cloudflare.com'
    SSM = '/lolice/aux-eval-clef2/cloudflare-api-token'
    UPSTREAM = '/client/v4/accounts/1984a4314b3e75f3bedce97c7a8e0c81/ai/run/@cf/cloudflare/clef-2'


class JevTest(Base, unittest.TestCase):
    FILE, NAME, PATH, HOST = 'jev.yaml', 'aux-eval-jev', '/jev', 'api.typesafe.ai'
    SSM = '/lolice/aux-eval-jev/typesafe-api-key'
    UPSTREAM = '/v1/systemone'


if __name__ == '__main__':
    unittest.main()
