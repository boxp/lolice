import json
import pathlib
import subprocess
import sys

root = pathlib.Path(sys.argv[1])
def objects(name):
    output = subprocess.check_output(['yq', '-o=json', '-I=0', '.', str(root / name)], text=True)
    return [json.loads(line) for line in output.splitlines() if line.strip() and line != '---']
def get(items, kind, name):
    return next(x for x in items if x.get('kind') == kind and x['metadata']['name'] == name)

studio, workspace, hermes = (objects(x) for x in ('kohako-studio', 'codex-workspace', 'hermes-agent'))
role = get(studio, 'ClusterRole', 'kohako-studio-tokenreview')
assert role['rules'] == [{'apiGroups': ['authentication.k8s.io'], 'resources': ['tokenreviews'], 'verbs': ['create']}]
binding = get(studio, 'ClusterRoleBinding', 'kohako-studio-tokenreview')
assert binding['roleRef']['name'] == 'kohako-studio-tokenreview'
assert binding['subjects'] == [{'kind': 'ServiceAccount', 'name': 'kohako-studio', 'namespace': 'kohako-studio'}]
policy = get(studio, 'NetworkPolicy', 'kohako-studio-web')['spec']
assert policy['selector'] == "app == 'kohako-studio' && component == 'web'"
assert set(policy['types']) == {'Ingress', 'Egress'}
allowed = {(r['source']['namespaceSelector'], r['source']['selector'], tuple(r['destination']['ports'])) for r in policy['ingress'] if r['action'] == 'Allow' and r['protocol'] == 'TCP'}
assert allowed == {("kubernetes.io/metadata.name == 'even-g2-lab'", "app == 'cloudflared'", (8080,)), ("kubernetes.io/metadata.name == 'codex-workspace'", "app == 'codex-workspace'", (8080,))}
assert len(policy['ingress']) == len(allowed)  # no other ingress, including other namespaces or ports
# BOXP-511: web only reaches DNS and the BFF; BFF accepts only web on 8787 and owns all other egress.
assert not any(r['destination'].get('selector') == "app == 'hermes-agent'" for r in policy['egress'])
assert any(r['destination'].get('selector') == "app == 'kohako-studio' && component == 'bff'" and r['destination']['ports'] == [8787] for r in policy['egress'])
policy = get(studio, 'NetworkPolicy', 'kohako-studio-bff')['spec']
assert policy['selector'] == "app == 'kohako-studio' && component == 'bff'" and set(policy['types']) == {'Ingress', 'Egress'}
# BOXP-657: besides web, only the G2 entrance Pod (even-g2-main) reaches 8787; the BFF then checks its SA token and the Owner's Access proof.
# BOXP-1040 TD-02: and the Even AI adapter (kohako-evenai); the BFF checks its SA token (principal evenai: send and read its own requests only).
# BOXP-1289: and Hermes (plugin kohako-attachments, POST /internal/v1/attachment-read with the Hermes API key).
assert policy['ingress'] == [{'action': 'Allow', 'protocol': 'TCP', 'source': {'selector': "app == 'kohako-studio' && component == 'web'"}, 'destination': {'ports': [8787]}}, {'action': 'Allow', 'protocol': 'TCP', 'source': {'namespaceSelector': "kubernetes.io/metadata.name == 'even-g2-lab'", 'selector': "app == 'even-g2-main'"}, 'destination': {'ports': [8787]}}, {'action': 'Allow', 'protocol': 'TCP', 'source': {'namespaceSelector': "kubernetes.io/metadata.name == 'even-g2-lab'", 'selector': "app == 'kohako-evenai'"}, 'destination': {'ports': [8787]}}, {'action': 'Allow', 'protocol': 'TCP', 'source': {'namespaceSelector': "kubernetes.io/metadata.name == 'hermes-agent'", 'selector': "app == 'hermes-agent'"}, 'destination': {'ports': [8787]}}, {'action': 'Allow', 'protocol': 'UDP', 'source': {'selector': "app == 'kohako-vrchat-osc-tunnel'"}, 'destination': {'ports': [9001]}}]
assert any(r['destination'].get('selector') == "app == 'hermes-agent'" and r['destination']['ports'] == [8642] for r in policy['egress'])
# BOXP-1289: the Hermes plugin kohako-attachments pulls attachment text slices from the BFF (the BFF checks the API key and the session).
hermes_bff = [r for r in get(hermes, 'NetworkPolicy', 'hermes-agent-network-policy')['spec']['egress'] if r['destination'].get('selector') == "app == 'kohako-studio' && component == 'bff'"]
assert hermes_bff == [{'action': 'Allow', 'protocol': 'TCP', 'source': {}, 'destination': {'selector': "app == 'kohako-studio' && component == 'bff'", 'namespaceSelector': "kubernetes.io/metadata.name == 'kohako-studio'", 'ports': [8787]}}], hermes_bff
assert not any(x.get('kind') == 'Deployment' and x['metadata']['name'] == 'kohako-studio' for x in studio)
bff_deploy = get(studio, 'Deployment', 'kohako-studio-bff')
assert bff_deploy['spec']['replicas'] == 1  # single writer (RWO PVC + JSON store)
deploy = bff_deploy['spec']['template']['spec']
assert deploy['serviceAccountName'] == 'kohako-studio'
bff = next(c for c in deploy['containers'] if c['name'] == 'bff')
env = {x['name']: x.get('value') for x in bff['env']}
assert env['KOHAKO_ACCESS_AUD'] == 'bd491ea940b2fe8ced4ff62699c58a02bce6919da7986a513189fc44e9caec85'
assert env['KOHAKO_VERIFIER_ENABLED'] == 'true'
# BOXP-1218 TD-01: verifier-only model comparison (6.2 Sol vs 6.3 Astra); the Hermes default stays as is.
assert env['KOHAKO_VERIFY_MODELS'] == 'openai-codex:gpt-6.2-sol,openai-codex:gpt-6.3-astra'
# BOXP-524: keep in-cluster Whisper for Studio, watch and rollback.
assert env['KOHAKO_STT_URL'] == 'http://kohako-stt.even-g2-lab.svc.cluster.local:8080'
assert env['KOHAKO_HAAS_URL'] == 'http://kohako-stt-haas.even-g2-lab.svc.cluster.local:8080'
bff_policy = get(studio, 'NetworkPolicy', 'kohako-studio-bff')['spec']
assert [r['destination'] for r in bff_policy['egress'] if r['destination'].get('selector') == "app == 'kohako-stt'"] == [{'selector': "app == 'kohako-stt'", 'namespaceSelector': "kubernetes.io/metadata.name == 'even-g2-lab'", 'ports': [8080]}]
ws = get(workspace, 'Deployment', 'codex-workspace')['spec']['template']['spec']
volume = next(x for x in ws['volumes'] if x['name'] == 'kohako-bff-verifier')
assert volume['projected']['sources'] == [{'serviceAccountToken': {'audience': 'kohako-bff-verifier', 'expirationSeconds': 3600, 'path': 'token'}}]
mounts = [(c['name'], m) for c in ws['containers'] for m in c.get('volumeMounts', []) if m['name'] == 'kohako-bff-verifier']
# BOXP-715 (Owner 承認・選択B): 検証用 token は workspace と task-board-runner の 2 つだけに渡す。ほかの container には渡さない。
verifier_mount = {'name': 'kohako-bff-verifier', 'mountPath': '/var/run/secrets/kohako-bff-verifier', 'readOnly': True}
assert mounts == [('workspace', verifier_mount), ('task-board-runner', verifier_mount)]
# BOXP-501: notification ingest token is audience-bound and mounted only into the event dispatcher.
volume = next(x for x in ws['volumes'] if x['name'] == 'kohako-bff-notifier')
assert volume['projected']['sources'] == [{'serviceAccountToken': {'audience': 'kohako-bff-notifier', 'expirationSeconds': 3600, 'path': 'token'}}]
mounts = [(c['name'], m) for c in ws['containers'] for m in c.get('volumeMounts', []) if m['name'] == 'kohako-bff-notifier']
assert mounts == [('task-board-event-dispatcher', {'name': 'kohako-bff-notifier', 'mountPath': '/var/run/secrets/kohako-bff-notifier', 'readOnly': True})]
assert env['KOHAKO_DATA_DIR'] == '/data' and env['KOHAKO_NOTIFIER_ENABLED'] == 'true' and env['KOHAKO_NOTIFIER_USERNAME'] == 'system:serviceaccount:codex-workspace:codex-workspace'
# BOXP-944 CD-03: the telop token goes only to kohako-telop-relay, and the BFF accepts it.
volume = next(x for x in ws['volumes'] if x['name'] == 'kohako-bff-telop')
assert volume['projected']['sources'] == [{'serviceAccountToken': {'audience': 'kohako-bff-telop', 'expirationSeconds': 3600, 'path': 'token'}}]
mounts = [(c['name'], m) for c in ws['containers'] + ws.get('initContainers', []) for m in c.get('volumeMounts', []) if m['name'] == 'kohako-bff-telop']
assert mounts == [('kohako-telop-relay', {'name': 'kohako-bff-telop', 'mountPath': '/var/run/secrets/kohako-bff-telop', 'readOnly': True})]
assert env['KOHAKO_TELOP_ENABLED'] == 'true' and env['KOHAKO_TELOP_USERNAME'] == 'system:serviceaccount:codex-workspace:codex-workspace'
# BOXP-1474: the talk trial token goes only to kohako-talk-relay; the start time is fixed (72 hours from it, in the BFF).
volume = next(x for x in ws['volumes'] if x['name'] == 'kohako-bff-talk')
assert volume['projected']['sources'] == [{'serviceAccountToken': {'audience': 'kohako-bff-talk', 'expirationSeconds': 3600, 'path': 'token'}}]
mounts = [(c['name'], m) for c in ws['containers'] + ws.get('initContainers', []) for m in c.get('volumeMounts', []) if m['name'] == 'kohako-bff-talk']
assert mounts == [('kohako-talk-relay', {'name': 'kohako-bff-talk', 'mountPath': '/var/run/secrets/kohako-bff-talk', 'readOnly': True})]
assert env['KOHAKO_TALK_START_AT'] == '2026-12-28T15:00:00+09:00' and env['KOHAKO_TALK_USERNAME'] == 'system:serviceaccount:codex-workspace:codex-workspace'
assert {'name': 'data', 'mountPath': '/data'} in bff['volumeMounts']
assert bff_deploy['spec']['strategy'] == {'type': 'Recreate'}
web_deploy = get(studio, 'Deployment', 'kohako-studio-web')
assert web_deploy['spec']['replicas'] >= 2 and web_deploy['spec']['strategy'] == {'type': 'RollingUpdate', 'rollingUpdate': {'maxSurge': 1, 'maxUnavailable': 0}}
web_spec = web_deploy['spec']['template']['spec']
# BOXP-511: web replicas must land on distinct nodes (soft spread let descheduler RemoveDuplicates loop on one node).
assert web_spec['topologySpreadConstraints'] == [{'maxSkew': 1, 'topologyKey': 'kubernetes.io/hostname', 'whenUnsatisfiable': 'DoNotSchedule', 'nodeTaintsPolicy': 'Honor', 'labelSelector': {'matchLabels': {'app': 'kohako-studio', 'component': 'web'}}}]
assert web_spec.get('automountServiceAccountToken') is False and not any(v.get('persistentVolumeClaim') for v in web_spec.get('volumes', []))
assert get(studio, 'PodDisruptionBudget', 'kohako-studio-web')['spec'] == {'minAvailable': 1, 'selector': {'matchLabels': {'app': 'kohako-studio', 'component': 'web'}}}
assert get(studio, 'Service', 'kohako-studio')['spec']['selector'] == {'app': 'kohako-studio', 'component': 'web'}
assert get(studio, 'Service', 'kohako-studio-bff')['spec']['selector'] == {'app': 'kohako-studio', 'component': 'bff'}
assert next(x for x in deploy['volumes'] if x['name'] == 'data')['persistentVolumeClaim'] == {'claimName': 'kohako-studio-data'}
assert get(studio, 'PersistentVolumeClaim', 'kohako-studio-data')['spec']['accessModes'] == ['ReadWriteOnce']
def permits(policy, side, namespace, selector, port):
    for rule in policy[side]:
        peer = rule['source' if side == 'ingress' else 'destination']
        dest = rule['destination']
        if rule.get('action') == 'Allow' and rule.get('protocol') == 'TCP' and peer.get('namespaceSelector') == f"kubernetes.io/metadata.name == '{namespace}'" and peer.get('selector') == f"app == '{selector}'" and port in dest.get('ports', []):
            return True
    return False
