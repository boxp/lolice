"""BOXP-803: the Grafana read key stays out of the containers where agents run.

Expected results come from the spec (vault: Projects/codex-workspace-grafana-credential/spec.md,
rules R1-R7 and its example table), not from the implementation. Only synthetic values are
used: a fake Grafana on loopback and a made-up key. The deployed Envoy and mcp-grafana
digests run in containers without any network.
"""
import json
from pathlib import Path
import subprocess
import tempfile
import textwrap
import time
import unittest
import uuid

import yaml

ROOT = Path(__file__).resolve().parents[2]
DEPLOYMENT = ROOT / 'argoproj/codex-workspace/deployment.yaml'
ENVOY_CONFIG = ROOT / 'argoproj/codex-workspace/grafana-auth-proxy-envoy.yaml'
HERMES_DEPLOYMENT = ROOT / 'argoproj/hermes-agent/deployment.yaml'
PYTHON = 'python:3.12-slim@sha256:6b25cbe6577518889d553cdd5a5da97d259348d8f6e45b527dd731caaba27a07'

SECRET = 'codex-workspace-grafana'
SYNTHETIC_KEY = 'glsa_SYNTHETICboxp803notarealkey0000_deadbeef'
PLACEHOLDER = 'injected-by-grafana-auth-proxy'
PROXY_URL = 'http://127.0.0.1:13000'
AGENT_CONTAINERS = ('workspace', 'codex-cron-scheduler', 'task-board-runner')
SECRET_HOLDERS = {'grafana-auth-proxy', 'task-board-langfuse-exporter'}

# A fake Grafana. What it received is kept in a file inside its own container and is
# never echoed back, as with the real one.
SERVER = '''
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
import json
class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    def reply(self):
        length = int(self.headers.get('Content-Length') or 0)
        body = self.rfile.read(length).decode() if length else ''
        with open('/tmp/received.jsonl', 'a') as f:
            f.write(json.dumps({'method': self.command, 'path': self.path, 'body': body,
                                'authorization': self.headers.get_all('Authorization') or []}) + '\\n')
        path = self.path.split('?')[0]
        if path == '/api/fail401': status, data = 401, {'message': 'invalid API key'}
        elif path == '/api/fail500': status, data = 500, {'message': 'boom'}
        elif path == '/api/search': status, data = 401, {'message': 'invalid API key'}
        elif path == '/api/datasources':
            status, data = 200, [{'id': 1, 'uid': 'synthetic-prom', 'name': 'synthetic', 'type': 'prometheus',
                                  'url': 'http://prometheus.invalid', 'access': 'proxy', 'isDefault': True}]
        elif path.startswith('/api/datasources/proxy/'): status, data = 200, {'status': 'success', 'data': {'alerts': []}}
        else: status, data = 200, {}
        out = json.dumps(data).encode()
        self.send_response(status); self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(out))); self.end_headers(); self.wfile.write(out)
    do_GET = do_POST = do_PUT = do_DELETE = reply
    def log_message(self, *args): pass
ThreadingHTTPServer(('127.0.0.1', 3000), Handler).serve_forever()
'''

# Prints everything a caller can see: status, response headers and body.
CLIENT = '''
import json, sys, urllib.request, urllib.error
method, url, headers, body = sys.argv[1], sys.argv[2], json.loads(sys.argv[3]), sys.argv[4]
request = urllib.request.Request(url, data=body.encode() if body else None, method=method, headers=headers)
try:
    with urllib.request.urlopen(request, timeout=20) as r: print(json.dumps([r.status, dict(r.headers), r.read().decode()]))
except urllib.error.HTTPError as e: print(json.dumps([e.code, dict(e.headers), e.read().decode()]))
'''

# A minimal MCP streamable-http client: initialize, then one request. Prints the raw replies.
MCP_CLIENT = '''
import json, sys, urllib.request, urllib.error
url, method, params = sys.argv[1], sys.argv[2], json.loads(sys.argv[3])
def post(payload, session=None):
    headers = {'Content-Type': 'application/json', 'Accept': 'application/json, text/event-stream'}
    if session: headers['Mcp-Session-Id'] = session
    request = urllib.request.Request(url, data=json.dumps(payload).encode(), method='POST', headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=30) as r: return r.status, dict(r.headers), r.read().decode()
    except urllib.error.HTTPError as e: return e.code, dict(e.headers), e.read().decode()
status, headers, body = post({'jsonrpc': '2.0', 'id': 1, 'method': 'initialize', 'params': {
    'protocolVersion': '2025-03-26', 'capabilities': {}, 'clientInfo': {'name': 'boxp803', 'version': '0'}}})
session = {k.lower(): v for k, v in headers.items()}.get('mcp-session-id')
post({'jsonrpc': '2.0', 'method': 'notifications/initialized'}, session)
print(json.dumps([[status, headers, body], list(post({'jsonrpc': '2.0', 'id': 2, 'method': method, 'params': params}, session))]))
'''


