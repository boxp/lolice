# BOXP-1312: Cloudflare Workers AI の当日（UTC）neurons を Prometheus に出す exporter。
# 決まりは Obsidian vault の Projects/workers-ai-usage/spec.md。
# - トークン（Account Analytics Read のみ）を持つのはこの Pod だけ。/metrics には数値・対象日・取得時刻・失敗の種類だけを出す。
# - 値は GraphQL Analytics API の分析値（課金値ではない）。一度も成功していないとき・日付が変わったときは値を出さない（0 にしない）。
import datetime
import json
import math
import os
import re
import sys
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

ENDPOINT = 'https://api.cloudflare.com/client/v4/graphql'
PREFIX = 'cloudflare_workers_ai_'
BASIS = 'graphql_analytics'
ACCOUNT_RE = re.compile(r'[0-9a-f]{32}')
TYPE_QUERY = ('query($name: String!) { __type(name: $name) { name '
              'fields { name args { name type { ...T } } type { ...T } } inputFields { name } } } '
              'fragment T on __Type { kind name ofType { kind name ofType { kind name ofType { kind name ofType { kind name } } } } }')


class Failure(Exception):
    def __init__(self, reason, detail=''):
        super().__init__(reason)
        self.reason, self.detail = reason, detail


def utc_day(now):
    day = datetime.datetime.fromtimestamp(now, datetime.timezone.utc).date()
    start = int(datetime.datetime.combine(day, datetime.time(), datetime.timezone.utc).timestamp())
    return day.isoformat(), start