assert permits(get(workspace, 'NetworkPolicy', 'codex-workspace-network-policy')['spec'], 'egress', 'kohako-studio', 'kohako-studio', 8080)
assert permits(get(hermes, 'NetworkPolicy', 'hermes-agent-api-ingress')['spec'], 'ingress', 'kohako-studio', 'kohako-studio', 8642)
# BOXP-1040 TD-02 stage 1: the home BFF path is only added; the running adapter keeps its Hermes path until stage 3.
assert permits(get(hermes, 'NetworkPolicy', 'hermes-agent-api-ingress')['spec'], 'ingress', 'even-g2-lab', 'kohako-evenai', 8642)
# BOXP-504: kohako-home status strip reads only the read-only Task Board projection (8090) and AI metrics (9464).
for port in (8090, 9464):
    assert permits(policy, 'egress', 'codex-workspace', 'codex-workspace', port)
    assert permits(get(workspace, 'NetworkPolicy', 'codex-workspace-network-policy')['spec'], 'ingress', 'kohako-studio', 'kohako-studio', port)
assert not permits(get(workspace, 'NetworkPolicy', 'codex-workspace-network-policy')['spec'], 'ingress', 'kohako-studio', 'kohako-studio', 8080)
# BOXP-982: the board / ticket Markdown port (8091) is reachable from the kohako-home BFF only, never from the G2 BFF.
assert permits(policy, 'egress', 'codex-workspace', 'codex-workspace', 8091)
assert permits(get(workspace, 'NetworkPolicy', 'codex-workspace-network-policy')['spec'], 'ingress', 'kohako-studio', 'kohako-studio', 8091)
assert not permits(get(workspace, 'NetworkPolicy', 'codex-workspace-network-policy')['spec'], 'ingress', 'even-g2-lab', 'even-g2-main', 8091)
secret_role = get(hermes, 'Role', 'kohako-api-server-key-reader')
assert secret_role['rules'] == [{'apiGroups': [''], 'resources': ['secrets'], 'resourceNames': ['hermes-agent-api-server-key'], 'verbs': ['get']}]
assert {'kind': 'ServiceAccount', 'name': 'kohako-api-server-key-reader', 'namespace': 'kohako-studio'} in get(hermes, 'RoleBinding', 'kohako-api-server-key-reader')['subjects']
# BOXP-657: principal g2 is read-only, bound to the dedicated G2 ServiceAccount and to the glasses' Access AUD (not the home AUD).
assert env['KOHAKO_KANBAN_BASE_URL'] == 'http://codex-task-board-kanban.codex-workspace.svc.cluster.local:8091'
# BOXP-1017 段2: 家のノートのプレビューは盤と同じ 8091 の読み取り口（GET /notes）だけを読む。
assert env['KOHAKO_NOTE_BASE_URL'] == 'http://codex-task-board-kanban.codex-workspace.svc.cluster.local:8091'
assert env['KOHAKO_G2_MODE'] == 'read' and env['KOHAKO_G2_USERNAME'] == 'system:serviceaccount:even-g2-lab:kohako-g2-bff'
assert env['KOHAKO_G2_ACCESS_AUD'] and env['KOHAKO_G2_ACCESS_AUD'] != env['KOHAKO_ACCESS_AUD']
# BOXP-1040 TD-02: principal evenai uses the BFF's built-in default (the dedicated adapter SA, arch#16267);
# the BFF Deployment is not changed here, so this PR does not restart the single-replica Recreate BFF.
assert 'KOHAKO_EVENAI_USERNAME' not in env
g2 = objects('even-g2-lab')
# BOXP-1040 TD-02 stage 1: the adapter may reach both the home BFF (new) and Hermes (running path), so neither app sync order can cut it off.
evenai_np = get(g2, 'NetworkPolicy', 'kohako-evenai-network-policy')['spec']
allowed = [(r['destination'].get('namespaceSelector'), r['destination'].get('selector'), r['destination'].get('ports')) for r in evenai_np['egress'] if r.get('action') == 'Allow' and r.get('protocol') == 'TCP']
assert not any(r.get('action') != 'Allow' for r in evenai_np['egress'])  # no Deny rule can shadow the two paths
assert ("kubernetes.io/metadata.name == 'kohako-studio'", "app == 'kohako-studio' && component == 'bff'", [8787]) in allowed
assert ("kubernetes.io/metadata.name == 'hermes-agent'", "app == 'hermes-agent'", [8642]) in allowed
# stage 2: the adapter uses only the home BFF (principal evenai, projected SA token); it holds no Hermes key.
evenai_pod = get(g2, 'Deployment', 'kohako-evenai')['spec']['template']['spec']
evenai_env = {e['name']: e for e in evenai_pod['containers'][0]['env']}
assert evenai_env['KOHAKO_EVENAI_HOME_URL']['value'] == 'http://kohako-studio-bff.kohako-studio.svc.cluster.local:8787'
assert evenai_env['KOHAKO_EVENAI_HOME_TOKEN_FILE']['value'] == '/var/run/secrets/kohako-home/token'
assert not any(n.startswith('KOHAKO_HERMES_') for n in evenai_env)
assert evenai_pod['serviceAccountName'] == 'kohako-evenai' and evenai_pod['automountServiceAccountToken'] is False
home_vol = next(v for v in evenai_pod['volumes'] if v['name'] == 'kohako-home-token')
assert home_vol['projected']['sources'] == [{'serviceAccountToken': {'audience': 'kohako-bff-evenai', 'expirationSeconds': 600, 'path': 'token'}}]
assert 'kohako-hermes-api-key' not in str(evenai_pod)
assert get(g2, 'ServiceAccount', 'kohako-g2-bff').get('automountServiceAccountToken') is False
# BOXP-1040 TD-02: the adapter's dedicated SA exists, mounts no default token and has no RBAC.
assert get(g2, 'ServiceAccount', 'kohako-evenai').get('automountServiceAccountToken') is False
assert not any(s.get('name') == 'kohako-evenai' and s.get('namespace') == 'even-g2-lab' for x in g2 + studio if x.get('kind') in ('RoleBinding', 'ClusterRoleBinding') for s in x.get('subjects', []))
assert not any(s.get('name') == 'kohako-g2-bff' and s.get('namespace') == 'even-g2-lab' for x in g2 + studio if x.get('kind') in ('RoleBinding', 'ClusterRoleBinding') for s in x.get('subjects', []))  # no RBAC
g2_spec = get(g2, 'Deployment', 'even-g2-main')['spec']['template']['spec']
assert g2_spec['serviceAccountName'] == 'kohako-g2-bff' and g2_spec.get('automountServiceAccountToken') is False
volume = next(x for x in g2_spec['volumes'] if x['name'] == 'kohako-home-token')
assert volume['projected']['sources'] == [{'serviceAccountToken': {'audience': 'kohako-bff-g2', 'expirationSeconds': 600, 'path': 'token'}}]
# The token is mounted only into kohako-bff, never into the nginx (web) container.
mounts = [(c['name'], m) for c in g2_spec['containers'] for m in c.get('volumeMounts', []) if m['name'] == 'kohako-home-token']
assert mounts == [('kohako-bff', {'name': 'kohako-home-token', 'mountPath': '/var/run/secrets/kohako-home', 'readOnly': True})]
g2_egress = [r['destination'] for r in get(g2, 'NetworkPolicy', 'even-g2-main-network-policy')['spec']['egress'] if 'kohako-studio' in str(r['destination'])]
assert g2_egress == [{'selector': "app == 'kohako-studio' && component == 'bff'", 'namespaceSelector': "kubernetes.io/metadata.name == 'kohako-studio'", 'ports': [8787]}], g2_egress
# kohako-home board writes (stage 2a): the runner apply port 8092 and the BFF write entrance open together,
# sharing one in-cluster generated token that only task-board-runner and bff receive.
ws_policy = get(workspace, 'NetworkPolicy', 'codex-workspace-network-policy')['spec']
assert [p['port'] for p in get(workspace, 'Service', 'codex-task-board-kanban')['spec']['ports']] == [8091, 8092]
assert permits(ws_policy, 'ingress', 'kohako-studio', 'kohako-studio', 8092)
assert not permits(ws_policy, 'ingress', 'even-g2-lab', 'even-g2-main', 8092)
assert not any(rule.get('action') == 'Allow' and 8092 in rule['destination'].get('ports', []) and rule['source'].get('selector') != "app == 'kohako-studio'" for rule in ws_policy['ingress'])
assert permits(policy, 'egress', 'codex-workspace', 'codex-workspace', 8092)
def secret_refs(containers, secret):
    return [(c['name'], e['name'], e['valueFrom']['secretKeyRef']['key']) for c in containers for e in c.get('env', []) if e.get('valueFrom', {}).get('secretKeyRef', {}).get('name') == secret]