def docker(*args):
    return subprocess.check_output(['docker', *args], text=True, stderr=subprocess.PIPE).strip()


def containers(path):
    spec = yaml.safe_load(path.read_text())['spec']['template']['spec']
    return spec, {c['name']: c for c in spec['containers']}


def confined(container):
    """docker flags for the container's securityContext: same user, read-only root, no capabilities."""
    context = container['securityContext']
    assert context['readOnlyRootFilesystem'] and context['capabilities']['drop'] == ['ALL']
    return ['--user', '%d:%d' % (context['runAsUser'], context['runAsGroup']), '--read-only', '--cap-drop', 'ALL']


def env_of(container):
    return {e['name']: e for e in container.get('env', [])}


def secret_references(spec, container, secret):
    """Every way a container could receive the Secret: env, envFrom and a mounted volume."""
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


class ManifestBoundaryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.spec, cls.containers = containers(DEPLOYMENT)

    def test_r1_only_the_proxy_and_the_exporter_reference_the_secret(self):
        holders = {name for name, c in self.containers.items() if secret_references(self.spec, c, SECRET)}
        holders |= {c['name'] for c in self.spec.get('initContainers', []) if secret_references(self.spec, c, SECRET)}
        self.assertEqual(holders, SECRET_HOLDERS)

    def test_r4_agent_containers_get_the_proxy_url_and_a_fixed_non_secret_value(self):
        for name in AGENT_CONTAINERS:
            env = env_of(self.containers[name])
            self.assertEqual(env['GRAFANA_URL'].get('value'), PROXY_URL, name)
            self.assertEqual(env['GRAFANA_SERVICE_ACCOUNT_TOKEN'], {
                'name': 'GRAFANA_SERVICE_ACCOUNT_TOKEN', 'value': PLACEHOLDER}, name)

    def test_r2_r3_proxy_listens_on_loopback_without_admin_or_access_log(self):
        config = yaml.safe_load(yaml.safe_load(ENVOY_CONFIG.read_text())['data']['envoy.yaml'])
        self.assertNotIn('admin', config)
        self.assertNotIn('access_log', json.dumps(config))
        addresses = [l['address']['socket_address'] for l in config['static_resources']['listeners']]
        self.assertEqual(addresses, [{'address': '127.0.0.1', 'port_value': 13000}])
        endpoint = config['static_resources']['clusters'][0]['load_assignment']['endpoints'][0]['lb_endpoints'][0]
        self.assertEqual(endpoint['endpoint']['address']['socket_address'],
                         {'address': 'grafana.monitoring.svc.cluster.local', 'port_value': 3000})
        self.assertNotIn('ports', self.containers['grafana-auth-proxy'])

    def test_r5_mcp_sidecar_reaches_grafana_through_the_proxy_read_only(self):
        mcp = self.containers['grafana-mcp']
        env = env_of(mcp)
        self.assertEqual(env['GRAFANA_URL'].get('value'), PROXY_URL)
        self.assertEqual(env['GRAFANA_SERVICE_ACCOUNT_TOKEN'].get('value'), PLACEHOLDER)
        self.assertIn('--disable-write', mcp['args'])
        self.assertEqual(mcp['args'][mcp['args'].index('--address') + 1], '127.0.0.1:13001')
        _, hermes = containers(HERMES_DEPLOYMENT)
        self.assertEqual(mcp['image'], hermes['grafana-mcp']['image'])
        self.assertEqual([a for a in mcp['args'] if a != '127.0.0.1:13001'],
                         [a for a in hermes['grafana-mcp']['args'] if a != '127.0.0.1:8000'])

    def test_r6_process_namespace_is_not_shared(self):
        self.assertFalse(self.spec.get('shareProcessNamespace', False))
        self.assertFalse(self.spec.get('hostPID', False))

    def test_hermes_keeps_the_key_in_its_mcp_sidecar_only(self):
        spec, hermes = containers(HERMES_DEPLOYMENT)
        everyone = list(hermes.values()) + spec.get('initContainers', [])
        holders = {c['name'] for c in everyone if secret_references(spec, c, 'hermes-agent-grafana')}
        self.assertEqual(holders, {'grafana-mcp'})
        self.assertFalse(spec.get('shareProcessNamespace', False))


