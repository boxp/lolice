"""BOXP-1315 (CD-05): the Workers AI key for the review-loop trial's Clef 2 relay.

Expected results come from the spec (vault: Projects/review-loop-trial/spec.md §8.1-8.2),
not from the implementation: only POST /clef-2 is forwarded, to Workers AI clef-2 with the
key; bodies over 4KB and more than 30 requests a day are refused without being forwarded;
the key stays in the relay container. Only synthetic values are used: a fake Workers AI on
loopback (the TLS upstream is swapped for it) and a made-up key. The deployed Envoy digest
runs in containers without any network.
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
DEPLOYMENT = ROOT / 'argoproj/codex-workspace/deployment.yaml'
ENVOY_CONFIG = ROOT / 'argoproj/codex-workspace/clef2-auth-proxy-envoy.yaml'
EXTERNAL_SECRET = ROOT / 'argoproj/codex-workspace/external-secret.yaml'
KUSTOMIZATION = ROOT / 'argoproj/codex-workspace/kustomization.yaml'
PYTHON = 'python:3.12-slim@sha256:6b25cbe6577518889d553cdd5a5da97d259348d8f6e45b527dd731caaba27a07'

SECRET = 'codex-workspace-clef2-trial'
SSM_KEY = '/lolice/codex-workspace/clef2-trial-cloudflare-api-token'
SYNTHETIC_KEY = 'cfut_SYNTHETICboxp1315notarealkey000000deadbeef'
ACCOUNT = '1984a4314b3e75f3bedce97c7a8e0c81'
UPSTREAM_PATH = '/client/v4/accounts/%s/ai/run/@cf/cloudflare/clef-2' % ACCOUNT
PROXY = 'http://127.0.0.1:13010'
CAP_PROXY = 'http://127.0.0.1:13011'
FEATURES = json.dumps({'model': 'clef-2', 'state': '{"files":2,"findings":2,"k":3}',
                       'questions': {'q': {'type': 'noul', 'instructions': 'x'}}})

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
        self.send_response(200); self.send_header('Content-Type', 'application/json')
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


def deployment():
    spec = yaml.safe_load(DEPLOYMENT.read_text())['spec']['template']['spec']
    return spec, {c['name']: c for c in spec['containers']}


def envoy_config():
    return yaml.safe_load(yaml.safe_load(ENVOY_CONFIG.read_text())['data']['envoy.yaml'])


def secret_references(spec, container, secret):
    found = [e['name'] for e in container.get('env', [])
             if e.get('valueFrom', {}).get('secretKeyRef', {}).get('name') == secret]
    found += ['envFrom' for e in container.get('envFrom', []) if e.get('secretRef', {}).get('name') == secret]
    volumes = set()
    for v in spec.get('volumes', []):
        sources = [v] + [s for s in v.get('projected', {}).get('sources', [])]
        if any(s.get('secret', {}).get('secretName', s.get('secret', {}).get('name')) == secret for s in sources):
            volumes.add(v['name'])
    found += ['volume:' + m['name'] for m in container.get('volumeMounts', []) if m['name'] in volumes]
    return found


def local_config(port):
    """The deployed config with only the upstream swapped for the plain-HTTP fake on loopback."""
    config = envoy_config()
    config['static_resources']['listeners'][0]['address']['socket_address']['port_value'] = port
    cluster = config['static_resources']['clusters'][0]
    del cluster['transport_socket']
    cluster['type'] = 'STATIC'
    cluster.pop('dns_lookup_family', None)
    cluster['load_assignment']['endpoints'][0]['lb_endpoints'][0]['endpoint']['address']['socket_address'] = {
        'address': '127.0.0.1', 'port_value': 3000}
    return yaml.safe_dump(config)


class ManifestTest(unittest.TestCase):
    def test_only_the_relay_references_the_secret(self):
        spec, containers = deployment()
        everyone = list(containers.values()) + spec.get('initContainers', [])
        self.assertEqual({c['name'] for c in everyone if secret_references(spec, c, SECRET)}, {'clef2-auth-proxy'})
        self.assertFalse(spec.get('shareProcessNamespace', False))

    def test_secret_comes_from_the_trial_ssm_key(self):
        docs = [d for d in yaml.safe_load_all(EXTERNAL_SECRET.read_text()) if d]
        es = [d for d in docs if d['metadata']['name'] == SECRET]
        self.assertEqual(len(es), 1)
        self.assertEqual([x['remoteRef']['key'] for x in es[0]['spec']['data']], [SSM_KEY])
        self.assertIn('clef2-auth-proxy-envoy.yaml', yaml.safe_load(KUSTOMIZATION.read_text())['resources'])

    def test_relay_is_confined_and_loopback_only(self):
        _, containers = deployment()
        relay = containers['clef2-auth-proxy']
        context = relay['securityContext']
        self.assertTrue(context['readOnlyRootFilesystem'] and context['runAsNonRoot'])
        self.assertEqual(context['capabilities']['drop'], ['ALL'])
        self.assertFalse(context['allowPrivilegeEscalation'])
        self.assertNotIn('ports', relay)
        self.assertIn('--disable-hot-restart', relay['args'])
        config = envoy_config()
        self.assertNotIn('admin', config)
        self.assertNotIn('access_log', json.dumps(config))
        self.assertEqual([l['address']['socket_address'] for l in config['static_resources']['listeners']],
                         [{'address': '127.0.0.1', 'port_value': 13010}])

    def test_upstream_is_workers_ai_over_verified_tls(self):
        cluster = envoy_config()['static_resources']['clusters'][0]
        address = cluster['load_assignment']['endpoints'][0]['lb_endpoints'][0]['endpoint']['address']['socket_address']
        self.assertEqual(address, {'address': 'api.cloudflare.com', 'port_value': 443})
        tls = cluster['transport_socket']['typed_config']
        self.assertEqual(tls['sni'], 'api.cloudflare.com')
        validation = tls['common_tls_context']['validation_context']
        self.assertEqual(validation['match_typed_subject_alt_names'][0]['matcher'], {'exact': 'api.cloudflare.com'})
        self.assertTrue(validation['trusted_ca']['filename'])


class RelayBehaviourTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ids = []
        cls.temp = tempfile.TemporaryDirectory()
        directory = Path(cls.temp.name)
        _, deployed = deployment()
        relay = deployed['clef2-auth-proxy']
        for name, text in (('server.py', SERVER), ('client.py', CLIENT)):
            (directory / name).write_text(text)
        try:
            cls.backend = docker('create', '--name', 'boxp1315-' + uuid.uuid4().hex[:12], '--network', 'none',
                                 PYTHON, 'python3', '/server.py')
            cls.ids.append(cls.backend)
            for script in ('server.py', 'client.py'):
                docker('cp', str(directory / script), cls.backend + ':/' + script)
            docker('start', cls.backend)
            context = relay['securityContext']
            confined = ['--user', '%d:%d' % (context['runAsUser'], context['runAsGroup']), '--read-only', '--cap-drop', 'ALL']
            args = relay['args']
            assert args[:2] == ['-c', '/etc/envoy/envoy.yaml']
            cls.envoys = []
            # Two relays: one for the routing checks, one used only for the daily cap.
            for port in (13010, 13011):
                envoy = docker('create', '--network', 'container:' + cls.backend, '-e', 'CLEF2_CLOUDFLARE_API_TOKEN=' + SYNTHETIC_KEY,
                               *confined, '--entrypoint', relay['command'][0], relay['image'],
                               '--config-yaml', local_config(port), *args[2:])
                cls.ids.append(envoy)
                cls.envoys.append(envoy)
                docker('start', envoy)
            cls.wait_for(PROXY + '/ready-check')
            cls.wait_for(CAP_PROXY + '/ready-check')
        except Exception:
            cls.tearDownClass()
            raise

    @classmethod
    def tearDownClass(cls):
        if cls.ids:
            subprocess.run(['docker', 'rm', '-f', *cls.ids], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        cls.temp.cleanup()

    @classmethod
    def wait_for(cls, url):
        last = None
        for _ in range(60):
            try:
                last = cls.call('GET', url)
                if last[0] == 404:
                    return
            except (subprocess.CalledProcessError, ValueError) as error:
                last = getattr(error, 'stderr', error)
            time.sleep(0.5)
        raise AssertionError('%s did not start: %s' % (url, str(last)[-400:]))

    @classmethod
    def call(cls, method, url, headers=None, body=''):
        return json.loads(docker('exec', cls.backend, 'python3', '/client.py', method, url, json.dumps(headers or {}), body))

    def received(self):
        try:
            out = docker('exec', self.backend, 'cat', '/tmp/received.jsonl')
        except subprocess.CalledProcessError:
            return []
        return [json.loads(line) for line in out.splitlines()]

    def test_a_post_clef2_is_forwarded_with_the_key_replacing_the_callers(self):
        before = len(self.received())
        status, _, body = self.call('POST', PROXY + '/clef-2', {'Content-Type': 'application/json',
                                                                'Authorization': 'Bearer caller'}, FEATURES)
        self.assertEqual((status, json.loads(body)['result']['answers']['q']), (200, 0.37))
        new = self.received()[before:]
        self.assertEqual([(r['method'], r['path'], r['host'], r['authorization'], r['body']) for r in new],
                         [('POST', UPSTREAM_PATH, 'api.cloudflare.com', ['Bearer ' + SYNTHETIC_KEY], FEATURES)])

    def test_b_other_methods_and_paths_are_not_forwarded(self):
        before = len(self.received())
        for method, path in (('GET', '/clef-2'), ('PUT', '/clef-2'), ('POST', '/clef-2/x'), ('POST', '/client/v4/accounts'),
                             ('POST', UPSTREAM_PATH), ('POST', '/ai/run/@cf/meta/llama'), ('POST', '/clef-2?x=1/../../other')):
            status = self.call(method, PROXY + path, {'Content-Type': 'application/json'}, FEATURES if method != 'GET' else '')[0]
            if path.startswith('/clef-2?'):
                # The query string is not part of the path: still the one route, still forwarded to clef-2 only.
                self.assertEqual(status, 200, path)
            else:
                self.assertEqual(status, 404, (method, path))
        forwarded = self.received()[before:]
        self.assertTrue(all(r['path'].startswith(UPSTREAM_PATH) for r in forwarded), forwarded)

    def test_c_a_body_over_4kb_is_refused_and_not_forwarded(self):
        before = len(self.received())
        self.assertEqual(self.call('POST', PROXY + '/clef-2', {'Content-Type': 'application/json'}, 'x' * 4097)[0], 413)
        self.assertEqual(self.received()[before:], [])

    def test_d_the_31st_request_of_the_day_is_refused(self):
        before = len(self.received())
        statuses = [self.call('POST', CAP_PROXY + '/clef-2', {'Content-Type': 'application/json'}, FEATURES)[0] for _ in range(31)]
        # The readiness probe above used one token of this relay's bucket.
        self.assertEqual(statuses[:29], [200] * 29)
        self.assertEqual(statuses[29:], [429, 429])
        self.assertEqual(len(self.received()[before:]), 29)

    def test_z_neither_replies_nor_logs_contain_the_key(self):
        seen = [json.dumps(self.call('POST', PROXY + '/clef-2', {}, FEATURES)),
                json.dumps(self.call('GET', PROXY + '/other')),
                json.dumps(self.call('POST', PROXY + '/clef-2', {}, 'x' * 5000))]
        self.assertNotIn(SYNTHETIC_KEY, '\n'.join(seen))
        for container in self.envoys:
            logs = subprocess.run(['docker', 'logs', container], capture_output=True, text=True)
            self.assertNotIn(SYNTHETIC_KEY, logs.stdout + logs.stderr)


if __name__ == '__main__':
    unittest.main()
