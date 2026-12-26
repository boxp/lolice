# BOXP-769: 障害記録 → lolice_incident_* の判定（仕様: Obsidian Projects/lolice-incident-recovery/spec.md 2 章の例）。
# 期待値は仕様の例から書いたもの。記録はすべて架空。
import importlib.util
from pathlib import Path
import re
import tempfile
import unittest

path = Path(__file__).resolve().parents[2] / 'argoproj/codex-workspace/ai-ops-metrics/server.py'
spec = importlib.util.spec_from_file_location('ai_ops_metrics_incidents', path)
server = importlib.util.module_from_spec(spec)
spec.loader.exec_module(server)

NOW = 1795910400  # 2026-11-29T00:00:00Z（固定の「今」）


def fm(**kv):
    lines = ['---']
    for k, v in kv.items():
        lines.append(f'{k}: {v}')
    lines += ['---', '', '# INC-x: 架空の題名', '', '## Notes', '- 根拠の本文は出さない secret-body']
    return '\n'.join(lines) + '\n'


SAMPLE = r'^[a-z_]+(\{([a-z_]+="(?:[^"\\\n]|\\.)*",?)*\})? -?\d+(\.\d+)?$'

V1 = {'schema': 'incident/v1', 'type': 'incident', 'service': 'svc-a'}


class IncidentMetricsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        (self.root / 'Tickets').mkdir()
        (self.root / 'Synthetic').mkdir()

    def write(self, name, **kv):
        sub = 'Synthetic' if name.startswith('SYN-') else 'Tickets'
        (self.root / sub / f'{name}.md').write_text(fm(**kv))

    def out(self):
        out = server.incident_metrics(str(self.root), NOW).decode()
        # どの出力も Prometheus のテキスト形式として読めること（1 行でも壊れるとスクレイプ全体が失敗する）
        for line in out.splitlines():
            if line.startswith("#"):
                continue
            self.assertRegex(line, SAMPLE)
        return out

    def value(self, out, metric, **labels):
        for line in out.splitlines():
            if not line.startswith(metric + '{'):
                continue
            got = dict(re.findall(r'(\w+)="([^"]*)"', line.split('}')[0]))
            if all(got.get(k) == v for k, v in labels.items()):
                return float(line.rsplit(' ', 1)[1])
        return None

    def info(self, out, inc):
        for line in out.splitlines():
            if line.startswith('lolice_incident_info{') and f'incident="{inc}"' in line:
                return dict(re.findall(r'(\w+)="([^"]*)"', line.split('}')[0]))
        return None

    # 例 1: 配備起因、rollback、確認つき解消 → 一般 30 分、DORA 40 分
    def test_deployment_caused_recovered(self):
        self.write('INC-10', **V1, started='2026-11-28T10:00:00Z', detected='2026-11-28T10:05:00Z',
                   cause='deployment', cause_app='app-x', cause_revision='abc1234',
                   cause_deployed_at='2026-11-28T09:50:00Z', cause_evidence='"argocd history id=12"',
                   recovery='rollback', recovery_at='2026-11-28T10:20:00Z', recovery_evidence='"argocd rollback"',
                   impact_resolved='2026-11-28T10:30:00Z', impact_resolved_evidence='"外形監視 200 を 3 回"')
        out = self.out()
        i = self.info(out, 'INC-10')
        self.assertEqual(i['state'], 'counted')
        self.assertEqual(i['recovery_state'], 'recovered')
        self.assertEqual(i['cause_state'], 'deployment')
        self.assertEqual(i['recovery'], 'rollback')
        self.assertEqual(i['redeploy'], 'true')
        self.assertEqual(i['synthetic'], 'false')
        self.assertEqual(self.value(out, 'lolice_incident_restore_seconds', incident='INC-10'), 1800)
        self.assertEqual(self.value(out, 'lolice_incident_failed_deployment_recovery_seconds',
                                    incident='INC-10', app='app-x'), 2400)
        self.assertEqual(self.value(out, 'lolice_incident_timestamp_seconds', incident='INC-10', point='cause_deployed'),
                         server.parse_incident_time('2026-11-28T09:50:00Z'))
        self.assertNotIn('secret-body', out)
        self.assertNotIn('外形監視', out)

    # 例 2: 配備によらない障害、再配備なしの再起動 → 一般 15 分、DORA は対象外
    def test_non_deployment_restart(self):
        self.write('INC-11', **V1, started='2026-11-28 10:00', cause='non_deployment', cause_evidence='"node 故障"',
                   recovery='restart', recovery_at='2026-11-28T10:10:00Z',
                   impact_resolved='2026-11-28T10:15:00Z', impact_resolved_evidence='"疎通確認"')
        out = self.out()
        i = self.info(out, 'INC-11')
        self.assertEqual((i['recovery_state'], i['cause_state'], i['redeploy']), ('recovered', 'non_deployment', 'false'))
        self.assertEqual(self.value(out, 'lolice_incident_restore_seconds', incident='INC-11'), 900)
        self.assertIsNone(self.value(out, 'lolice_incident_failed_deployment_recovery_seconds', incident='INC-11'))

    # 例 3: 原因 = 配備だが根拠なし → deployment_unconfirmed、DORA を出さない
    def test_deployment_without_evidence(self):
        self.write('INC-12', **V1, started='2026-11-28T10:00:00Z', cause='deployment', cause_app='app-x',
                   cause_deployed_at='2026-11-28T09:00:00Z',
                   impact_resolved='2026-11-28T11:00:00Z', impact_resolved_evidence='"確認"')
        out = self.out()
        self.assertEqual(self.info(out, 'INC-12')['cause_state'], 'deployment_unconfirmed')
        self.assertEqual(self.value(out, 'lolice_incident_restore_seconds', incident='INC-12'), 3600)
        self.assertIsNone(self.value(out, 'lolice_incident_failed_deployment_recovery_seconds', incident='INC-12'))
        self.assertEqual(self.value(out, 'lolice_incident_record_problem', incident='INC-12', problem='cause_incomplete'), 1)

    # 例 4: アラートが resolved になっただけ（impact_resolved 空）→ 未復旧
    def test_alert_resolved_only_is_unrecovered(self):
        self.write('INC-13', **V1, started='2026-11-28T10:00:00Z', recovery='self_healed',
                   recovery_at='2026-11-28T10:05:00Z', recovery_evidence='"alert resolved"')
        out = self.out()
        i = self.info(out, 'INC-13')
        self.assertEqual((i['recovery_state'], i['cause_state']), ('unrecovered', 'unknown'))
        self.assertIsNone(self.value(out, 'lolice_incident_restore_seconds', incident='INC-13'))

    # 例 5: 解消時刻だけで根拠が空 → unconfirmed
    def test_resolved_without_evidence(self):
        self.write('INC-14', **V1, started='2026-11-28T10:00:00Z', impact_resolved='2026-11-28T10:30:00Z')
        out = self.out()
        self.assertEqual(self.info(out, 'INC-14')['recovery_state'], 'unconfirmed')
        self.assertIsNone(self.value(out, 'lolice_incident_restore_seconds', incident='INC-14'))
        self.assertEqual(self.value(out, 'lolice_incident_record_problem', incident='INC-14',
                                    problem='resolved_without_evidence'), 1)

    # 例 6: 重複 → duplicate、数えない。先の記録が無ければ invalid
    def test_duplicate(self):
        self.write('INC-15', **V1, started='2026-11-28T10:00:00Z')
        self.write('INC-16', **V1, started='2026-11-28T10:01:00Z', duplicate_of='INC-15',
                   impact_resolved='2026-11-28T10:30:00Z', impact_resolved_evidence='"確認"')
        self.write('INC-17', **V1, duplicate_of='INC-99')
        out = self.out()
        self.assertEqual(self.info(out, 'INC-16')['state'], 'duplicate')
        self.assertIsNone(self.value(out, 'lolice_incident_restore_seconds', incident='INC-16'))
        # 重複先が無い → 除外の根拠が無いので数えたまま問題を付ける（fail-closed）
        self.assertEqual(self.info(out, 'INC-17')['state'], 'counted')
        self.assertEqual(self.value(out, 'lolice_incident_record_problem', incident='INC-17',
                                    problem='duplicate_target_missing'), 1)
        self.assertEqual(self.value(out, 'lolice_incident_records', state='duplicate'), 1)

    # 例 6 の続き: 重複先がそれ自体重複（循環・連鎖）→ どちらも数えたまま duplicate_target_invalid
    def test_duplicate_cycle_and_chain_are_counted(self):
        done = dict(started='2026-11-28T10:00:00Z', impact_resolved='2026-11-28T10:30:00Z',
                    impact_resolved_evidence='"確認"')
        self.write('INC-30', **V1, **done, duplicate_of='INC-31')
        self.write('INC-31', **V1, **done, duplicate_of='INC-30')
        self.write('INC-32', **V1, **done)
        self.write('INC-33', **V1, **done, duplicate_of='INC-32')
        self.write('INC-34', **V1, **done, duplicate_of='INC-33')
        self.write('INC-35', **V1, **done, duplicate_of='INC-35')
        out = self.out()
        for inc in ('INC-30', 'INC-31', 'INC-34', 'INC-35'):
            self.assertEqual(self.info(out, inc)['state'], 'counted', inc)
            self.assertEqual(self.value(out, 'lolice_incident_record_problem', incident=inc,
                                        problem='duplicate_target_invalid'), 1, inc)
            self.assertEqual(self.value(out, 'lolice_incident_restore_seconds', incident=inc), 1800, inc)
        self.assertEqual(self.info(out, 'INC-33')['state'], 'duplicate')
        self.assertEqual(self.value(out, 'lolice_incident_records', state='duplicate'), 1)

    # 例 6 の続き: 重複先が数える対象でない（本番→合成、合成→本番、invalid、legacy）→ 除外の根拠が無いので数えたまま
    def test_duplicate_target_must_be_countable_same_population(self):
        done = dict(started='2026-11-28T10:00:00Z', impact_resolved='2026-11-28T10:30:00Z',
                    impact_resolved_evidence='"確認"')
        self.write('SYN-50', **V1, **done)
        self.write('INC-51', **V1, **done)
        self.write('INC-52', **V1, started='bad-time')
        self.write('INC-1', type='incident', status='resolved')
        self.write('INC-53', **V1, **done, synthetic='true')
        self.write('INC-60', **V1, **done, duplicate_of='SYN-50')   # 本番 → 合成
        self.write('SYN-61', **V1, **done, duplicate_of='INC-51')   # 合成 → 本番
        self.write('INC-62', **V1, **done, duplicate_of='INC-52')   # → invalid
        self.write('INC-63', **V1, **done, duplicate_of='INC-1')    # → legacy
        self.write('INC-64', **V1, **done, duplicate_of='INC-53')   # → synthetic=true の INC
        self.write('INC-65', **V1, **done, duplicate_of='INC-51')   # 正しい重複
        out = self.out()
        for inc in ('INC-60', 'SYN-61', 'INC-62', 'INC-63', 'INC-64'):
            self.assertEqual(self.info(out, inc)['state'], 'counted', inc)
            self.assertEqual(self.value(out, 'lolice_incident_record_problem', incident=inc,
                                        problem='duplicate_target_invalid'), 1, inc)
            self.assertEqual(self.value(out, 'lolice_incident_restore_seconds', incident=inc), 1800, inc)
        self.assertEqual(self.info(out, 'INC-65')['state'], 'duplicate')
        self.assertEqual(self.value(out, 'lolice_incident_records', state='duplicate'), 1)

    # 2 章 0: YAML の空値（'' / "" / null / ~ / コメントだけ / 何も無い）は空欄。根拠が無いので復旧確認済みにしない
    def test_yaml_empty_values_are_blank(self):
        empties = ["''", '""', 'null', 'Null', 'NULL', '~', '# 未確認', '']
        for n, v in enumerate(empties):
            self.write(f'INC-{70 + n}', **V1, started='2026-11-28T10:00:00Z', impact_resolved='2026-11-28T10:30:00Z',
                       impact_resolved_evidence=v, cause='deployment', cause_app='app-x',
                       cause_deployed_at='2026-11-28T09:00:00Z', cause_evidence=v, duplicate_of=v)
        out = self.out()
        for n, v in enumerate(empties):
            inc = f'INC-{70 + n}'
            i = self.info(out, inc)
            self.assertEqual((i['state'], i['recovery_state'], i['cause_state']),
                             ('counted', 'unconfirmed', 'deployment_unconfirmed'), v)
            self.assertIsNone(self.value(out, 'lolice_incident_restore_seconds', incident=inc), v)
            self.assertIsNone(self.value(out, 'lolice_incident_failed_deployment_recovery_seconds', incident=inc), v)
            self.assertIsNone(self.value(out, 'lolice_incident_record_problem', incident=inc,
                                         problem='duplicate_target_missing'), v)

    # 2 章 0: 単引用符の文字列と行末コメントは YAML どおりに読む
    def test_yaml_single_quote_and_comment(self):
        self.write('INC-80', **V1, started="'2026-11-28T10:00:00Z'", impact_resolved='2026-11-28T10:30:00Z # 確認',
                   impact_resolved_evidence="'外形監視 ''200'' を確認'")
        out = self.out()
        self.assertEqual(self.info(out, 'INC-80')['recovery_state'], 'recovered')
        self.assertEqual(self.value(out, 'lolice_incident_restore_seconds', incident='INC-80'), 1800)

    # 2 章 0: 解釈しない YAML の書き方（複数行・リスト・辞書・アンカー・タグ・閉じない引用符）は空と見なさず不正な値
    def test_yaml_unsupported_syntax_is_bad_value(self):
        odd = ['|', '>-', '[a]', '{a: b}', '&x foo', '*x', '!!str x', "'閉じない", '"閉じない']
        for n, v in enumerate(odd):
            self.write(f'INC-{90 + n}', **V1, started='2026-11-28T10:00:00Z', impact_resolved='2026-11-28T10:30:00Z',
                       impact_resolved_evidence=v)
        out = self.out()
        for n, v in enumerate(odd):
            inc = f'INC-{90 + n}'
            self.assertEqual(self.info(out, inc)['state'], 'invalid', v)
            self.assertEqual(self.value(out, 'lolice_incident_record_problem', incident=inc, problem='bad_value'), 1, v)
            self.assertIsNone(self.value(out, 'lolice_incident_restore_seconds', incident=inc), v)

    # 例 7: schema 無し（INC-1〜5 のような既存記録）→ legacy、数えない
    def test_legacy(self):
        self.write('INC-1', type='incident', status='resolved', started='2026-08-19 02:10', resolved='2026-08-19 11:30')
        out = self.out()
        i = self.info(out, 'INC-1')
        self.assertEqual(i['state'], 'legacy')
        self.assertIsNone(self.value(out, 'lolice_incident_restore_seconds', incident='INC-1'))
        self.assertEqual(self.value(out, 'lolice_incident_records', state='legacy'), 1)

    # 例 7 の続き: legacy でも列挙外の cause/recovery はそのままラベルに出さない（"" を含むとスクレイプ全体が壊れる）
    def test_legacy_out_of_enum_values_are_not_emitted(self):
        self.write('INC-2', type='incident', recovery='"a\\"b"', cause='x"y')
        out = self.out()
        i = self.info(out, 'INC-2')
        self.assertEqual(i['state'], 'legacy')
        self.assertEqual((i['recovery'], i['cause_state'], i['redeploy']), ('unknown', 'legacy', 'unknown'))
        line = next(l for l in out.splitlines() if l.startswith('lolice_incident_info{') and 'INC-2' in l)
        labels = line[line.index('{') + 1:line.rindex('}')]
        self.assertRegex(labels, r'^(\w+="[^"\\\n]*",)*\w+="[^"\\\n]*"$')

    # 2 章の 2: 読めない時刻・列挙外の値 → invalid
    def test_invalid_values(self):
        self.write('INC-18', **V1, started='きのう')
        self.write('INC-19', **V1, cause='maybe')
        out = self.out()
        self.assertEqual(self.info(out, 'INC-18')['state'], 'invalid')
        self.assertEqual(self.value(out, 'lolice_incident_record_problem', incident='INC-18', problem='bad_time'), 1)
        self.assertEqual(self.info(out, 'INC-19')['state'], 'invalid')
        self.assertEqual(self.value(out, 'lolice_incident_record_problem', incident='INC-19', problem='bad_value'), 1)

    # 2 章の 4: 解消が影響開始・原因配備より前 → invalid（時刻の順）
    def test_time_order(self):
        self.write('INC-20', **V1, started='2026-11-28T10:00:00Z',
                   impact_resolved='2026-11-28T09:00:00Z', impact_resolved_evidence='"確認"')
        out = self.out()
        self.assertEqual(self.info(out, 'INC-20')['state'], 'invalid')
        self.assertEqual(self.value(out, 'lolice_incident_record_problem', incident='INC-20', problem='time_order'), 1)
        self.assertIsNone(self.value(out, 'lolice_incident_restore_seconds', incident='INC-20'))

    # 2 章の 7: 同じ dedupe_key で期間が重なる → 後の記録に possible_duplicate（数えはする）
    def test_possible_duplicate(self):
        self.write('INC-21', **V1, dedupe_key='svc-a', started='2026-11-28T10:00:00Z')
        self.write('INC-22', **V1, dedupe_key='svc-a', started='2026-11-28T10:10:00Z')
        self.write('INC-23', **V1, dedupe_key='svc-b', started='2026-11-28T10:10:00Z')
        self.write('INC-24', **V1, dedupe_key='svc-c', started='2026-11-27T10:00:00Z',
                   impact_resolved='2026-11-27T11:00:00Z', impact_resolved_evidence='"確認"')
        self.write('INC-25', **V1, dedupe_key='svc-c', started='2026-11-28T10:00:00Z')
        out = self.out()
        self.assertEqual(self.value(out, 'lolice_incident_record_problem', incident='INC-22', problem='possible_duplicate'), 1)
        self.assertIsNone(self.value(out, 'lolice_incident_record_problem', incident='INC-21', problem='possible_duplicate'))
        self.assertIsNone(self.value(out, 'lolice_incident_record_problem', incident='INC-23', problem='possible_duplicate'))
        self.assertIsNone(self.value(out, 'lolice_incident_record_problem', incident='INC-25', problem='possible_duplicate'))
        self.assertEqual(self.info(out, 'INC-22')['state'], 'counted')

    # 合成事例は Synthetic/SYN-N.md、synthetic=true
    def test_synthetic(self):
        self.write('SYN-1', **V1, started='2026-11-28T10:00:00Z', cause='deployment', cause_app='app-x',
                   cause_deployed_at='2026-11-28T09:55:00Z', cause_evidence='"合成"',
                   impact_resolved='2026-11-28T10:10:00Z', impact_resolved_evidence='"合成"')
        out = self.out()
        self.assertEqual(self.info(out, 'SYN-1')['synthetic'], 'true')
        self.assertEqual(self.value(out, 'lolice_incident_failed_deployment_recovery_seconds',
                                    incident='SYN-1', synthetic='true'), 900)

    def test_dir_missing(self):
        out = server.incident_metrics(str(self.root / 'nope'), NOW).decode()
        self.assertIn('lolice_incident_dir_present 0', out)
        out = self.out()
        self.assertIn('lolice_incident_dir_present 1', out)
        self.assertIn('lolice_incident_metrics_generated_timestamp_seconds', out)

    def test_tickets_unreadable_is_not_present(self):
        # 合成事例だけ読めても本番の Tickets が読めなければ収集失敗
        (self.root / 'Tickets').rmdir()
        self.write('SYN-1', **V1, started='2026-11-28T10:00:00Z')
        self.assertIn('lolice_incident_dir_present 0', self.out())

    def test_unreadable_record_is_not_silent(self):
        # 仕様 4 章: 本番の記録が 1 件でも読めなければ収集失敗（件数は「不明」）。黙って除外しない。
        self.write('INC-10', **V1, started='2026-11-28T10:00:00Z')
        (self.root / 'Tickets' / 'INC-11.md').mkdir()  # 読めない記録（open で OSError）
        out = self.out()
        self.assertIn('lolice_incident_dir_present 0', out)
        self.assertEqual(self.value(out, 'lolice_incident_unreadable_records', synthetic='false'), 1)
        self.assertEqual(self.value(out, 'lolice_incident_record_problem', incident='INC-11', problem='unreadable'), 1)

    # 仕様 4 章: 収集成否は母集団ごと（collection_ok{synthetic}）。合成を含む表示は合成側の成否も見る
    def test_collection_ok_per_population(self):
        out = self.out()
        self.assertEqual(self.value(out, 'lolice_incident_collection_ok', synthetic='false'), 1)
        self.assertEqual(self.value(out, 'lolice_incident_collection_ok', synthetic='true'), 1)

    def test_synthetic_unreadable_record_fails_synthetic_collection(self):
        (self.root / 'Synthetic' / 'SYN-2.md').mkdir()
        out = self.out()
        self.assertEqual(self.value(out, 'lolice_incident_collection_ok', synthetic='false'), 1)
        self.assertEqual(self.value(out, 'lolice_incident_collection_ok', synthetic='true'), 0)

    def test_synthetic_dir_unreadable_fails_synthetic_collection(self):
        (self.root / 'Synthetic').rmdir()
        out = self.out()
        self.assertEqual(self.value(out, 'lolice_incident_collection_ok', synthetic='false'), 1)
        self.assertEqual(self.value(out, 'lolice_incident_collection_ok', synthetic='true'), 0)

    def test_production_incomplete_fails_production_collection_only(self):
        (self.root / 'Tickets' / 'INC-11.md').mkdir()
        out = self.out()
        self.assertEqual(self.value(out, 'lolice_incident_collection_ok', synthetic='false'), 0)
        self.assertEqual(self.value(out, 'lolice_incident_collection_ok', synthetic='true'), 1)

    def test_unreadable_synthetic_keeps_production_present(self):
        # 合成事例の読み取り失敗は問題として出すが、本番の収集成否は変えない
        (self.root / 'Synthetic' / 'SYN-2.md').mkdir()
        out = self.out()
        self.assertIn('lolice_incident_dir_present 1', out)
        self.assertEqual(self.value(out, 'lolice_incident_unreadable_records', synthetic='true'), 1)
        self.assertEqual(self.value(out, 'lolice_incident_unreadable_records', synthetic='false'), 0)


    # 仕様 4 章 fail-closed: 本番の記録を正しく数えられたと言えないときは理由にかかわらず dir_present 0
    def test_unterminated_frontmatter_is_incomplete(self):
        (self.root / "Tickets" / "INC-12.md").write_text("---\nschema: incident/v1\nservice: svc-a\n")
        out = self.out()
        self.assertIn("lolice_incident_dir_present 0", out)
        self.assertEqual(self.value(out, "lolice_incident_incomplete", reason="unterminated", synthetic="false"), 1)

    def test_unterminated_synthetic_keeps_production_present(self):
        (self.root / "Synthetic" / "SYN-3.md").write_text("---\nschema: incident/v1\n")
        out = self.out()
        self.assertIn("lolice_incident_dir_present 1", out)
        self.assertEqual(self.value(out, "lolice_incident_incomplete", reason="unterminated", synthetic="true"), 1)

    # 4 章: frontmatter の開始区切りが無い記録は legacy と見なさず収集失敗（破損で黙って 0 件にしない）
    def test_missing_frontmatter_is_incomplete(self):
        (self.root / 'Tickets' / 'INC-40.md').write_text('# INC-40: 区切りが消えた\nschema: incident/v1\n')
        (self.root / 'Tickets' / 'INC-41.md').write_text('')
        out = self.out()
        self.assertEqual(self.value(out, 'lolice_incident_incomplete', reason='no_frontmatter', synthetic='false'), 2)
        self.assertIn('lolice_incident_dir_present 0', out)
        self.assertNotEqual(self.info(out, 'INC-40')['state'], 'legacy')
        self.assertEqual(self.value(out, 'lolice_incident_records', state='legacy'), 0)

    def test_missing_frontmatter_synthetic_keeps_production_present(self):
        (self.root / 'Synthetic' / 'SYN-9.md').write_text('壊れた合成事例\n')
        out = self.out()
        self.assertEqual(self.value(out, 'lolice_incident_incomplete', reason='no_frontmatter', synthetic='true'), 1)
        self.assertIn('lolice_incident_dir_present 1', out)

    def test_bom_frontmatter_is_read(self):
        (self.root / 'Tickets' / 'INC-42.md').write_text('\ufeff' + fm(type='incident', status='resolved'))
        out = self.out()
        self.assertEqual(self.info(out, 'INC-42')['state'], 'legacy')
        self.assertIn('lolice_incident_dir_present 1', out)

    def test_bad_name_is_incomplete(self):
        (self.root / "Tickets" / "INC-1234567.md").write_text(fm(**V1))
        (self.root / "Tickets" / "README.md").write_text("# 置き場の説明\n")
        out = self.out()
        self.assertIn("lolice_incident_dir_present 0", out)
        self.assertEqual(self.value(out, "lolice_incident_incomplete", reason="bad_name", synthetic="false"), 1)

    def test_readme_alone_keeps_present(self):
        (self.root / "Tickets" / "README.md").write_text("# 置き場の説明\n")
        self.assertIn("lolice_incident_dir_present 1", self.out())

    def test_over_limit_is_incomplete_and_counts_all(self):
        old = server.INCIDENT_LIMIT
        server.INCIDENT_LIMIT = 2
        self.addCleanup(setattr, server, "INCIDENT_LIMIT", old)
        for i in (1, 2, 3):
            self.write(f"INC-{i}", **V1, started="2026-11-28T10:00:00Z")
        out = self.out()
        self.assertIn("lolice_incident_dir_present 0", out)
        self.assertEqual(self.value(out, "lolice_incident_incomplete", reason="over_limit", synthetic="false"), 1)
        self.assertEqual(self.value(out, "lolice_incident_records", state="counted"), 3)

    def test_label_values_are_escaped(self):
        self.assertEqual(server.label_value("a\"b\\c\nd"), "a\\\"b\\\\c\\nd")

    def test_complete_reports_zero_incomplete(self):
        self.write("INC-1", **V1, started="2026-11-28T10:00:00Z")
        out = self.out()
        self.assertIn("lolice_incident_dir_present 1", out)
        self.assertEqual(self.value(out, "lolice_incident_incomplete", reason="over_limit", synthetic="false"), 0)