class ProxyBehaviourTest(unittest.TestCase):
    """Runs the deployed digests against the fake Grafana with the synthetic key."""

    @classmethod
    def setUpClass(cls):
        cls.ids = []
        cls.temp = tempfile.TemporaryDirectory()
        directory = Path(cls.temp.name)
        _, deployed = containers(DEPLOYMENT)
        proxy, mcp = deployed['grafana-auth-proxy'], deployed['grafana-mcp']
        _, hermes = containers(HERMES_DEPLOYMENT)
        config = yaml.safe_load(ENVOY_CONFIG.read_text())['data']['envoy.yaml']
        config = (config.replace('type: STRICT_DNS', 'type: STATIC')
                  .replace('address: grafana.monitoring.svc.cluster.local', 'address: 127.0.0.1'))
        # The same proxy in front of a Grafana that cannot be reached (nothing listens on 3999).
        down = config.replace('port_value: 13000', 'port_value: 13002').replace('port_value: 3000', 'port_value: 3999')
        for name, text in (('server.py', SERVER), ('client.py', CLIENT), ('mcp_client.py', MCP_CLIENT)):
            (directory / name).write_text(text)
        try:
            name = 'boxp803-' + uuid.uuid4().hex[:12]
            cls.backend = docker('create', '--name', name, '--network', 'none', PYTHON, 'python3', '/server.py')
            cls.ids.append(cls.backend)
            for script in ('server.py', 'client.py', 'mcp_client.py'):
                docker('cp', str(directory / script), cls.backend + ':/' + script)
            docker('start', cls.backend)
            shared = ['--network', 'container:' + cls.backend]
            key = ['-e', 'GRAFANA_SERVICE_ACCOUNT_TOKEN=' + SYNTHETIC_KEY]
            cls.envoys = []
            # The root filesystem is read-only as deployed, so the config is passed as an argument instead
            # of the mounted file. Two Envoys share one network namespace here, so each has its own base id.
            args = proxy['args']
            assert args[:2] == ['-c', '/etc/envoy/envoy.yaml']
            for base_id, text in enumerate((config, down)):
                envoy = docker('create', *shared, *key, *confined(proxy), '--entrypoint', proxy['command'][0], proxy['image'],
                               '--config-yaml', text, *args[2:], '--base-id', str(base_id))
                cls.ids.append(envoy)
                cls.envoys.append(envoy)
                docker('start', envoy)
            # R5: the codex-workspace MCP sidecar exactly as deployed (fixed value, through the proxy).
            cls.mcp = docker('create', *shared, *confined(mcp), '-e', 'GRAFANA_URL=' + PROXY_URL,
                             '-e', 'GRAFANA_SERVICE_ACCOUNT_TOKEN=' + PLACEHOLDER,
                             '--entrypoint', mcp['command'][0], mcp['image'], *mcp['args'])
            # Hermes: its MCP sidecar holds the key itself and talks to Grafana directly.
            cls.hermes_mcp = docker('create', *shared, *confined(hermes['grafana-mcp']), '-e', 'GRAFANA_URL=http://127.0.0.1:3000', *key,
                                    '--entrypoint', hermes['grafana-mcp']['command'][0], hermes['grafana-mcp']['image'],
                                    *hermes['grafana-mcp']['args'])
            for container in (cls.mcp, cls.hermes_mcp):
                cls.ids.append(container)
                docker('start', container)
            cls.wait_for(PROXY_URL + '/api/health')
            cls.wait_for('http://127.0.0.1:13002/api/health', expected=503)
            for port in (13001, 8000):
                cls.wait_for('http://127.0.0.1:%d/mcp' % port, expected=None)
        except Exception:
            cls.tearDownClass()
            raise

    @classmethod
    def tearDownClass(cls):
        if cls.ids:
            subprocess.run(['docker', 'rm', '-f', *cls.ids], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        cls.temp.cleanup()

    @classmethod
    def wait_for(cls, url, expected=200):
        last = None
        for _ in range(60):
            try:
                last = cls.call('GET', url)
                if expected is None or last[0] == expected:
                    return
            except (subprocess.CalledProcessError, ValueError) as error:
                last = getattr(error, 'stderr', error)
            time.sleep(0.5)
        raise AssertionError('%s did not answer as expected: %s' % (url, str(last)[-400:]))

    @classmethod
    def call(cls, method, url, headers=None, body=''):
        return json.loads(docker('exec', cls.backend, 'python3', '/client.py', method, url, json.dumps(headers or {}), body))

    def mcp_call(self, port, method, params):
        out = docker('exec', self.backend, 'python3', '/mcp_client.py', 'http://127.0.0.1:%d/mcp' % port, method, json.dumps(params))
        self.assertEqual(json.loads(out)[0][0], 200, out[:400])
        return out

    def received(self, path_prefix):
        rows = [json.loads(line) for line in docker('exec', self.backend, 'cat', '/tmp/received.jsonl').splitlines()]
        return [r for r in rows if r['path'].startswith(path_prefix)]

    def test_r2_adds_the_key_when_the_caller_sends_no_authorization(self):
        status, _, body = self.call('GET', PROXY_URL + '/api/datasources?marker=none')
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body)[0]['uid'], 'synthetic-prom')
        self.assertEqual([r['authorization'] for r in self.received('/api/datasources?marker=none')],
                         [['Bearer ' + SYNTHETIC_KEY]])

    def test_r2_replaces_whatever_the_caller_sent(self):
        for marker, sent in (('fixed', 'Bearer ' + PLACEHOLDER), ('other', 'Bearer x'), ('basic', 'Basic YTpi')):
            path = '/api/datasources?marker=' + marker
            self.assertEqual(self.call('GET', PROXY_URL + path, {'Authorization': sent})[0], 200)
            self.assertEqual([r['authorization'] for r in self.received(path)], [['Bearer ' + SYNTHETIC_KEY]], marker)

    def test_r7_post_query_and_body_pass_unchanged(self):
        path = '/api/datasources/proxy/uid/synthetic-prom/api/v1/query?marker=post'
        status, _, body = self.call('POST', PROXY_URL + path, {
            'Authorization': 'Bearer x', 'Content-Type': 'application/x-www-form-urlencoded'}, 'query=up%7Bjob%3D%22a%22%7D')
        self.assertEqual((status, json.loads(body)['status']), (200, 'success'))
        self.assertEqual([(r['method'], r['body'], r['authorization']) for r in self.received(path)],
                         [('POST', 'query=up%7Bjob%3D%22a%22%7D', ['Bearer ' + SYNTHETIC_KEY])])

    def test_r3_nothing_a_caller_sees_contains_the_key(self):
        seen = []
        for method, url, expected in (
                ('GET', PROXY_URL + '/api/datasources', 200),
                ('GET', PROXY_URL + '/api/fail401', 401),
                ('POST', PROXY_URL + '/api/fail500', 500),
                ('GET', 'http://127.0.0.1:13002/api/datasources', 503)):
            reply = self.call(method, url, {'Authorization': 'Bearer ' + PLACEHOLDER}, 'x=1' if method == 'POST' else '')
            self.assertEqual(reply[0], expected, url)
            seen.append(json.dumps(reply))
        self.assertNotIn(SYNTHETIC_KEY, '\n'.join(seen))

    def test_r5_mcp_reads_through_the_proxy_and_never_returns_the_key(self):
        before = len(self.received('/api/datasources'))
        listed = self.mcp_call(13001, 'tools/call', {'name': 'list_datasources', 'arguments': {}})
        self.assertIn('synthetic-prom', listed)
        new = self.received('/api/datasources')[before:]
        self.assertTrue(new)
        self.assertEqual({tuple(r['authorization']) for r in new}, {('Bearer ' + SYNTHETIC_KEY,)})
        tools = self.mcp_call(13001, 'tools/list', {})
        failed = self.mcp_call(13001, 'tools/call', {'name': 'search_dashboards', 'arguments': {'query': 'x'}})
        self.assertIn('401', failed)
        self.assertNotIn(SYNTHETIC_KEY, listed + tools + failed)
        self.assertNotIn(PLACEHOLDER, listed + failed)

    def test_hermes_mcp_holding_the_key_never_returns_it(self):
        listed = self.mcp_call(8000, 'tools/call', {'name': 'list_datasources', 'arguments': {}})
        self.assertIn('synthetic-prom', listed)
        failed = self.mcp_call(8000, 'tools/call', {'name': 'search_dashboards', 'arguments': {'query': 'x'}})
        self.assertIn('401', failed)
        unknown = self.mcp_call(8000, 'tools/call', {'name': 'no_such_tool', 'arguments': {}})
        self.assertNotIn(SYNTHETIC_KEY, listed + failed + unknown + self.mcp_call(8000, 'tools/list', {}))

    def test_z_r3_logs_do_not_contain_the_key(self):
        # Named to run last, after every request above has been made.
        for container in (*self.envoys, self.mcp, self.hermes_mcp):
            logs = subprocess.run(['docker', 'logs', container], capture_output=True, text=True)
            self.assertNotIn(SYNTHETIC_KEY, logs.stdout + logs.stderr)


if __name__ == '__main__':
    unittest.main()
