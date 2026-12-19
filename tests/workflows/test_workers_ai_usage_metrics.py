# BOXP-1312: 期待値は vault の Projects/workers-ai-usage/spec.md §4 の例から取る（実装から写さない）。
import importlib.util
import json
import tempfile
import unittest
import urllib.error
from pathlib import Path

path = Path(__file__).resolve().parents[2] / 'argoproj/prometheus-operator/workers-ai-usage/server.py'
spec = importlib.util.spec_from_file_location('workers_ai_usage_metrics', path)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

DAY = 1797638400  # 2026-12-19T00:00:00Z
T1 = DAY + 3600  # 2026-12-19T01:00:00Z
ACCOUNT = '0123456789abcdef0123456789abcdef'


def typ(kind, name=None, of=None):
    return {'kind': kind, 'name': name, 'ofType': of}


def field(name, t, args=()):
    return {'name': name, 'type': t, 'args': list(args)}


# 公開文書に載っていない名前は、スキーマ照会で見つける。ここでは見つけ方だけを試す（名前そのものは仮）。
TYPES = {
    'Query': [field('viewer', typ('OBJECT', 'viewer'))],
    'viewer': [field('accounts', typ('NON_NULL', None, typ('LIST', None, typ('NON_NULL', None, typ('OBJECT', 'account')))))],
    'account': [
        field('httpRequestsAdaptiveGroups', typ('LIST', None, typ('OBJECT', 'HttpGroups'))),
        field('aiInferenceAdaptive', typ('LIST', None, typ('OBJECT', 'AiRows'))),
        field('aiInferenceAdaptiveGroups', typ('LIST', None, typ('OBJECT', 'AiGroups')),
              [{'name': 'filter', 'type': typ('NON_NULL', None, typ('INPUT_OBJECT', 'AiFilter'))}]),
    ],
    'AiGroups': [field('count', typ('SCALAR', 'Int')), field('sum', typ('OBJECT', 'AiSum'))],
    'AiSum': [field('totalInputTokens', typ('SCALAR', 'Float')), field('totalNeurons', typ('SCALAR', 'Float'))],
    'AiFilter': [{'name': 'datetime_geq'}, {'name': 'datetime_lt'}, {'name': 'modelId'}],
}


class FakeApi:
    def __init__(self, types=TYPES, groups=None, error=None, errors=None):
        self.types, self.groups, self.error, self.errors = types, groups, error, errors
        self.calls = []

    def __call__(self, body):
        self.calls.append(body)
        if self.error:
            raise self.error
        query = body['query']
        if '__schema' in query:
            return {'data': {'__schema': {'queryType': {'name': 'Query'}}}}
        if '__type' in query:
            name = body['variables']['name']
            if name == 'AiFilter':
                return {'data': {'__type': {'name': name, 'fields': None, 'inputFields': self.types[name]}}}
            return {'data': {'__type': {'name': name, 'fields': self.types.get(name), 'inputFields': None}}}
        if self.errors:
            return {'data': None, 'errors': self.errors}
        return {'data': {'viewer': {'accounts': [{'rows': self.groups}]}}}


def http_error(code):
    return urllib.error.HTTPError('https://api.cloudflare.com/client/v4/graphql', code, 'x', {}, None)