runner = next(c for c in ws['containers'] if c['name'] == 'task-board-runner')
runner_env = {x['name']: x.get('value') for x in runner['env']}
assert runner_env['CODEX_TASK_BOARD_HOME_APPLY_PORT'] == '8092'
assert secret_refs(ws['containers'] + ws.get('initContainers', []), 'codex-task-board-home-apply') == [('task-board-runner', 'CODEX_TASK_BOARD_HOME_APPLY_TOKEN', 'password')]
assert env['KOHAKO_KANBAN_APPLY_URL'] == 'http://codex-task-board-kanban.codex-workspace.svc.cluster.local:8092/apply'
studio_deploys = [x['spec']['template']['spec'] for x in studio if x.get('kind') == 'Deployment']
assert [ref for d in studio_deploys for ref in secret_refs(d['containers'] + d.get('initContainers', []), 'kohako-kanban-apply-token')] == [('bff', 'KOHAKO_KANBAN_APPLY_TOKEN', 'password')]
generator = get(workspace, 'Password', 'codex-task-board-home-apply')['spec']
assert generator['length'] == 48 and generator['symbols'] == 0
source = get(workspace, 'ExternalSecret', 'codex-task-board-home-apply')['spec']
assert source['refreshInterval'] == '0' and source['target']['name'] == 'codex-task-board-home-apply'
assert get(workspace, 'Role', 'kohako-home-apply-secret-reader')['rules'] == [{'apiGroups': [''], 'resources': ['secrets'], 'resourceNames': ['codex-task-board-home-apply'], 'verbs': ['get']}]
assert get(workspace, 'RoleBinding', 'kohako-home-apply-secret-reader')['subjects'] == [{'kind': 'ServiceAccount', 'name': 'kohako-home-apply-reader', 'namespace': 'kohako-studio'}]
assert get(studio, 'ServiceAccount', 'kohako-home-apply-reader').get('automountServiceAccountToken') is False
store = get(studio, 'SecretStore', 'codex-task-board-home-apply')['spec']['provider']['kubernetes']
assert store['remoteNamespace'] == 'codex-workspace' and store['auth'] == {'serviceAccount': {'name': 'kohako-home-apply-reader'}}
copy = get(studio, 'ExternalSecret', 'kohako-kanban-apply-token')['spec']
assert copy['target']['name'] == 'kohako-kanban-apply-token' and copy['data'] == [{'secretKey': 'password', 'remoteRef': {'key': 'codex-task-board-home-apply', 'property': 'password'}}]
# BOXP-1029: the Drama-3 trial voice is removed from the BFF, but its model data PVC is kept (not pruned).
assert not any('drama3' in x['metadata']['name'] and x.get('kind') != 'PersistentVolumeClaim' for x in studio)
assert get(studio, 'PersistentVolumeClaim', 'kohako-studio-drama3-data')['spec']['resources']['requests']['storage'] == '30Gi'
bff_env = [e['name'] for c in get(studio, 'Deployment', 'kohako-studio-bff')['spec']['template']['spec']['containers'] for e in c.get('env', [])]
assert 'KOHAKO_TTS_DRAMA3_URL' not in bff_env and 'KOHAKO_TTS_URL' in bff_env
# BOXP-1403: VRChat contact OSC (UDP 9001). ClusterIP only (no LAN / public exposure), reached only from its own QUIC tunnel Pod,
# which accepts nothing itself and can only go to DNS, the BFF port and Cloudflare.
osc = get(studio, 'Service', 'kohako-vrchat-osc')['spec']
assert osc == {'type': 'ClusterIP', 'clusterIP': '10.104.181.161', 'selector': {'app': 'kohako-studio', 'component': 'bff'}, 'ports': [{'name': 'vrchat-osc', 'protocol': 'UDP', 'port': 9001, 'targetPort': 'vrchat-osc'}]}
assert {'name': 'vrchat-osc', 'containerPort': 9001, 'protocol': 'UDP'} in bff['ports'] and env['KOHAKO_VRCHAT_OSC_PORT'] == '9001'
assert not any(x.get('kind') == 'Service' and x['spec'].get('type', 'ClusterIP') != 'ClusterIP' for x in studio)
assert not any(p.get('hostPort') for d in studio_deploys for c in d['containers'] for p in c.get('ports', [])) and not any(d.get('hostNetwork') for d in studio_deploys)
osc_np = get(studio, 'NetworkPolicy', 'kohako-vrchat-osc-tunnel')['spec']
assert osc_np['selector'] == "app == 'kohako-vrchat-osc-tunnel'" and osc_np['types'] == ['Ingress', 'Egress'] and not osc_np.get('ingress')
private = {'10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16'}
assert [(r['protocol'], r['destination'].get('selector'), r['destination']['ports']) for r in osc_np['egress']] == [('UDP', "k8s-app == 'kube-dns'", [53]), ('TCP', "k8s-app == 'kube-dns'", [53]), ('UDP', "app == 'kohako-studio' && component == 'bff'", [9001]), ('UDP', None, [7844])]
assert private <= set(osc_np['egress'][-1]['destination']['notNets'])
osc_pod = get(studio, 'Deployment', 'kohako-vrchat-osc-tunnel')['spec']['template']
assert osc_pod['metadata']['labels'] == {'app': 'kohako-vrchat-osc-tunnel'} and osc_pod['spec']['automountServiceAccountToken'] is False
osc_args = osc_pod['spec']['containers'][0]['args']
assert osc_args[osc_args.index('--protocol') + 1] == 'quic'  # cloudflared carries private UDP only over QUIC
print('kohako-studio render checks passed')