def iso(ts):
    return datetime.datetime.fromtimestamp(ts, datetime.timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')


def render(state, now):
    lines, declared = [], set()

    def metric(name, value, labels=None, help_text=''):
        full = PREFIX + name
        if full not in declared:
            lines.extend([f'# HELP {full} {help_text}', f'# TYPE {full} gauge'])
            declared.add(full)
        suffix = '{' + ','.join(f'{k}="{v}"' for k, v in labels.items()) + '}' if labels else ''
        lines.append(f'{full}{suffix} {value}')

    if 'last_attempt_at' in state:
        metric('usage_last_attempt_timestamp_seconds', state['last_attempt_at'], help_text='Last attempt to read Workers AI usage.')
        metric('usage_last_attempt_success', int(bool(state.get('last_ok'))), help_text='1 if the last attempt succeeded.')
        if not state.get('last_ok') and state.get('last_error'):
            metric('usage_last_error_info', 1, {'reason': state['last_error']}, 'Failure class of the last attempt.')
    date = state.get('date')
    if date and date == utc_day(now)[0] and 'value' in state:
        labels = {'date': date}
        metric('neurons_utc_day', format_number(state['value']), {'date': date, 'basis': BASIS},
               'Workers AI neurons from 00:00 UTC to the fetch time (GraphQL analytics, not billing).')
        metric('neurons_fetched_timestamp_seconds', state['fetched_at'], labels, 'When the neurons value was read (end of the range).')
        metric('neurons_day_start_timestamp_seconds', state['day_start'], labels, 'Start of the UTC day of the value.')
    return '\n'.join(lines) + '\n'


def format_number(value):
    return int(value) if float(value).is_integer() else value


def base_name(t):
    while t and t.get('kind') in ('NON_NULL', 'LIST'):
        t = t.get('ofType')
    return (t or {}).get('name')


def gql(post, query, variables=None):
    body = {'query': query}
    if variables is not None:
        body['variables'] = variables
    response = post(body)
    if not isinstance(response, dict):
        raise Failure('graphql', 'non-object response')
    if response.get('errors'):
        messages = [str(e.get('message', ''))[:200] for e in response['errors'] if isinstance(e, dict)]
        raise Failure('graphql', '; '.join(messages))
    if not isinstance(response.get('data'), dict):
        raise Failure('graphql', 'no data')
    return response['data']


def type_info(post, name):
    info = gql(post, TYPE_QUERY, {'name': name}).get('__type')
    if not isinstance(info, dict):
        raise Failure('schema', f'type {name} not found')
    return info


def field_of(info, name):
    for f in info.get('fields') or []:
        if f.get('name') == name:
            return f
    raise Failure('schema', f'{info.get("name")}.{name} not found')


def one(items, what):
    if len(items) != 1:
        names = sorted(i if isinstance(i, str) else str(i.get('name')) for i in items)
        raise Failure('schema', f'{what}: {len(items)} candidates {names[:5]}')
    return items[0]


def discover(post):
    """Finds the Workers AI dataset and its neurons field by introspection (names are not in the public docs)."""
    root = gql(post, '{ __schema { queryType { name } } }')['__schema']['queryType']['name']
    viewer = type_info(post, base_name(field_of(type_info(post, root), 'viewer')['type']))
    account = type_info(post, base_name(field_of(viewer, 'accounts')['type']))
    datasets = [f for f in account.get('fields') or [] if re.fullmatch(r'aiInference\w*AdaptiveGroups', f.get('name') or '')]
    dataset = one(datasets, 'dataset')
    sums = type_info(post, base_name(field_of(type_info(post, base_name(dataset['type'])), 'sum')['type']))
    neurons = one([f['name'] for f in sums.get('fields') or [] if 'neurons' in (f.get('name') or '').lower()], 'neurons field')
    filter_arg = one([a for a in dataset.get('args') or [] if a.get('name') == 'filter'], 'filter argument')
    filter_type = type_info(post, base_name(filter_arg['type']))
    inputs = {f.get('name') for f in filter_type.get('inputFields') or []}
    if not {'datetime_geq', 'datetime_lt'} <= inputs:
        raise Failure('schema', 'datetime_geq/datetime_lt filter not available')
    return {'dataset': dataset['name'], 'field': neurons}


def read_token(token_path):
    try:
        token = Path(token_path).read_text().strip()
    except OSError:
        return ''
    return token


def fetch_once(post, token_path, account, now, cache, log=lambda *_: None):
    """One attempt. Returns the new state (spec §3–§4)."""
    now = int(now)
    state = {'last_attempt_at': now, 'last_ok': False}
    try:
        if not ACCOUNT_RE.fullmatch(account or '') or not read_token(token_path):
            raise Failure('config', 'account id or token missing')
        if 'dataset' not in cache:
            cache.update(discover(post))
            log(f'schema: dataset={cache["dataset"]} field={cache["field"]}')
        date, day_start = utc_day(now)
        query = ('{ viewer { accounts(filter: {accountTag: "%s"}) { rows: %s(limit: 10000, filter: {datetime_geq: "%s", datetime_lt: "%s"}) { sum { %s } } } } }'
                 % (account, cache['dataset'], iso(day_start), iso(now), cache['field']))
        data = gql(post, query)
        accounts = (data.get('viewer') or {}).get('accounts')
        if not isinstance(accounts, list) or len(accounts) != 1:
            raise Failure('graphql', 'account not returned')
        rows = accounts[0].get('rows')
        if not isinstance(rows, list):
            raise Failure('graphql', 'rows missing')
        total = 0
        for row in rows:
            value = ((row or {}).get('sum') or {}).get(cache['field'])
            if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value < 0:
                raise Failure('graphql', 'invalid neurons value')
            total += value
        state.update({'last_ok': True, 'value': total, 'date': date, 'fetched_at': now, 'day_start': day_start})
    except Failure as e:
        state['last_error'] = e.reason
        log(f'failure: reason={e.reason} {e.detail}')
    except urllib.error.HTTPError as e:
        state['last_error'] = {401: 'auth', 403: 'forbidden', 429: 'rate_limited'}.get(e.code, 'http')
        log(f'failure: reason={state["last_error"]} status={e.code}')
    except (urllib.error.URLError, OSError, ValueError) as e:
        state['last_error'] = 'network'
        log(f'failure: reason=network {type(e).__name__}')
    except (KeyError, TypeError, AttributeError) as e:
        state['last_error'] = 'graphql'
        log(f'failure: reason=graphql unexpected shape {type(e).__name__}')
    return state


def merge(previous, attempt):
    """A failed attempt keeps the last successful value (render hides it once the UTC day changes)."""
    if attempt.get('last_ok'):
        return attempt
    kept = {k: previous[k] for k in ('value', 'date', 'fetched_at', 'day_start') if k in previous}
    return {**kept, **attempt}


def http_post(token_path):
    def post(body):
        request = urllib.request.Request(ENDPOINT, data=json.dumps(body).encode(), method='POST', headers={
            'Authorization': 'Bearer ' + read_token(token_path),
            'Content-Type': 'application/json',
            'User-Agent': 'lolice-workers-ai-usage-exporter',
        })
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.loads(response.read())
    return post


def main():
    token_path = os.environ.get('CLOUDFLARE_API_TOKEN_FILE', '/secret/cloudflare-api-token')
    account = os.environ.get('CLOUDFLARE_ACCOUNT_ID', '')
    interval = int(os.environ.get('INTERVAL_SECONDS', '300'))
    port = int(os.environ.get('PORT', '9467'))
    lock, holder, cache = threading.Lock(), {'state': {}}, {}

    def log(message):
        print(time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()), message, file=sys.stderr, flush=True)

    def loop():
        post = http_post(token_path)
        while True:
            attempt = fetch_once(post, token_path, account, time.time(), cache, log)
            with lock:
                holder['state'] = merge(holder['state'], attempt)
            time.sleep(interval)

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path == '/healthz':
                body = b'ok\n'
            elif self.path == '/metrics':
                with lock:
                    body = render(holder['state'], time.time()).encode()
            else:
                self.send_error(404)
                return
            self.send_response(200)
            self.send_header('Content-Type', 'text/plain; version=0.0.4')
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_):
            pass

    threading.Thread(target=loop, daemon=True).start()
    HTTPServer(('', port), Handler).serve_forever()


if __name__ == '__main__':
    main()