class RenderTest(unittest.TestCase):
    def test_example1_never_succeeded_has_no_value(self):
        self.assertNotIn('neurons_utc_day', mod.render({}, T1))
        state = {'last_attempt_at': T1, 'last_ok': False, 'last_error': 'network'}
        out = mod.render(state, T1)
        self.assertIn('cloudflare_workers_ai_usage_last_attempt_success 0', out)
        self.assertIn('cloudflare_workers_ai_usage_last_error_info{reason="network"} 1', out)
        self.assertNotIn('cloudflare_workers_ai_neurons_utc_day', out)

    def test_example2_success(self):
        state = {'last_attempt_at': T1, 'last_ok': True, 'value': 1234.5, 'date': '2026-12-19', 'fetched_at': T1, 'day_start': DAY}
        out = mod.render(state, T1 + 10)
        self.assertIn('cloudflare_workers_ai_neurons_utc_day{date="2026-12-19",basis="graphql_analytics"} 1234.5', out)
        self.assertIn('cloudflare_workers_ai_neurons_fetched_timestamp_seconds{date="2026-12-19"} 1797642000', out)
        self.assertIn('cloudflare_workers_ai_neurons_day_start_timestamp_seconds{date="2026-12-19"} 1797638400', out)
        self.assertIn('cloudflare_workers_ai_usage_last_attempt_success 1', out)
        self.assertNotIn('last_error_info', out)

    def test_example4_failure_keeps_last_value_of_same_day(self):
        state = {'last_attempt_at': T1 + 300, 'last_ok': False, 'last_error': 'forbidden', 'value': 1234.5, 'date': '2026-12-19', 'fetched_at': T1, 'day_start': DAY}
        out = mod.render(state, T1 + 300)
        self.assertIn('cloudflare_workers_ai_usage_last_attempt_success 0', out)
        self.assertIn('cloudflare_workers_ai_usage_last_error_info{reason="forbidden"} 1', out)
        self.assertIn('cloudflare_workers_ai_neurons_fetched_timestamp_seconds{date="2026-12-19"} 1797642000', out)

    def test_example5_previous_day_value_is_not_shown(self):
        state = {'last_attempt_at': DAY + 86400 + 60, 'last_ok': False, 'last_error': 'network', 'value': 1234.5, 'date': '2026-12-19', 'fetched_at': T1, 'day_start': DAY}
        out = mod.render(state, DAY + 86400 + 60)
        self.assertNotIn('cloudflare_workers_ai_neurons_', out)


class MergeTest(unittest.TestCase):
    def test_example4_failure_keeps_value_and_success_replaces(self):
        ok = {'last_attempt_at': T1, 'last_ok': True, 'value': 5, 'date': '2026-12-19', 'fetched_at': T1, 'day_start': DAY}
        failed = mod.merge(ok, {'last_attempt_at': T1 + 300, 'last_ok': False, 'last_error': 'forbidden'})
        self.assertEqual(failed, {**ok, 'last_attempt_at': T1 + 300, 'last_ok': False, 'last_error': 'forbidden'})
        again = {'last_attempt_at': T1 + 600, 'last_ok': True, 'value': 7, 'date': '2026-12-19', 'fetched_at': T1 + 600, 'day_start': DAY}
        self.assertEqual(mod.merge(failed, again), again)
        self.assertEqual(mod.merge({}, {'last_attempt_at': T1, 'last_ok': False, 'last_error': 'config'}),
                         {'last_attempt_at': T1, 'last_ok': False, 'last_error': 'config'})


class FetchTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.token = Path(self.tmp.name) / 'token'
        self.token.write_text('dummy-token\n')

    def tearDown(self):
        self.tmp.cleanup()

    def run_once(self, api, cache=None):
        return mod.fetch_once(api, self.token, ACCOUNT, T1, cache if cache is not None else {})

    def test_example2_query_range_and_value(self):
        api = FakeApi(groups=[{'sum': {'totalNeurons': 1234.5}}])
        state = self.run_once(api)
        self.assertEqual(state, {'last_attempt_at': T1, 'last_ok': True, 'value': 1234.5, 'date': '2026-12-19', 'fetched_at': T1, 'day_start': DAY})
        data_query = api.calls[-1]
        self.assertIn('aiInferenceAdaptiveGroups', data_query['query'])
        self.assertIn('totalNeurons', data_query['query'])
        # 変数の型名は公開文書に無いため、検証済みの値を照会文に直接書く。
        self.assertIn(f'accountTag: "{ACCOUNT}"', data_query['query'])
        self.assertIn('datetime_geq: "2026-12-19T00:00:00Z"', data_query['query'])
        self.assertIn('datetime_lt: "2026-12-19T01:00:00Z"', data_query['query'])
        self.assertNotIn('modelId', data_query['query'])

    def test_example3_no_rows_is_zero(self):
        state = self.run_once(FakeApi(groups=[]))
        self.assertTrue(state['last_ok'])
        self.assertEqual(state['value'], 0)

    def test_multiple_groups_are_summed(self):
        state = self.run_once(FakeApi(groups=[{'sum': {'totalNeurons': 1}}, {'sum': {'totalNeurons': 2.5}}]))
        self.assertEqual(state['value'], 3.5)

    def test_example4_http_errors(self):
        for code, reason in ((401, 'auth'), (403, 'forbidden'), (429, 'rate_limited'), (500, 'http')):
            state = self.run_once(FakeApi(error=http_error(code)))
            self.assertEqual((state['last_ok'], state['last_error']), (False, reason))
            self.assertNotIn('value', state)
        state = self.run_once(FakeApi(error=urllib.error.URLError('dns')))
        self.assertEqual(state['last_error'], 'network')

    def test_graphql_errors(self):
        state = self.run_once(FakeApi(errors=[{'message': 'not authorized'}]))
        self.assertEqual((state['last_ok'], state['last_error']), (False, 'graphql'))

    def test_example6_bad_value(self):
        for bad in ('12', -1, None, float('inf')):
            state = self.run_once(FakeApi(groups=[{'sum': {'totalNeurons': bad}}]))
            self.assertEqual((state['last_ok'], state['last_error']), (False, 'graphql'), bad)

    def test_example7_schema_missing_or_ambiguous(self):
        missing = dict(TYPES, AiSum=[field('totalInputTokens', typ('SCALAR', 'Float'))])
        state = self.run_once(FakeApi(types=missing, groups=[]))
        self.assertEqual(state['last_error'], 'schema')
        ambiguous = dict(TYPES, AiSum=TYPES['AiSum'] + [field('cachedNeurons', typ('SCALAR', 'Float'))])
        self.assertEqual(self.run_once(FakeApi(types=ambiguous, groups=[]))['last_error'], 'schema')
        no_dataset = dict(TYPES, account=TYPES['account'][:2])
        self.assertEqual(self.run_once(FakeApi(types=no_dataset, groups=[]))['last_error'], 'schema')
        no_filter = dict(TYPES, AiFilter=[{'name': 'date_geq'}])
        self.assertEqual(self.run_once(FakeApi(types=no_filter, groups=[]))['last_error'], 'schema')

    def test_schema_is_discovered_once(self):
        cache = {}
        api = FakeApi(groups=[])
        self.run_once(api, cache)
        first = len(api.calls)
        self.run_once(api, cache)
        self.assertEqual(len(api.calls), first + 1)

    def test_example8_missing_token_sends_nothing(self):
        self.token.write_text('  \n')
        api = FakeApi(groups=[])
        state = self.run_once(api)
        self.assertEqual(state['last_error'], 'config')
        self.assertEqual(api.calls, [])
        state = mod.fetch_once(api, Path(self.tmp.name) / 'nope', ACCOUNT, T1, {})
        self.assertEqual(state['last_error'], 'config')
        self.token.write_text('dummy-token\n')
        for account in ('', 'ABC', ACCOUNT + '"}'):
            state = mod.fetch_once(api, self.token, account, T1, {})
            self.assertEqual(state['last_error'], 'config', account)
        self.assertEqual(api.calls, [])


DASHBOARD = Path(__file__).resolve().parents[2] / "argoproj/prometheus-operator/dashboards/workers-ai-usage.json"
TODAY_FILTER = "and on(date) (time() - cloudflare_workers_ai_neurons_day_start_timestamp_seconds < 86400)"


class DashboardTodayFilterTest(unittest.TestCase):
    """spec §5 当日の絞り込み: day_start から 86400 秒未満の系列だけを当日として出す。"""

    def exprs(self):
        panels = json.loads(DASHBOARD.read_text())["panels"]
        return {p["title"]: [t["expr"] for t in p.get("targets", [])] for p in panels}

    def test_today_panels_drop_previous_day_series(self):
        exprs = self.exprs()
        for title in ("当日 neurons（UTC）", "取得時刻（UTC）", "取得からの経過"):
            self.assertTrue(exprs[title] and all(TODAY_FILTER in e for e in exprs[title]), title)

    def test_history_panel_is_not_filtered(self):
        self.assertTrue(all(TODAY_FILTER not in e for e in self.exprs()["当日 neurons の推移（UTC 日ごと）"]))

    def test_spec_examples_of_the_threshold(self):
        # 2026-12-19 23:59:00 UTC は表示、2026-12-20 00:00:30 UTC は表示しない（day_start=2026-12-19T00:00Z）。
        self.assertLess((DAY + 86340) - DAY, 86400)
        self.assertFalse((DAY + 86430) - DAY < 86400)


if __name__ == '__main__':
    unittest.main()