# BOXP-785: 起票後に止まっている段階・未解消の key・runner 側サイドカーの状態（仕様 7.3・8.2 の表から書いた期待値）。
class IncidentFollowupTest(IncidentMetricsTest):
    T = server.parse_incident_time
    OPEN = dict(V1, detected='2026-11-28T10:05:00Z', dedupe_key='codex-task-board-runner/new-work-blocked')
    DONE = dict(OPEN, impact_resolved='2026-11-28T10:30:00Z', impact_resolved_evidence='"確認"')

    def stage(self, out, inc):
        for line in out.splitlines():
            if line.startswith('lolice_incident_followup_info{') and f'incident="{inc}"' in line:
                return dict(re.findall(r'(\w+)="([^"]*)"', line))['stage']
        return None

    def since(self, out, inc):
        return self.value(out, 'lolice_incident_followup_since_seconds', incident=inc)

    def test_stage_table(self):
        self.write('INC-6', **self.OPEN)
        self.write('INC-8', **dict(self.OPEN, dedupe_key='k8'), acknowledged='2026-11-28T10:07:00Z')
        self.write('INC-10', **dict(self.DONE, dedupe_key='k10'))
        self.write('INC-12', **dict(self.DONE, dedupe_key='k12'), postmortem='"[[Projects/x/pm]]"',
                   postmortem_at='2026-11-28T11:00:00Z', actions_open='1', actions_unverified='1',
                   actions_next_due='2026-12-01')
        self.write('INC-14', **dict(self.DONE, dedupe_key='k14'), postmortem='waived',
                   postmortem_at='2026-11-28T11:00:00Z', actions_open='0', actions_unverified='0')
        self.write('INC-16', **dict(self.DONE, dedupe_key='k16'), postmortem='waived',
                   postmortem_at='2026-11-28T11:00:00Z', closed='2026-11-28T12:00:00Z')
        out = self.out()
        T = server.parse_incident_time
        self.assertEqual((self.stage(out, 'INC-6'), self.since(out, 'INC-6')), ('needs_ack', T('2026-11-28T10:05:00Z')))
        self.assertEqual((self.stage(out, 'INC-8'), self.since(out, 'INC-8')), ('responding', T('2026-11-28T10:07:00Z')))
        self.assertEqual((self.stage(out, 'INC-10'), self.since(out, 'INC-10')),
                         ('needs_postmortem', T('2026-11-28T10:30:00Z')))
        self.assertEqual((self.stage(out, 'INC-12'), self.since(out, 'INC-12')),
                         ('actions_pending', T('2026-11-28T11:00:00Z')))
        self.assertEqual((self.stage(out, 'INC-14'), self.since(out, 'INC-14')),
                         ('ready_to_close', T('2026-11-28T11:00:00Z')))
        self.assertEqual((self.stage(out, 'INC-16'), self.since(out, 'INC-16')), ('closed', T('2026-11-28T12:00:00Z')))
        # 期限の日の終わり（UTC）
        self.assertEqual(self.value(out, 'lolice_incident_action_next_due_timestamp_seconds', incident='INC-12'),
                         T('2026-12-02T00:00:00Z'))
        self.assertIsNone(self.value(out, 'lolice_incident_action_next_due_timestamp_seconds', incident='INC-14'))

    def test_action_due_is_exported_before_postmortem(self):
        # 仕様 8.2: 再発防止策はポストモーテムの前にも足せる。closed 以外のどの段階でも期限を出す
        due = dict(actions_open='1', actions_next_due='2026-12-01')
        self.write('INC-6', **self.OPEN, **due)
        self.write('INC-8', **dict(self.OPEN, dedupe_key='k8'), acknowledged='2026-11-28T10:07:00Z', **due)
        self.write('INC-10', **dict(self.DONE, dedupe_key='k10'), **due)
        self.write('INC-14', **dict(self.DONE, dedupe_key='k14'), postmortem='waived',
                   postmortem_at='2026-11-28T11:00:00Z', closed='2026-11-28T12:00:00Z', actions_next_due='2026-12-01')
        self.write('INC-7', **self.OPEN, duplicate_of='INC-6', **due)
        out = self.out()
        T = server.parse_incident_time
        for inc, stage in (('INC-6', 'needs_ack'), ('INC-8', 'responding'), ('INC-10', 'needs_postmortem')):
            self.assertEqual(self.stage(out, inc), stage)
            self.assertEqual(self.value(out, 'lolice_incident_action_next_due_timestamp_seconds', incident=inc),
                             T('2026-12-02T00:00:00Z'), inc)
        self.assertIsNone(self.value(out, 'lolice_incident_action_next_due_timestamp_seconds', incident='INC-14'), 'closed')
        self.assertIsNone(self.value(out, 'lolice_incident_action_next_due_timestamp_seconds', incident='INC-7'), '重複')

    def test_open_keys_are_unresolved_counted_records_only(self):
        self.write('INC-6', **self.OPEN)
        self.write('INC-7', **self.OPEN, duplicate_of='INC-6')            # 重複は数えない
        self.write('INC-8', **dict(self.DONE, dedupe_key='resolved/key'))  # 解消済み
        self.write('INC-10', **dict(self.OPEN, dedupe_key='bad key"x'))    # key の形でない
        self.write('SYN-2', **dict(self.OPEN, dedupe_key='syn/key'), synthetic='true')
        self.write('INC-1', type='incident', status='resolved')           # legacy
        out = self.out()
        v = lambda **kv: self.value(out, 'lolice_incident_open_key_info', **kv)
        self.assertEqual(v(key='codex-task-board-runner/new-work-blocked', synthetic='false'), 1)
        self.assertEqual(out.count('lolice_incident_open_key_info{key="codex-task-board-runner/new-work-blocked"'), 1)
        self.assertIsNone(v(key='resolved/key'))
        self.assertEqual(v(key='invalid', synthetic='false'), 1)
        self.assertEqual(v(key='syn/key', synthetic='true'), 1)
        self.assertIsNone(self.stage(out, 'INC-7'), '重複として閉じた記録は段階を出さない')
        self.assertIsNone(self.stage(out, 'INC-1'), 'legacy は段階を出さない')

    def test_unreadable_followup_fields_are_invalid_not_guessed(self):
        self.write('INC-6', **self.OPEN, acknowledged='きのう')
        self.write('INC-8', **dict(self.DONE, dedupe_key='k8'), postmortem='waived', postmortem_at='2026-11-28T11:00:00Z',
                   actions_open='たくさん')
        self.write('INC-10', **dict(self.DONE, dedupe_key='k10'), postmortem='waived',
                   postmortem_at='2026-11-28T11:00:00Z', actions_open='1', actions_next_due='来週')
        out = self.out()
        for inc in ('INC-6', 'INC-8', 'INC-10'):
            self.assertEqual(self.info(out, inc)['state'], 'invalid', inc)
            self.assertIsNone(self.stage(out, inc), inc)

    def watch(self, status=None, drill=None, now=NOW):
        d = self.root / 'watch'
        d.mkdir(exist_ok=True)
        sf, df = d / 'status.json', d / 'drill.json'
        for f, text in ((sf, status), (df, drill)):
            if text is None:
                f.unlink(missing_ok=True)
            else:
                f.write_text(text)
        old = server.INCIDENT_WATCH_STATUS_FILE, server.INCIDENT_DRILL_FILE
        server.INCIDENT_WATCH_STATUS_FILE, server.INCIDENT_DRILL_FILE = str(sf), str(df)
        try:
            out = server.watch_metrics(now).decode()
        finally:
            server.INCIDENT_WATCH_STATUS_FILE, server.INCIDENT_DRILL_FILE = old
        for line in out.splitlines():
            if not line.startswith('#'):
                self.assertRegex(line, SAMPLE)
        return {l.split(' ')[0]: float(l.split(' ')[1]) for l in out.splitlines() if not l.startswith('#')}

    def test_watch_status(self):
        m = self.watch('{"consecutive":5,"blocked":true,"measurement_ok":true,"heartbeat":"2026-11-28T23:59:00Z",'
                       '"last_file_at":"2026-11-28T23:58:00Z","last_file_ok":false,"last_error":"secret-body \\"x\\""}')
        self.assertEqual(m['lolice_incident_watch_status_present'], 1)
        self.assertEqual(m['lolice_incident_watch_heartbeat_timestamp_seconds'], NOW - 60)
        self.assertEqual(m['lolice_incident_watch_consecutive_low'], 5)
        self.assertEqual(m['lolice_incident_watch_blocked'], 1)
        self.assertEqual(m['lolice_incident_watch_last_file_ok'], 0)
        self.assertEqual(m['lolice_incident_watch_last_file_timestamp_seconds'], NOW - 120)

    # 13.1・13.2: runner が書く開始抑止の状態。票の ID は出さず数だけ
    def start_guard(self, text):
        f = self.root / 'start-guard.json'
        f.unlink(missing_ok=True)
        if text is not None:
            f.write_text(text)
        old = server.START_GUARD_FILE
        server.START_GUARD_FILE = str(f)
        try:
            return self.watch('{"start_guard_ok":false,"measurement_ok":true}')
        finally:
            server.START_GUARD_FILE = old

    def test_start_guard(self):
        m = self.start_guard('{"heartbeat":"2026-11-28T23:59:00Z","decided":true,"stage":"soft","waiting":["BOXP-1","BOXP-2"],'
                             '"episode":{"started_at":"2026-11-28T23:50:00Z","prunes":2}}')
        self.assertEqual(m['codex_task_board_start_guard_heartbeat_timestamp_seconds'], NOW - 60)
        self.assertEqual(m['codex_task_board_start_guard_waiting'], 2)
        self.assertEqual(m['codex_task_board_start_guard_since_timestamp_seconds'], NOW - 600)
        self.assertEqual(m['codex_task_board_start_guard_prunes'], 2)
        self.assertEqual(m['lolice_incident_watch_start_guard_ok'], 0)
        m = self.start_guard('{"heartbeat":"2026-11-28T23:59:00Z","decided":true,"stage":"none","waiting":[],"episode":null}')
        self.assertEqual(m['codex_task_board_start_guard_waiting'], 0)
        self.assertNotIn('codex_task_board_start_guard_since_timestamp_seconds', m)

    def test_start_guard_unknown_is_not_zero(self):
        for text in (None, '{', '[]', '{}', '{"heartbeat":"2026-11-28T23:59:00Z","decided":false,"waiting":["BOXP-1"]}',
                     '{"heartbeat":"2026-11-28T23:59:00Z","decided":true,"waiting":"BOXP-1"}'):
            self.assertNotIn('codex_task_board_start_guard_waiting', self.start_guard(text), text)

    def test_watch_unfiled_after_recovery(self):
        # 仕様 7.3: 起票できないまま機能停止が終わった。成否は出さず、その時刻を出す
        m = self.watch('{"consecutive":0,"blocked":false,"measurement_ok":true,"heartbeat":"2026-11-28T23:59:00Z",'
                       '"last_file_at":"2026-11-28T23:50:00Z","last_file_ok":null,'
                       '"last_unfiled_at":"2026-11-28T23:55:00Z","last_error":"x"}')
        self.assertNotIn('lolice_incident_watch_last_file_ok', m)
        self.assertEqual(m['lolice_incident_watch_last_unfiled_timestamp_seconds'], NOW - 300)
        m = self.watch('{"consecutive":0,"blocked":false,"measurement_ok":true,"heartbeat":"2026-11-28T23:59:00Z",'
                       '"last_unfiled_at":"きのう"}')
        self.assertNotIn('lolice_incident_watch_last_unfiled_timestamp_seconds', m)

    def test_watch_measurement_failed(self):
        # 仕様 7.3・7.4: 機能停止を判定できない（どちらも測れない、または片方だけ測れてガード以上）。時刻は進むが measurement_ok は 0（アラートがこれを見る）
        m = self.watch('{"consecutive":2,"blocked":false,"measurement_ok":false,"heartbeat":"2026-11-28T23:59:00Z"}')
        self.assertEqual(m['lolice_incident_watch_measurement_ok'], 0)
        self.assertEqual(m['lolice_incident_watch_heartbeat_timestamp_seconds'], NOW - 60)
        m = self.watch('{"consecutive":0,"blocked":false,"measurement_ok":true,"heartbeat":"2026-11-28T23:59:00Z"}')
        self.assertEqual(m['lolice_incident_watch_measurement_ok'], 1)

    def test_watch_status_missing_or_broken(self):
        for text in (None, '{not json', '[1]'):
            m = self.watch(text)
            self.assertEqual(m['lolice_incident_watch_status_present'], 0, text)
            self.assertNotIn('lolice_incident_watch_last_file_ok', m)
        m = self.watch('{"consecutive":0,"blocked":false,"measurement_ok":true,"heartbeat":"2026-11-28T23:59:00Z"}')
        self.assertNotIn('lolice_incident_watch_last_file_ok', m, '起票を試みていない間は成否を出さない')

    def handoff(self, text, now=NOW):
        f = self.root / 'handoff.json'
        if text is None:
            f.unlink(missing_ok=True)
        else:
            f.write_text(text)
        old = server.INCIDENT_HANDOFF_STATUS_FILE
        server.INCIDENT_HANDOFF_STATUS_FILE = str(f)
        try:
            out = server.watch_metrics(now).decode()
        finally:
            server.INCIDENT_HANDOFF_STATUS_FILE = old
        for line in out.splitlines():
            if not line.startswith('#'):
                self.assertRegex(line, SAMPLE)
        return out, {l.split(' ')[0]: float(l.split(' ')[1]) for l in out.splitlines() if not l.startswith('#')}

    def test_handoff_status(self):
        # 仕様 11.4: 数だけを出す。記録・票の ID、失敗の本文は出さない
        out, m = self.handoff('{"heartbeat":"2026-11-28T23:59:00Z","ok":false,"targets":4,"active":1,"waiting_human":1,'
                              '"stalled":1,"errors":1,"incidents":[{"incident":"INC-6","ticket":"BOXP-799",'
                              '"state":"error","error":"secret-body"}]}')
        self.assertEqual(m['lolice_incident_handoff_status_present'], 1)
        self.assertEqual(m['lolice_incident_handoff_heartbeat_timestamp_seconds'], NOW - 60)
        self.assertEqual(m['lolice_incident_handoff_ok'], 0)
        for state in ('active', 'waiting_human', 'stalled', 'error'):
            self.assertEqual(m['lolice_incident_handoff_records{state="%s"}' % state], 1)
        for leaked in ('secret-body', 'INC-6', 'BOXP-799'):
            self.assertNotIn(leaked, out)

    def test_handoff_status_missing_or_broken(self):
        for text in (None, '{not json', '[1]'):
            _, m = self.handoff(text)
            self.assertEqual(m['lolice_incident_handoff_status_present'], 0, text)
            self.assertNotIn('lolice_incident_handoff_ok', m)
            self.assertNotIn('lolice_incident_handoff_records{state="stalled"}', m)
        # 必須項目（heartbeat と ok）の無い・読めない JSON は「読めていない」と同じ扱い（警告が出る側）
        for text in ('{}', '{"ok":true}', '{"heartbeat":"2026-11-28T23:59:00Z"}',
                     '{"heartbeat":"きのう","ok":true}', '{"heartbeat":"2026-11-28T23:59:00Z","ok":"yes"}'):
            _, m = self.handoff(text)
            self.assertEqual(m['lolice_incident_handoff_status_present'], 0, text)
        _, m = self.handoff('{"heartbeat":"きのう","ok":"yes","stalled":"たくさん","active":0}')
        self.assertNotIn('lolice_incident_handoff_heartbeat_timestamp_seconds', m)
        self.assertNotIn('lolice_incident_handoff_ok', m)
        self.assertNotIn('lolice_incident_handoff_records{state="stalled"}', m)
        self.assertEqual(m['lolice_incident_handoff_records{state="active"}'], 0)

    def test_drill_is_time_limited(self):
        iso = lambda t: server.datetime.fromtimestamp(t, server.timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')
        cases = [(None, 0), ('{not json', 0), ('[]', 0), ('{"until":"あした"}', 0),
                 ('{"until":"%s"}' % iso(NOW + 600), 1),
                 ('{"until":"%s"}' % iso(NOW - 1), 0),          # 期限切れ
                 ('{"until":"%s"}' % iso(NOW + 7201), 0)]       # 2 時間より先は受け付けない
        for text, want in cases:
            self.assertEqual(self.watch(drill=text)['lolice_incident_drill_active'], want, text)

    # ---- BOXP-1161（仕様 12.5）: 日次のアラート確認の状態 ----

    def review(self, text, now=NOW):
        f = self.root / 'daily-review.json'
        if text is None:
            f.unlink(missing_ok=True)
        else:
            f.write_text(text)
        old = server.ALERT_REVIEW_STATUS_FILE
        server.ALERT_REVIEW_STATUS_FILE = str(f)
        try:
            out = server.watch_metrics(now).decode()
        finally:
            server.ALERT_REVIEW_STATUS_FILE = old
        for line in out.splitlines():
            if not line.startswith('#'):
                self.assertRegex(line, SAMPLE)
        return out, {l.rsplit(' ', 1)[0]: float(l.rsplit(' ', 1)[1]) for l in out.splitlines() if not l.startswith('#')}

    REVIEW = ('{"next_run_at":"2026-11-29T00:30:00Z","ok":true,"attempts":0,"error":"secret-body","run_at":"%s",'
              '"items":[{"key":"alert/KubeJobFailed/longhorn-system","kind":"persistent","level":20},'
              '{"key":"alert/A/b","kind":"persistent","level":20},{"key":"x","kind":"new_incident","level":50}],'
              '"attention":[{"key":"alert/KubeJobFailed/longhorn-system","kind":"persistent","severity":"warning",'
              '"subject":"KubeJobFailed","namespace":"longhorn-system","incident":"","first":"secret-first"},'
              '{"key":"codex-task-board-runner/down","kind":"new_incident","severity":"critical",'
              '"subject":"codex-task-board-runner/down","namespace":"-","incident":"INC-12"}]}')

    def test_alert_review_status(self):
        out, m = self.review(self.REVIEW % '2026-11-28T00:30:00Z')   # 確認から 23.5 時間
        self.assertEqual(m['lolice_alert_review_status_present'], 1)
        self.assertEqual(m['lolice_alert_review_next_run_timestamp_seconds'], NOW + 1800)
        self.assertEqual(m['lolice_alert_review_last_run_timestamp_seconds'], NOW - 84600)
        self.assertEqual(m['lolice_alert_review_ok'], 1)
        self.assertEqual(m['lolice_alert_review_items{kind="persistent"}'], 2)
        self.assertEqual(m['lolice_alert_review_items{kind="new_incident"}'], 1)
        self.assertEqual(m['lolice_alert_review_items{kind="repeating"}'], 0)
        self.assertNotIn('lolice_alert_review_attention_info', out.replace('# HELP lolice_alert_review_attention_info', '').replace('# TYPE lolice_alert_review_attention_info', ''),
                         '確認から 23 時間を過ぎた項目は出さない（翌日の確認と重ねない）')
        for leaked in ('secret-body', 'secret-first'):
            self.assertNotIn(leaked, out)

    def test_alert_review_attention_is_exported_for_23_hours(self):
        out, m = self.review(self.REVIEW % '2026-11-28T01:00:01Z')   # 確認から 23 時間弱
        self.assertEqual(m['lolice_alert_review_attention_info{kind="persistent",subject="KubeJobFailed",'
                           'subject_namespace="longhorn-system",subject_severity="warning",incident=""}'], 1)
        self.assertEqual(m['lolice_alert_review_attention_info{kind="new_incident",subject="codex-task-board-runner/down",'
                           'subject_namespace="-",subject_severity="critical",incident="INC-12"}'], 1)
        _, m = self.review(self.REVIEW % '2026-11-28T01:00:00Z')     # ちょうど 23 時間
        self.assertFalse([k for k in m if k.startswith('lolice_alert_review_attention_info')])

    def test_alert_review_quiet_day_exports_no_attention(self):
        _, m = self.review('{"next_run_at":"2026-11-29T00:30:00Z","ok":true,"run_at":"2026-11-28T23:30:00Z","items":[],"attention":[]}')
        self.assertEqual(m['lolice_alert_review_status_present'], 1)
        self.assertEqual(m['lolice_alert_review_ok'], 1)
        self.assertFalse([k for k in m if k.startswith('lolice_alert_review_attention_info')])
        self.assertEqual(m['lolice_alert_review_items{kind="persistent"}'], 0)

    def test_alert_review_failed_keeps_previous_attention(self):
        # 仕様 12.1: 失敗した回は前回の通知内容を変えない。成否は 0（欠測のアラートがこれを見る）
        text = (self.REVIEW % '2026-11-28T12:00:00Z').replace('"ok":true', '"ok":false')
        _, m = self.review(text)
        self.assertEqual(m['lolice_alert_review_ok'], 0)
        self.assertEqual(len([k for k in m if k.startswith('lolice_alert_review_attention_info')]), 2)

    def test_alert_review_missing_or_broken(self):
        for text in (None, '{not json', '[1]', '{}', '{"ok":true}', '{"next_run_at":"あした","ok":true}'):
            _, m = self.review(text)
            self.assertEqual(m['lolice_alert_review_status_present'], 0, text)
            self.assertNotIn('lolice_alert_review_next_run_timestamp_seconds', m)
        # まだ 1 回も確認していない（予定だけある）: 成否も項目も出さない
        _, m = self.review('{"next_run_at":"2026-11-29T00:30:00Z"}')
        self.assertEqual(m['lolice_alert_review_status_present'], 1)
        self.assertNotIn('lolice_alert_review_ok', m)
        self.assertNotIn('lolice_alert_review_last_run_timestamp_seconds', m)
        self.assertFalse([k for k in m if k.startswith('lolice_alert_review_items')])

    def test_alert_review_labels_are_checked(self):
        # 形の違う値は ? に置き換え、種類が違う項目は出さない。20 件まで
        bad = ('{"next_run_at":"2026-11-29T00:30:00Z","ok":true,"run_at":"2026-11-28T23:30:00Z","items":[],"attention":['
               '{"kind":"persistent","subject":"a\\"b\\nc","namespace":"n s","severity":"sev9","incident":"INC-x"},'
               '{"kind":"other","subject":"X","namespace":"-"},"text"]}')
        out, m = self.review(bad)
        self.assertEqual(m['lolice_alert_review_attention_info{kind="persistent",subject="?",subject_namespace="?",'
                           'subject_severity="warning",incident=""}'], 1)
        self.assertEqual(len([k for k in m if k.startswith('lolice_alert_review_attention_info')]), 1)
        many = ','.join('{"kind":"repeating","subject":"A%d","namespace":"-","severity":"warning"}' % i for i in range(30))
        _, m = self.review('{"next_run_at":"2026-11-29T00:30:00Z","ok":true,"run_at":"2026-11-28T23:30:00Z","items":[],"attention":[%s]}' % many)
        self.assertEqual(len([k for k in m if k.startswith('lolice_alert_review_attention_info')]), 20)


if __name__ == '__main__':
    unittest.main()
