"""Run the actual bootstrap Python against isolated fixture files."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]


class BootstrapTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        deployment = yaml.safe_load((ROOT / 'argoproj/hermes-agent/deployment.yaml').read_text())
        cls.script = deployment['spec']['template']['spec']['initContainers'][0]['command'][2]
        cls.data = yaml.safe_load((ROOT / 'argoproj/hermes-agent/configmap.yaml').read_text())['data']

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(dir=ROOT)
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        (self.root / 'bootstrap').mkdir()
        (self.root / 'data').mkdir()
        for name in ('task_board_webhook_route.json', 'kohako_home_reminder_route.json', 'alertmanager_webhook_route.json'):
            (self.root / 'bootstrap' / name).write_text(self.data[name])

    def run_block(self, marker, prefix, env=None):
        start = self.script.index(prefix) + len(prefix)
        end = self.script.index('\n' + marker + '\n', start)
        code = self.script[start:end].replace('/opt/data/', str(self.root / 'data') + '/').replace('/bootstrap/', str(self.root / 'bootstrap') + '/')
        code = code.replace('/bootstrap-plugins/', str(self.root / 'bootstrap-plugins') + '/')
        code = code.replace('os.chown(tmp, 1000, 10000)', 'os.chown(tmp, os.getuid(), os.getgid())')
        run_env = {k: v for k, v in os.environ.items() if k != 'KOHAKO_HIKAE_ENABLED'}
        run_env.update(env or {})
        return subprocess.run(['python3', '-c', code], text=True, capture_output=True, check=True, env=run_env).stdout

    def test_channel_route_only(self):
        """BOXP-556: task-board-channel is the only Task Board route; the former Telegram route is removed."""
        managed = json.loads(self.data['task_board_webhook_route.json'])
        self.assertEqual(list(managed), ['task-board-channel'])
        channel = managed['task-board-channel']
        self.assertEqual(channel['deliver'], 'boxp_notify')
        self.assertEqual(channel['deliver_extra'], {'chat_id': 'tb:{event_id}'})
        self.assertFalse(channel['mirror_to_session'])
        self.assertTrue(channel['enabled'])
        self.assertEqual(channel['script'], 'task_board_webhook_filter.sh')
        self.assertIn('Owner の返信は家の会話で受け', channel['prompt'])
        self.assertIn('最終応答は通知用 channel が家', channel['prompt'])
        for gone in ('mirror_to_session）', 'Telegram セッションで受ける', '[Webhook delivery: task-board]'):
            self.assertNotIn(gone, channel['prompt'])
        # BOXP-844 A3: a resend of one id must render the same text (Hermes compares it), so the
        # prompt carries no per-send counter.
        for counter in ('{attempt}', '{redelivery}'):
            self.assertNotIn(counter, channel['prompt'])
        # BOXP-903 N6 (waiting-lane spec 14, stage 7): a run that entered Waiting on a time-less
        # external hold is not an Owner notification; only a Kohako request in the Notes is carried out.
        self.assertIn('to_status=waiting', channel['prompt'])
        self.assertIn('本人通知の対象にしません', channel['prompt'])
        self.assertIn('result=continued', channel['prompt'])
        # A stale waiting event that arrives after the ticket moved to Blocked is judged by the current
        # status, so an Owner-needed Blocked is still reported.
        self.assertIn('現在の status も waiting のときだけ', channel['prompt'])
        self.assertIn('waiting 以外なら古い event（順序逆転）なので 4a は適用せず', channel['prompt'])
        # notify_mode=inbox forbids every continuation operation (step 1), so the Kohako request in 4a
        # is left to the morning reconciliation instead of contacting outside parties at night.
        self.assertIn('notify_mode=inbox のときは手順 1 のとおりその依頼も行わず', channel['prompt'])
        self.assertIn('notify_mode=inbox 以外で', channel['prompt'])
        # A PVC written by the previous bootstrap: the old route, the derived channel route, a dynamic one.
        old = {'task-board': {'deliver': 'telegram', 'mirror_to_session': True, 'enabled': True},
               'task-board-channel': {'deliver': 'boxp_notify', 'enabled': False, 'prompt': 'stale'},
               'dynamic': {'deliver': 'log'}}
        (self.root / 'data/webhook_subscriptions.json').write_text(json.dumps(old))
        out = self.run_block('PY', "python3 - <<'PY'\n")
        self.assertIn('[bootstrap] removed the former task-board webhook route', out)
        routes = json.loads((self.root / 'data/webhook_subscriptions.json').read_text())
        self.assertNotIn('task-board', routes)
        self.assertEqual(routes['task-board-channel'], channel)
        self.assertEqual(routes['dynamic'], {'deliver': 'log'})
        self.assertIn('kohako-home-reminder', routes)
        self.assertFalse(routes['alertmanager']['enabled'])  # no secret in this fixture: fail closed
        # A second Pod start changes nothing and reports no removal.
        before = (self.root / 'data/webhook_subscriptions.json').read_text()
        self.assertNotIn('removed the former', self.run_block('PY', "python3 - <<'PY'\n"))
        self.assertEqual((self.root / 'data/webhook_subscriptions.json').read_text(), before)

    def test_display_migration(self):
        path = self.root / 'data/config.yaml'
        prefix = "python3 - <<'PYDISPLAY'\n"
        original = 'platforms:\n  telegram: yes\ndisplay:\n  tool_progress: new\nother: 42\n'
        path.write_text(original)
        path.chmod(0o640)
        self.run_block('PYDISPLAY', prefix)
        changed = path.read_text()
        self.assertEqual(changed, original.replace('display:\n', 'display:\n  platforms:\n    webhook:\n      suppress_warning_notifications: true\n'))
        self.assertEqual(path.stat().st_mode & 0o777, 0o640)
        self.run_block('PYDISPLAY', prefix)
        self.assertEqual(path.read_text(), changed)
        for invalid in ('display: {}\n', 'display:\n  platforms: {}\n', 'display: null\n', 'other: 1\n', 'display:\n  tool_progress: new\ndisplay:\n  tool_progress: old\n'):
            path.write_text(invalid)
            self.assertIn('[bootstrap] WARNING', self.run_block('PYDISPLAY', prefix))
            self.assertEqual(path.read_text(), invalid)

    def test_watchdog_migration(self):
        path = self.root / 'data/config.yaml'
        prefix = "python3 - <<'PYWATCHDOG'\n"
        original = 'model: x\ndisplay:\n  tool_progress: new\n'
        path.write_text(original)
        path.chmod(0o640)
        self.assertIn('configured gateway loop watchdog tolerance', self.run_block('PYWATCHDOG', prefix))
        changed = path.read_text()
        self.assertTrue(changed.startswith(original))
        loaded = yaml.safe_load(changed)
        self.assertEqual(loaded['gateway'], {'loop_watchdog_max_strikes': 20})
        self.assertEqual({k: v for k, v in loaded.items() if k != 'gateway'}, yaml.safe_load(original))
        self.assertEqual(path.stat().st_mode & 0o777, 0o640)
        self.assertIn('already configured', self.run_block('PYWATCHDOG', prefix))
        self.assertEqual(path.read_text(), changed)
        for kept, expected in (('gateway:\n  loop_watchdog_max_strikes: 5\n', 'already configured'),
                               ('loop_watchdog_max_strikes: 7\n', 'already configured'),
                               ('gateway: [\n', '[bootstrap] WARNING'),
                               ('gateway: [a]\n', '[bootstrap] WARNING'),
                               ('gateway: 3\n', '[bootstrap] WARNING'),
                               ('gateway: {a: 1,\n  b: 2}\n', '[bootstrap] WARNING')):
            path.write_text(kept)
            self.assertIn(expected, self.run_block('PYWATCHDOG', prefix))
            self.assertEqual(path.read_text(), kept)
        # An existing gateway section keeps its other settings and gains the key.
        for before, after in (
                ('model: x\ngateway:\n  other: 1\n  nested:\n    a: b\nlast: 1\n',
                 'model: x\ngateway:\n  loop_watchdog_max_strikes: 20\n  other: 1\n  nested:\n    a: b\nlast: 1\n'),
                ('gateway:  # note\n\n    # c\n    other: 1\n',
                 'gateway:  # note\n    loop_watchdog_max_strikes: 20\n\n    # c\n    other: 1\n'),
                ('gateway:\nlast: 1\n', 'gateway:\n  loop_watchdog_max_strikes: 20\nlast: 1\n'),
                ('model: x\ngateway:', 'model: x\ngateway:\n  loop_watchdog_max_strikes: 20\n'),
                ('gateway: {}\n', 'gateway: {loop_watchdog_max_strikes: 20}\n'),
                ('gateway: {other: 1}  # c\n', 'gateway: {loop_watchdog_max_strikes: 20, other: 1}  # c\n')):
            path.write_text(before)
            self.assertIn('configured gateway loop watchdog tolerance', self.run_block('PYWATCHDOG', prefix))
            self.assertEqual(path.read_text(), after)
            self.assertIn('already configured', self.run_block('PYWATCHDOG', prefix))
            self.assertEqual(path.read_text(), after)

    # BOXP-1218: the deployed values (vault spec "BOXP-1218: 6.3 Astra への切り替え", examples 13-17).
    MODEL_DEPLOYED = (('REVISION = "BOXP-1218-astra-20261213"', 'FROM = "gpt-6.2-sol"', 'TO = "gpt-6.3-astra"'))
    MODEL_U1 = (('REVISION = "BOXP-706-u1-20261127"', 'FROM = "gpt-6.1-sol"', 'TO = "gpt-6.2-sol"'))

    def model_values(self, values):
        script = type(self).script
        for a, b in zip(self.MODEL_DEPLOYED, values):
            self.assertEqual(script.count(a), 1, a)
            script = script.replace(a, b)
        self.script = script

    def test_default_model_migration(self):
        """BOXP-706 TD-08: expected results come from the vault spec
        Projects/kohako-opus-migration/default-model-spec (examples 1-12). BOXP-1218 keeps them on the same
        code with the 6.1 -> 6.2 values put back."""
        self.model_values(self.MODEL_U1)
        path = self.root / 'data/config.yaml'
        marker = self.root / 'data/.boxp-default-model-revision'
        prefix = "python3 - <<'PYMODEL'\n"
        revision = 'BOXP-706-u1-20261127'
        head = '# top\nmodel:\n  provider: openai-codex\n'
        tail = '  base_url: https://chatgpt.com/backend-api/codex\ndisplay:\n  tool_progress: new\n'

        def start(text, mark=None):
            path.write_text(text)
            path.chmod(0o640)
            if mark is None:
                marker.unlink(missing_ok=True)
            else:
                marker.write_text(mark)
            return self.run_block('PYMODEL', prefix)

        # Example 1: only the value of model.default changes; the marker is written.
        out = start(head + '  default: gpt-6.1-sol\n' + tail)
        self.assertIn('[bootstrap] default model gpt-6.1-sol -> gpt-6.2-sol', out)
        self.assertNotIn('WARNING', out)
        changed = head + '  default: gpt-6.2-sol\n' + tail
        self.assertEqual(path.read_text(), changed)
        self.assertEqual(path.stat().st_mode & 0o777, 0o640)
        self.assertEqual(marker.read_text().strip(), revision)
        self.assertFalse((self.root / 'data/config.yaml.tmp').exists())
        # Example 2: a second start changes nothing.
        out = self.run_block('PYMODEL', prefix)
        self.assertNotIn('WARNING', out)
        self.assertEqual(path.read_text(), changed)
        # Example 3: a value the Owner chose by hand after the migration is not overwritten.
        by_hand = head + '  default: gpt-6.1-sol\n' + tail
        out = start(by_hand, mark=revision + '\n')
        self.assertNotIn('->', out)
        self.assertEqual(path.read_text(), by_hand)
        self.assertEqual(marker.read_text().strip(), revision)
        # Example 4: already on the target; config untouched, marker written.
        out = start(changed)
        self.assertNotIn('WARNING', out)
        self.assertEqual(path.read_text(), changed)
        self.assertEqual(marker.read_text().strip(), revision)
        # Examples 5-7 and other unsupported shapes: warn, change neither config nor marker.
        for kept in (head + '  default: gpt-5.6-terra\n' + tail,
                     '# top\nmodel:\n  provider: custom\n  default: gpt-6.1-sol\n' + tail,
                     'model:\n  default: gpt-6.1-sol\n' + tail,
                     'model: gpt-6.1-sol\ndisplay: {}\n',
                     'model: {provider: openai-codex, default: gpt-6.1-sol}\n',
                     head + '  default: gpt-6.1-sol\n' + tail + 'model:\n  provider: openai-codex\n  default: gpt-6.1-sol\n',
                     head + '  default: &m gpt-6.1-sol\n' + tail,
                     head + '  default:\n    gpt-6.1-sol\n' + tail,
                     # Example 12: the shape is checked before an already-migrated default is marked.
                     'model: {provider: openai-codex, default: gpt-6.2-sol}\n',
                     head + '  default: gpt-6.2-sol\n' + tail + 'model:\n  provider: openai-codex\n  default: gpt-6.2-sol\n',
                     'display: {}\n',
                     'model: [\n'):
            out = start(kept)
            self.assertIn('[bootstrap] WARNING', out, kept)
            self.assertEqual(path.read_text(), kept)
            self.assertFalse(marker.exists(), kept)
        # Example 8: quotes and trailing comments stay; model.model with the same value follows.
        out = start(head + '  default: "gpt-6.1-sol"  # main\n  model: gpt-6.1-sol\n' + tail)
        self.assertEqual(path.read_text(), head + '  default: "gpt-6.2-sol"  # main\n  model: gpt-6.2-sol\n' + tail)
        self.assertEqual(marker.read_text().strip(), revision)
        out = start("model:   # note\n    # c\n\n    default: 'gpt-6.1-sol'\n    provider: openai-codex")
        self.assertEqual(path.read_text(), "model:   # note\n    # c\n\n    default: 'gpt-6.2-sol'\n    provider: openai-codex")
        # Example 11: model.model with another value is left alone; only default moves.
        out = start(head + '  default: gpt-6.1-sol\n  model: gpt-5.6-terra\n' + tail)
        self.assertNotIn('WARNING', out)
        self.assertEqual(path.read_text(), head + '  default: gpt-6.2-sol\n  model: gpt-5.6-terra\n' + tail)
        self.assertEqual(marker.read_text().strip(), revision)
        # Example 9: the same key in other sections is not touched.
        other = ('fallback:\n  default: gpt-6.1-sol\n  provider: openai-codex\n' + head + '  default: gpt-6.1-sol\n'
                 '  nested:\n    default: gpt-6.1-sol\n' + tail + 'cron:\n  default: gpt-6.1-sol\n')
        start(other)
        self.assertEqual(path.read_text(), other.replace(head + '  default: gpt-6.1-sol\n', head + '  default: gpt-6.2-sol\n'))
        # A marker from another revision does not stop this revision (example 10, forward direction).
        out = start(head + '  default: gpt-6.1-sol\n' + tail, mark='BOXP-000-older\n')
        self.assertEqual(path.read_text(), changed)
        self.assertEqual(marker.read_text().strip(), revision)

    def test_default_model_rollback(self):
        """Spec example 10: swapping FROM/TO under a new REVISION returns the default to 6.1."""
        path = self.root / 'data/config.yaml'
        marker = self.root / 'data/.boxp-default-model-revision'
        prefix = "python3 - <<'PYMODEL'\n"
        self.model_values(self.MODEL_U1)
        script = self.script
        for a, b in (('REVISION = "BOXP-706-u1-20261127"', 'REVISION = "BOXP-706-u1-rollback"'),
                     ('FROM = "gpt-6.1-sol"', 'FROM = "gpt-6.2-sol"'), ('TO = "gpt-6.2-sol"', 'TO = "gpt-6.1-sol"')):
            self.assertEqual(script.count(a), 1, a)
            script = script.replace(a, b)
        self.script = script
        text = 'model:\n  provider: openai-codex\n  default: gpt-6.2-sol\n  base_url: x\n'
        path.write_text(text)
        marker.write_text('BOXP-706-u1-20261127\n')
        out = self.run_block('PYMODEL', prefix)
        self.assertIn('[bootstrap] default model gpt-6.2-sol -> gpt-6.1-sol', out)
        self.assertEqual(path.read_text(), text.replace('gpt-6.2-sol', 'gpt-6.1-sol'))
        self.assertEqual(marker.read_text().strip(), 'BOXP-706-u1-rollback')

    def test_default_model_astra(self):
        """BOXP-1218: examples 13-17 of the vault spec (6.2 Sol -> 6.3 Astra), written before the values changed."""
        path = self.root / 'data/config.yaml'
        marker = self.root / 'data/.boxp-default-model-revision'
        prefix = "python3 - <<'PYMODEL'\n"
        revision = 'BOXP-1218-astra-20261213'
        prod = 'model:\n  provider: openai-codex\n  default: {}\n  base_url: \'\'\n  supports_vision: true\ndisplay:\n  tool_progress: new\n'

        def start(text, mark):
            path.write_text(text)
            path.chmod(0o640)
            marker.write_text(mark)
            return self.run_block('PYMODEL', prefix)

        # Example 13: the production shape moves to 6.3 Astra; nothing else changes; the marker is renamed.
        out = start(prod.format('gpt-6.2-sol'), 'BOXP-706-u1-20261127\n')
        self.assertIn('[bootstrap] default model gpt-6.2-sol -> gpt-6.3-astra', out)
        self.assertNotIn('WARNING', out)
        self.assertEqual(path.read_text(), prod.format('gpt-6.3-astra'))
        self.assertEqual(path.stat().st_mode & 0o777, 0o640)
        self.assertEqual(marker.read_text().strip(), revision)
        # Example 14: a second start, or the Owner's later choice of 6.2 Sol, is left alone.
        out = self.run_block('PYMODEL', prefix)
        self.assertNotIn('->', out)
        self.assertEqual(path.read_text(), prod.format('gpt-6.3-astra'))
        out = start(prod.format('gpt-6.2-sol'), revision + '\n')
        self.assertNotIn('->', out)
        self.assertEqual(path.read_text(), prod.format('gpt-6.2-sol'))
        self.assertEqual(marker.read_text().strip(), revision)
        # Example 15: already on 6.3 Astra; only the marker changes.
        out = start(prod.format('gpt-6.3-astra'), 'BOXP-706-u1-20261127\n')
        self.assertNotIn('WARNING', out)
        self.assertEqual(path.read_text(), prod.format('gpt-6.3-astra'))
        self.assertEqual(marker.read_text().strip(), revision)
        # Example 16: another model chosen by hand: warn, change neither config nor marker.
        out = start(prod.format('gpt-6.1-sol'), 'BOXP-706-u1-20261127\n')
        self.assertIn('[bootstrap] WARNING', out)
        self.assertEqual(path.read_text(), prod.format('gpt-6.1-sol'))
        self.assertEqual(marker.read_text().strip(), 'BOXP-706-u1-20261127')
        # Example 17: the rollback PR (new REVISION, FROM/TO swapped) returns the default to 6.2 Sol.
        self.model_values(('REVISION = "BOXP-1218-astra-rollback"', 'FROM = "gpt-6.3-astra"', 'TO = "gpt-6.2-sol"'))
        out = start(prod.format('gpt-6.3-astra'), revision + '\n')
        self.assertIn('[bootstrap] default model gpt-6.3-astra -> gpt-6.2-sol', out)
        self.assertEqual(path.read_text(), prod.format('gpt-6.2-sol'))
        self.assertEqual(marker.read_text().strip(), 'BOXP-1218-astra-rollback')

    # --- BOXP-706 TD-04 (Owner choice H1): expected results come from the vault spec
    # Projects/kohako-opus-migration/compression-trial-spec (examples 1-12), not from the script.
    # The deployed block is the abort (2026-12-12: REVISION BOXP-706-h1-abort-20261212, FROM 120000,
    # TO None). The trial-start examples run the same code with the start values put back.
    COMPRESSION_PREFIX = "python3 - <<'PYCOMPRESSION'\n"
    COMPRESSION_REVISION = 'BOXP-706-h1-20261211'
    COMPRESSION_ABORT = 'BOXP-706-h1-abort-20261212'

    def compression_values(self, pairs):
        script = type(self).script
        start = script.index(self.COMPRESSION_PREFIX)
        for a, b in pairs:
            self.assertEqual(script.count(a, start), 1, a)
            script = script[:start] + script[start:].replace(a, b, 1)
        self.script = script

    def compression_start(self, text, mark=None):
        path = self.root / 'data/config.yaml'
        marker = self.root / 'data/.boxp-compression-trial-revision'
        path.write_text(text)
        path.chmod(0o640)
        if mark is None:
            marker.unlink(missing_ok=True)
        else:
            marker.write_text(mark)
        return self.run_block('PYCOMPRESSION', self.COMPRESSION_PREFIX)

    def test_compression_trial(self):
        self.compression_values((('REVISION = "BOXP-706-h1-abort-20261212"', 'REVISION = "BOXP-706-h1-20261211"'),
                                 ('FROM = 120000', 'FROM = None'), ('TO = None', 'TO = 120000')))
        path = self.root / 'data/config.yaml'
        marker = self.root / 'data/.boxp-compression-trial-revision'
        rev = self.COMPRESSION_REVISION
        base = '# top\nmodel:\n  provider: openai-codex\n  default: gpt-6.2-sol\nauxiliary:\n  compression:\n    provider: auto\n'
        # Example 1: no compression section -> appended at the end, nothing else changes, marker written.
        out = self.compression_start(base)
        self.assertNotIn('WARNING', out)
        self.assertIn('[bootstrap] compression.threshold_tokens None -> 120000', out)
        text = path.read_text()
        self.assertTrue(text.startswith(base), text)
        self.assertEqual(yaml.safe_load(text), {**yaml.safe_load(base), 'compression': {'threshold_tokens': 120000}})
        self.assertEqual(path.stat().st_mode & 0o777, 0o640)
        self.assertEqual(marker.read_text().strip(), rev)
        self.assertFalse((self.root / 'data/config.yaml.tmp').exists())
        # Example 2: a second start changes nothing.
        out = self.run_block('PYCOMPRESSION', self.COMPRESSION_PREFIX)
        self.assertNotIn('WARNING', out)
        self.assertEqual(path.read_text(), text)
        # Example 3: a value the Owner set by hand after the migration is not overwritten.
        by_hand = base + 'compression:\n  threshold_tokens: 150000\n'
        out = self.compression_start(by_hand, mark=rev + '\n')
        self.assertNotIn('->', out)
        self.assertEqual(path.read_text(), by_hand)
        # Example 3 (also): the Owner returned it to null by hand; it stays null.
        by_hand = base + 'compression:\n  threshold_tokens: null\n'
        out = self.compression_start(by_hand, mark=rev + '\n')
        self.assertNotIn('WARNING', out)
        self.assertEqual(path.read_text(), by_hand)
        # Example 4: already the target; config untouched, marker written.
        done = base + 'compression:\n  threshold_tokens: 120000\n'
        out = self.compression_start(done)
        self.assertNotIn('WARNING', out)
        self.assertEqual(path.read_text(), done)
        self.assertEqual(marker.read_text().strip(), rev)
        # Example 5: section without the key -> one line right after the header, child indent.
        out = self.compression_start(base + 'compression:\n  enabled: true\n  threshold: 0.5\ndisplay: {}\n')
        self.assertEqual(path.read_text(), base + 'compression:\n  threshold_tokens: 120000\n  enabled: true\n  threshold: 0.5\ndisplay: {}\n')
        self.assertEqual(marker.read_text().strip(), rev)
        # Example 6: explicit null keeps its indent and trailing comment.
        out = self.compression_start(base + 'compression:\n    # note\n    threshold_tokens: null  # memo\n    enabled: true\n')
        self.assertEqual(path.read_text(), base + 'compression:\n    # note\n    threshold_tokens: 120000  # memo\n    enabled: true\n')
        self.assertEqual(marker.read_text().strip(), rev)
        # Example 10: an empty section gets the key with indent 2.
        out = self.compression_start(base + 'compression:\ndisplay: {}\n')
        self.assertEqual(path.read_text(), base + 'compression:\n  threshold_tokens: 120000\ndisplay: {}\n')
        self.assertEqual(marker.read_text().strip(), rev)
        # Example 9: the same names in other sections are not touched.
        other = base.replace('    provider: auto\n', '    provider: auto\n    threshold_tokens: 5000\n') + 'cron:\n  compression:\n    threshold_tokens: 7\n'
        out = self.compression_start(other)
        self.assertNotIn('WARNING', out)
        result = yaml.safe_load(path.read_text())
        self.assertEqual(result, {**yaml.safe_load(other), 'compression': {'threshold_tokens': 120000}})
        # Rule 4b only applies when TO is None: a start that finds a null block of the marker's revision fills it in.
        nulled = base + '# BOXP-000-older: compress history from null tokens (spec: compression-trial-spec)\ncompression:\n  threshold_tokens: null\n'
        out = self.compression_start(nulled, mark='BOXP-000-older\n')
        self.assertEqual(path.read_text(), nulled.replace('threshold_tokens: null', 'threshold_tokens: 120000'))
        # Example 12: a marker of another revision does not stop this one.
        out = self.compression_start(base, mark='BOXP-000-older\n')
        self.assertEqual(yaml.safe_load(path.read_text())['compression'], {'threshold_tokens': 120000})
        self.assertEqual(marker.read_text().strip(), rev)
        # Examples 7, 8 and other unsupported shapes: warn, change neither config nor marker.
        for kept in (base + 'compression:\n  threshold_tokens: 80000\n',
                     base + 'compression: {enabled: true}\n',
                     base + 'compression: {threshold_tokens: 120000}\n',
                     base + 'compression:\n  enabled: true\ncompression:\n  enabled: false\n',
                     base + 'compression: off\n',
                     base + 'compression:\n  - a\n',
                     base + 'compression:\n  threshold_tokens:\n    null\n',
                     '- a\n- b\n',
                     'model: [\n'):
            out = self.compression_start(kept)
            self.assertIn('[bootstrap] WARNING', out, kept)
            self.assertEqual(path.read_text(), kept)
            self.assertFalse(marker.exists(), kept)

    def test_compression_trial_rollback(self):
        """Spec examples 11, 13-15: the deployed abort block (FROM 120000 / TO None)."""
        path = self.root / 'data/config.yaml'
        marker = self.root / 'data/.boxp-compression-trial-revision'
        abort = self.COMPRESSION_ABORT
        before = '# top\nmodel:\n  provider: openai-codex\n  default: gpt-6.2-sol\nauxiliary:\n  compression:\n    provider: auto\n'
        added = ('# BOXP-706-h1-20261211: compress history from 120000 tokens (spec: compression-trial-spec)\n'
                 'compression:\n  threshold_tokens: 120000\n')
        # Example 13: the three lines example 1 appended are removed; the file equals the pre-trial text.
        out = self.compression_start(before + added, mark=self.COMPRESSION_REVISION + '\n')
        self.assertNotIn('WARNING', out)
        self.assertIn('[bootstrap] compression.threshold_tokens 120000 -> None', out)
        self.assertEqual(path.read_text(), before)
        self.assertEqual(path.stat().st_mode & 0o777, 0o640)
        self.assertEqual(marker.read_text().strip(), abort)
        self.assertFalse((self.root / 'data/config.yaml.tmp').exists())
        # Example 2 for the abort: a second start changes nothing.
        out = self.run_block('PYCOMPRESSION', self.COMPRESSION_PREFIX)
        self.assertNotIn('WARNING', out)
        self.assertEqual(path.read_text(), before)
        # Example 11: an Owner-shaped section (comment kept) gets null instead of being removed.
        text = 'model:\n  provider: openai-codex\ncompression:\n  threshold_tokens: 120000  # BOXP-706 H1\n'
        out = self.compression_start(text, mark=self.COMPRESSION_REVISION + '\n')
        self.assertIn('[bootstrap] compression.threshold_tokens 120000 -> None', out)
        self.assertEqual(path.read_text(), text.replace('120000  #', 'null  #'))
        self.assertIsNone(yaml.safe_load(path.read_text())['compression']['threshold_tokens'])
        self.assertEqual(marker.read_text().strip(), abort)
        # Example 14: the appended block no longer matches exactly -> not removed, null written.
        for changed, mark in ((before + added.replace('BOXP-706-h1-20261211:', 'BOXP-000-other:'), self.COMPRESSION_REVISION),
                              (before + added + 'display: {}\n', self.COMPRESSION_REVISION),
                              (before + added.replace('  threshold_tokens', '    threshold_tokens'), self.COMPRESSION_REVISION),
                              (before + added, 'BOXP-000-older')):
            out = self.compression_start(changed, mark=mark + '\n')
            self.assertNotIn('WARNING', out, changed)
            result = yaml.safe_load(path.read_text())
            self.assertEqual(result, {**yaml.safe_load(changed), 'compression': {'threshold_tokens': None}}, changed)
            self.assertIn('compression:', path.read_text(), changed)
            self.assertEqual(marker.read_text().strip(), abort)
        # Example 15: after the abort a value set by hand stays.
        for by_hand in (before + 'compression:\n  threshold_tokens: 150000\n', before + added):
            out = self.compression_start(by_hand, mark=abort + '\n')
            self.assertNotIn('->', out)
            self.assertEqual(path.read_text(), by_hand)
        # Example 7 for the abort: a value other than 120000 is left with a warning.
        kept = before + 'compression:\n  threshold_tokens: 80000\n'
        out = self.compression_start(kept, mark=self.COMPRESSION_REVISION + '\n')
        self.assertIn('[bootstrap] WARNING', out)
        self.assertEqual(path.read_text(), kept)
        self.assertEqual(marker.read_text().strip(), self.COMPRESSION_REVISION)


    # --- BOXP-786: kohako-hikae switch. Expected values come from the spec examples
    # (vault Projects/kohako-hikae/spec.md, "本番への導入", rules D1-D6), not from the script.
    HIKAE_FILES = ('plugin.yaml', '__init__.py', 'core.py')

    def hikae_boot(self, value):
        """One Pod start: the switch block, then the shared enable block, as the init container runs them."""
        env = {} if value is None else {'KOHAKO_HIKAE_ENABLED': value}
        out = self.run_block('PYHIKAE', "python3 - <<'PYHIKAE'\n", env)
        return out + self.run_block('PYCONFIG', "python3 - <<'PYCONFIG'\n", env)

    def hikae_setup(self, enabled_block):
        src = self.root / 'bootstrap-plugins/kohako-hikae'
        src.mkdir(parents=True)
        for name in self.HIKAE_FILES:
            (src / name).write_bytes((ROOT / 'argoproj/hermes-agent/plugins/kohako-hikae' / name).read_bytes())
        (self.root / 'data/plugins').mkdir()
        keep = self.root / 'data/plugin-data/kohako-hikae'
        keep.mkdir(parents=True)
        (keep / 'hikae.db').write_bytes(b'kept')
        (keep / 'hikae.db.guard').write_bytes(b'guard')
        others = ['kohako-g2-context', 'boxp-ai-ops-observer', 'kohako-vault-image', 'kohako-g2-realtime', 'boxp-langfuse-observer', 'boxp-notify', 'kohako-location', 'kohako-attachments', 'kohako-phone-relay', 'boxp-prompt-cache']
        path = self.root / 'data/config.yaml'
        path.write_text('model:\n  default: x\n# note\nplugins:\n' + enabled_block + 'platform_toolsets:\n  webhook:\n    - terminal\n')
        path.chmod(0o664)
        return path, others, keep

    def assert_hikae_kept(self, keep):
        self.assertEqual((keep / 'hikae.db').read_bytes(), b'kept')
        self.assertEqual((keep / 'hikae.db.guard').read_bytes(), b'guard')

    def block_of(self, names):
        return '  enabled:\n' + ''.join(f'    - {n}\n' for n in names)

    def test_hikae_enable(self):
        """D2, D6 and examples 1-2: only the exact value true installs the three files and adds the name."""
        path, others, keep = self.hikae_setup('')
        path.write_text(path.read_text().replace('plugins:\n', 'plugins:\n' + self.block_of(others)))
        out = self.hikae_boot('true')
        self.assertIn('[bootstrap] enabled kohako-hikae', out)
        self.assertEqual(yaml.safe_load(path.read_text())['plugins']['enabled'], ['kohako-hikae'] + others)
        dest = self.root / 'data/plugins/kohako-hikae'
        for name in self.HIKAE_FILES:
            self.assertEqual((dest / name).read_bytes(), (ROOT / 'argoproj/hermes-agent/plugins/kohako-hikae' / name).read_bytes())
        self.assertEqual(sorted(p.name for p in dest.iterdir()), sorted(self.HIKAE_FILES))
        self.assert_hikae_kept(keep)
        # A second start: config unchanged, a locally changed file is overwritten again.
        before = path.read_text()
        (dest / 'core.py').write_text('changed')
        out = self.hikae_boot('true')
        self.assertIn('[bootstrap] kohako-hikae already enabled', out)
        self.assertEqual(path.read_text(), before)
        self.assertEqual((dest / 'core.py').read_bytes(), (ROOT / 'argoproj/hermes-agent/plugins/kohako-hikae/core.py').read_bytes())
        self.assertEqual(path.stat().st_mode & 0o777, 0o664)

    def test_hikae_disable(self):
        """D1, D3, D4, D6 and examples 3-5, 7: anything but true removes the directory and only that list line."""
        for value, line in (('false', '    - kohako-hikae\n'), (None, '    - kohako-hikae  # memo\n'), ('True', '    - kohako-hikae\n'),
                            ('1', '    - kohako-hikae\n'), ('', '    - kohako-hikae\n')):
            with self.subTest(value=value):
                self.tmp.cleanup()
                self.setUp()
                path, others, keep = self.hikae_setup('')
                block = '  enabled:\n    - boxp-notify\n' + line + '    # keep this comment\n    - kohako-g2-context\n' \
                    + ''.join(f'    - {n}\n' for n in others if n not in ('boxp-notify', 'kohako-g2-context')) \
                    + '  entries:\n    kohako-hikae:\n      settings:\n        inject_max_bytes: 2048\n'
                path.write_text(path.read_text().replace('plugins:\n', 'plugins:\n' + block))
                dest = self.root / 'data/plugins/kohako-hikae'
                dest.mkdir()
                (dest / '__init__.py').write_text('old')
                (dest / '__pycache__').mkdir()
                text = path.read_text()
                out = self.hikae_boot(value)
                self.assertIn('[bootstrap] kohako-hikae disabled', out)
                self.assertNotIn('enabled kohako-hikae', out)
                self.assertFalse(dest.exists())
                self.assertEqual(path.read_text(), text.replace(line, ''))
                self.assertEqual(path.stat().st_mode & 0o777, 0o664)
                self.assert_hikae_kept(keep)
                # A second start changes nothing (D6); example 5: the name is already absent.
                before = path.read_text()
                self.hikae_boot(value)
                self.assertEqual(path.read_text(), before)
                self.assertFalse(dest.exists())
                self.assert_hikae_kept(keep)

    def test_hikae_disable_unsupported_shape(self):
        """D5 and example 6: an unexpected list shape is left alone with a warning; the directory is still removed."""
        for body in ('  enabled: [kohako-hikae, boxp-notify, kohako-g2-context, boxp-ai-ops-observer, kohako-vault-image, kohako-g2-realtime, boxp-langfuse-observer, kohako-location, kohako-attachments, kohako-phone-relay, boxp-prompt-cache]\n',
                     '  enabled:\n    - kohako-hikae\n    - kohako-hikae\n    - boxp-notify\n    - kohako-g2-context\n    - boxp-ai-ops-observer\n    - kohako-vault-image\n    - kohako-g2-realtime\n    - boxp-langfuse-observer\n    - kohako-location\n    - kohako-attachments\n    - kohako-phone-relay\n    - boxp-prompt-cache\n',
                     '  enabled:\n      - kohako-hikae\n      - boxp-notify\n      - kohako-g2-context\n      - boxp-ai-ops-observer\n      - kohako-vault-image\n      - kohako-g2-realtime\n      - boxp-langfuse-observer\n      - kohako-location\n      - kohako-attachments\n      - kohako-phone-relay\n      - boxp-prompt-cache\n'):
            with self.subTest(body=body[:30]):
                self.tmp.cleanup()
                self.setUp()
                path, others, keep = self.hikae_setup(body)
                dest = self.root / 'data/plugins/kohako-hikae'
                dest.mkdir()
                (dest / 'core.py').write_text('old')
                text = path.read_text()
                out = self.hikae_boot('false')
                self.assertIn('[bootstrap] WARNING', out)
                self.assertEqual(path.read_text(), text)
                self.assertFalse(dest.exists())
                self.assert_hikae_kept(keep)

    def test_hikae_round_trip(self):
        """D6: enable -> disable -> enable returns the same list, and the kept store is never touched."""
        path, others, keep = self.hikae_setup('')
        path.write_text(path.read_text().replace('plugins:\n', 'plugins:\n' + self.block_of(others)))
        original = path.read_text()
        self.hikae_boot('true')
        enabled = path.read_text()
        self.hikae_boot('false')
        self.assertEqual(path.read_text(), original)
        self.hikae_boot('true')
        self.assertEqual(path.read_text(), enabled)
        self.assertTrue((self.root / 'data/plugins/kohako-hikae/core.py').exists())
        self.assert_hikae_kept(keep)

    # BOXP-981: spec vault Projects/BOXP-981/hermes-boot-index-spec.md. The DDL below is the upstream
    # Hermes v0.23.5 session_admissions table; the three statements are the ones its boot recovery runs.
    ADMISSIONS_DDL = """CREATE TABLE sessions (id TEXT PRIMARY KEY);
CREATE TABLE session_admissions (
    seq INTEGER PRIMARY KEY AUTOINCREMENT, admission_id TEXT NOT NULL UNIQUE, request_id TEXT NOT NULL,
    principal_id TEXT NOT NULL, target_session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE RESTRICT,
    lineage_json TEXT NOT NULL, payload_json TEXT NOT NULL, payload_digest TEXT NOT NULL,
    intent TEXT NOT NULL CHECK (intent IN ('queue','steer','redirect')),
    status TEXT NOT NULL CHECK (status IN ('queued','started','unknown','terminal')),
    outcome TEXT, owner_epoch INTEGER, generation INTEGER,
    UNIQUE (principal_id, target_session_id, request_id),
    CHECK (status != 'started' OR (owner_epoch IS NOT NULL AND generation IS NOT NULL)));
CREATE INDEX session_admissions_pending ON session_admissions(target_session_id, status, seq);"""
    BOOT_QUERIES = [
        ("UPDATE session_admissions SET outcome='interrupted' WHERE status='terminal' AND outcome='steering' AND owner_epoch!=?", (7,)),
        ("UPDATE session_admissions SET status='unknown' WHERE status='started' AND owner_epoch!=?", (7,)),
        ("SELECT * FROM session_admissions WHERE status='unknown' ORDER BY seq", ()),
    ]
    BOOT_INDEX = 'boxp_session_admissions_boot_recovery'

    def boot_index(self):
        return self.run_block('PYBOOTINDEX', "python3 - <<'PYBOOTINDEX'\n")

    def make_state_db(self, ddl):
        import sqlite3
        db = self.root / 'data/state.db'
        conn = sqlite3.connect(db)
        conn.executescript(ddl)
        if 'admission_id' in ddl:
            conn.execute("INSERT INTO sessions VALUES ('s1')")
            for i, (status, outcome) in enumerate([('terminal', 'completed')] * 20 + [('unknown', None), ('queued', None)]):
                conn.execute("INSERT INTO session_admissions(admission_id, request_id, principal_id, target_session_id,"
                             " lineage_json, payload_json, payload_digest, intent, status, outcome, owner_epoch, generation)"
                             " VALUES (?, ?, 'p', 's1', '[]', ?, 'd', 'queue', ?, ?, ?, 1)",
                             (f'a{i}', f'r{i}', 'x' * 30000, status, outcome, i % 3))
        conn.commit()
        self.assertEqual(conn.execute('PRAGMA journal_mode=WAL').fetchone()[0], 'wal')
        conn.close()
        return db

    def plans_and_rows(self, db):
        import sqlite3
        conn = sqlite3.connect(db)
        try:
            plans = [[r[3] for r in conn.execute('EXPLAIN QUERY PLAN ' + sql, args)] for sql, args in self.BOOT_QUERIES]
            rows = conn.execute('SELECT * FROM session_admissions ORDER BY seq').fetchall()
            indexes = sorted(r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='index' AND name NOT LIKE 'sqlite_%'"))
        finally:
            conn.close()
        return plans, rows, indexes

    def test_boot_index_created_once(self):
        """BOXP-981 rules 1, 2: the boot recovery queries move from a full scan to the added index; rows unchanged."""
        db = self.make_state_db(self.ADMISSIONS_DDL)
        before, rows, _ = self.plans_and_rows(db)
        self.assertTrue(all(any(p.startswith('SCAN session_admissions') for p in plan) for plan in before), before)
        out = self.boot_index()
        self.assertIn(f'[bootstrap] created state.db index {self.BOOT_INDEX}', out)
        after, rows_after, indexes = self.plans_and_rows(db)
        for plan in after:
            self.assertTrue(any(f'USING INDEX {self.BOOT_INDEX}' in p for p in plan), plan)
            self.assertFalse(any(p.startswith('SCAN session_admissions') for p in plan), plan)
        self.assertEqual(rows_after, rows)
        self.assertEqual(indexes, sorted([self.BOOT_INDEX, 'session_admissions_pending']))
        # Rule 1: a second boot finds it and changes nothing.
        self.assertIn(f'[bootstrap] state.db index {self.BOOT_INDEX} already present', self.boot_index())
        self.assertEqual(self.plans_and_rows(db), (after, rows, indexes))

    def test_boot_index_skips_without_store(self):
        """BOXP-981 rule 4: a fresh volume has no state.db; nothing is created and the boot goes on."""
        out = self.boot_index()
        self.assertIn('[bootstrap] state.db absent; skip', out)
        self.assertEqual(sorted(p.name for p in (self.root / 'data').iterdir()), [])

    def test_boot_index_warns_on_unknown_shape(self):
        """BOXP-981 rule 4: an upstream table without the table or a column is left alone with a warning."""
        db = self.make_state_db('CREATE TABLE sessions (id TEXT PRIMARY KEY);'
                                ' CREATE TABLE session_admissions (seq INTEGER PRIMARY KEY, status TEXT);')
        out = self.boot_index()
        self.assertIn('[bootstrap] WARNING state.db index not added: session_admissions lacks', out)
        self.assertNotIn(self.BOOT_INDEX, ''.join(r[0] or '' for r in __import__('sqlite3').connect(db).execute('SELECT sql FROM sqlite_master')))
        db.unlink()
        for extra in ('-wal', '-shm'):
            (self.root / f'data/state.db{extra}').unlink(missing_ok=True)
        self.make_state_db('CREATE TABLE sessions (id TEXT PRIMARY KEY);')
        self.assertIn('[bootstrap] WARNING state.db index not added: session_admissions lacks', self.boot_index())

    def test_boot_index_warns_on_unreadable_store(self):
        """BOXP-981 rule 4: a file that is not a database only warns (exit 0, file untouched)."""
        db = self.root / 'data/state.db'
        db.write_bytes(b'not a sqlite database' * 10)
        out = self.boot_index()
        self.assertIn('[bootstrap] WARNING state.db index not added:', out)
        self.assertEqual(db.read_bytes(), b'not a sqlite database' * 10)

    def test_boot_index_needs_no_extra_capability(self):
        """BOXP-981 rule 3: the block runs with the init container's capabilities only.

        bootstrap-config is uid 0 with drop ALL + CHOWN/DAC_OVERRIDE/FOWNER, so os.setgroups/setgid/setuid
        fail (EPERM) and the index would never be built. The block instead opens state.db as root and hands
        any -wal/-shm it leaves to the owner of state.db with os.chown (CAP_CHOWN)."""
        deployment = yaml.safe_load((ROOT / 'argoproj/hermes-agent/deployment.yaml').read_text())
        init = deployment['spec']['template']['spec']['initContainers'][0]
        caps = set(init['securityContext']['capabilities'].get('add', []))
        start = self.script.index("python3 - <<'PYBOOTINDEX'\n")
        block = self.script[start:self.script.index('\nPYBOOTINDEX\n', start)]
        for call, cap in (('os.setuid(', 'SETUID'), ('os.setgid(', 'SETGID'), ('os.setgroups(', 'SETGID')):
            if call in block:
                self.assertIn(cap, caps, f'{call} needs CAP_{cap}')
        self.assertIn('CHOWN', caps)
        self.assertLess(block.index('sqlite3.connect('), block.index('os.chown('))

    def test_boot_index_sidecars_follow_db_owner(self):
        """BOXP-981 rule 3: -wal/-shm left next to state.db get state.db's uid/gid (recorded chown calls)."""
        db = self.make_state_db(self.ADMISSIONS_DDL)
        (self.root / 'data/state.db-wal').write_bytes(b'')
        prefix = "python3 - <<'PYBOOTINDEX'\n"
        start = self.script.index(prefix) + len(prefix)
        code = self.script[start:self.script.index('\nPYBOOTINDEX\n', start)].replace('/opt/data/', str(self.root / 'data') + '/')
        code = ('import os, json\ncalls = []\nos.chown = lambda p, u, g: calls.append([os.path.basename(p), u, g])\n'
                + code + '\nprint("CHOWN" + json.dumps(calls))\n')
        out = subprocess.run(['python3', '-c', code], text=True, capture_output=True, check=True).stdout
        self.assertIn(f'[bootstrap] created state.db index {self.BOOT_INDEX}', out)
        calls = json.loads(out.split('CHOWN', 1)[1])
        st = db.stat()
        self.assertIn(['state.db-wal', st.st_uid, st.st_gid], calls)
        self.assertNotIn('state.db', [c[0] for c in calls])

    # --- BOXP-1099: providers.local-llm. Expected values come from the vault spec
    # Projects/hermes-local-llm-provider/spec.md (examples 1-6), not from the script.
    LOCAL_LLM = {
        'name': 'Local LLM (llama-server)',
        'base_url': 'http://llama-server.local-llm.svc.cluster.local:8080/v1',
        'api_key': 'local-llm',
        'api_mode': 'chat_completions',
        'models': {'qwen4-35b-a3b': {'context_length': 65536}},
    }

    def test_local_llm_provider(self):
        path = self.root / 'data/config.yaml'
        prefix = "python3 - <<'PYLOCALLLM'\n"

        def start(text):
            path.write_text(text)
            path.chmod(0o640)
            return self.run_block('PYLOCALLLM', prefix)

        # Example 1: no providers section -> appended; everything else (incl. the default model) kept.
        original = '# top\nmodel:\n  provider: openai-codex\n  default: gpt-6.2-sol\ndisplay:\n  tool_progress: new\n'
        out = start(original)
        self.assertNotIn('WARNING', out)
        changed = path.read_text()
        self.assertTrue(changed.startswith(original))
        loaded = yaml.safe_load(changed)
        self.assertEqual(loaded['providers'], {'local-llm': self.LOCAL_LLM})
        self.assertEqual({k: v for k, v in loaded.items() if k != 'providers'}, yaml.safe_load(original))
        self.assertEqual(path.stat().st_mode & 0o777, 0o640)
        self.assertFalse((self.root / 'data/config.yaml.tmp').exists())
        # Example 2: a second start changes nothing.
        self.assertNotIn('WARNING', self.run_block('PYLOCALLLM', prefix))
        self.assertEqual(path.read_text(), changed)
        # Example 3: an entry the Owner edited is not overwritten.
        edited = changed.replace('context_length: 65536', 'context_length: 70000')
        self.assertNotEqual(edited, changed)
        self.assertNotIn('WARNING', start(edited))
        self.assertEqual(path.read_text(), edited)
        # Examples 4-5: other providers, unsupported shapes, unreadable YAML -> warn, change nothing.
        for kept in ('model: x\nproviders:\n  other:\n    base_url: http://x/v1\n',
                     'providers: []\n',
                     'providers: 3\n',
                     'providers:\n',
                     'providers: {}\n',
                     'providers:\n  local-llm: {}\nproviders:\n  other: {}\n',
                     'model: [\n'):
            out = start(kept)
            self.assertIn('[bootstrap] WARNING', out, kept)
            self.assertEqual(path.read_text(), kept)
        # Example 6: a file without a trailing newline gains one before the section.
        out = start('model: x')
        self.assertNotIn('WARNING', out)
        text = path.read_text()
        self.assertTrue(text.startswith('model: x\n'))
        self.assertEqual(yaml.safe_load(text), {'model': 'x', 'providers': {'local-llm': self.LOCAL_LLM}})

    def test_hikae_manifest_wiring(self):
        """The switch value, the three mounted files and the generated ConfigMap agree."""
        deployment = yaml.safe_load((ROOT / 'argoproj/hermes-agent/deployment.yaml').read_text())
        spec = deployment['spec']['template']['spec']
        init = spec['initContainers'][0]
        self.assertEqual([e['value'] for e in init['env'] if e['name'] == 'KOHAKO_HIKAE_ENABLED'], ['true'])
        self.assertEqual([m['mountPath'] for m in init['volumeMounts'] if m['name'] == 'kohako-hikae-plugin'], ['/bootstrap-plugins/kohako-hikae'])
        self.assertEqual([v['configMap']['name'] for v in spec['volumes'] if v['name'] == 'kohako-hikae-plugin'], ['hermes-agent-kohako-hikae-plugin'])
        kustomization = yaml.safe_load((ROOT / 'argoproj/hermes-agent/kustomization.yaml').read_text())
        generated = [g['files'] for g in kustomization['configMapGenerator'] if g['name'] == 'hermes-agent-kohako-hikae-plugin']
        self.assertEqual(generated, [[f'plugins/kohako-hikae/{n}' for n in self.HIKAE_FILES]])


    # --- BOXP-1158: official upstream default plugins are enabled (Owner policy 2026-12-09, CD-01).
    # Expected values come from the spec (vault Projects/kohako-home/toolset-check-spec.md rules 9-11
    # and examples), not from the script.
    MOBILE = 'hermes-mobile-app-connector'

    def defaults_boot(self, text, installed=True):
        (self.root / 'bootstrap/default_plugins.json').write_text(self.data['default_plugins.json'])
        if installed:
            (self.root / 'data/plugins' / self.MOBILE).mkdir(parents=True, exist_ok=True)
        path = self.root / 'data/config.yaml'
        path.write_text(text)
        path.chmod(0o664)
        out = self.run_block('PYDEFAULTS', "python3 - <<'PYDEFAULTS'\n")
        return path, out

    def test_default_plugins_accepted(self):
        """Rule 9: the managed table accepts the official mobile connector with its toolset; nothing is disabled."""
        table = json.loads(self.data['default_plugins.json'])
        self.assertEqual(set(table), {'accepted'})
        self.assertEqual(table['accepted'][self.MOBILE]['toolsets'], ['mobile_device'])
        self.assertIn('BOXP-1158', table['accepted'][self.MOBILE]['source'])

    def test_default_plugin_restored_from_disabled(self):
        """Example 1: the PVC as #1806 left it (in disabled, not in enabled, installed) is enabled again."""
        others = ['kohako-g2-context', 'boxp-notify']
        text = ('model:\n  default: x\n# note\nplugins:\n  enabled:\n'
                + ''.join(f'    - {n}\n' for n in others) + f'  disabled:\n    - {self.MOBILE}\n'
                + '_default_plugins_installed:\n  - hermes-mobile-app-connector\n  - weixin\nplatform_toolsets:\n  webhook:\n    - terminal\n')
        path, out = self.defaults_boot(text)
        self.assertIn(f'[bootstrap] enabled default plugin {self.MOBILE}', out)
        cfg = yaml.safe_load(path.read_text())
        self.assertEqual(cfg['plugins'], {'enabled': [self.MOBILE] + others, 'disabled': []})
        # The upstream install record and everything else stay as they were.
        self.assertEqual(cfg['_default_plugins_installed'], [self.MOBILE, 'weixin'])
        self.assertEqual(cfg['platform_toolsets'], {'webhook': ['terminal']})
        self.assertIn('# note\n', path.read_text())
        self.assertEqual(path.stat().st_mode & 0o777, 0o664)
        # Example 3: the next start writes nothing.
        before = path.read_text()
        out = self.run_block('PYDEFAULTS', "python3 - <<'PYDEFAULTS'\n")
        self.assertIn(f'[bootstrap] default plugin {self.MOBILE} already enabled', out)
        self.assertEqual(path.read_text(), before)

    def test_default_plugin_other_disabled_kept(self):
        """Example 2: other disabled names stay; indentless lists as a YAML dumper writes them."""
        path, out = self.defaults_boot(f'plugins:\n  disabled:\n  - something\n  - {self.MOBILE}\n  enabled:\n  - boxp-notify\nother: 1\n')
        self.assertIn(f'[bootstrap] enabled default plugin {self.MOBILE}', out)
        cfg = yaml.safe_load(path.read_text())
        self.assertEqual(cfg, {'plugins': {'disabled': ['something'], 'enabled': [self.MOBILE, 'boxp-notify']}, 'other': 1})

    def test_default_plugin_already_enabled(self):
        text = f'plugins:\n  enabled:\n    - {self.MOBILE}\n    - boxp-notify\n'
        path, out = self.defaults_boot(text)
        self.assertIn(f'[bootstrap] default plugin {self.MOBILE} already enabled', out)
        self.assertEqual(path.read_text(), text)

    def test_default_plugin_not_installed(self):
        """Example 4: no plugin directory: not added to enabled (the upstream installer installs and enables it),
        but a disabled entry is still removed so the installer is not blocked."""
        path, out = self.defaults_boot(f'plugins:\n  enabled:\n    - boxp-notify\n  disabled:\n    - {self.MOBILE}\n', installed=False)
        self.assertIn(f'[bootstrap] default plugin {self.MOBILE} not installed', out)
        self.assertEqual(yaml.safe_load(path.read_text())['plugins'], {'enabled': ['boxp-notify'], 'disabled': []})

    def test_default_plugin_unsupported_shape(self):
        """Rule 11: a shape the line edit cannot prove is left untouched with a WARNING."""
        for text in (f'plugins: {{enabled: [boxp-notify], disabled: [{self.MOBILE}]}}\n',
                     f'plugins:\n  enabled: [boxp-notify]\n  disabled:\n    - {self.MOBILE}\n'):
            path, out = self.defaults_boot(text)
            self.assertIn(f'[bootstrap] WARNING plugins has an unsupported shape; {self.MOBILE} not enabled', out, text)
            self.assertEqual(path.read_text(), text)

    def test_default_plugin_no_plugins_block(self):
        path, out = self.defaults_boot('model: x\n')
        self.assertIn(f'[bootstrap] enabled default plugin {self.MOBILE}', out)
        self.assertEqual(yaml.safe_load(path.read_text()), {'model': 'x', 'plugins': {'enabled': [self.MOBILE]}})


    # --- BOXP-1298: gateway Webapp replaces the old dashboard. Expected values come from the vault
    # spec Projects/hermes-webapp-migration/spec.md (examples 1-5), not from the script.
    WEBAPP = {'enabled': True, 'host': '127.0.0.1', 'port': 9119, 'public_url': 'https://hermes-agent.b0xp.io'}

    def test_webapp_migration(self):
        path = self.root / 'data/config.yaml'
        prefix = "python3 - <<'PYWEBAPP'\n"

        def start(text):
            path.write_text(text)
            path.chmod(0o640)
            return self.run_block('PYWEBAPP', prefix)

        # Example 1: no webapp section -> appended; other keys, lines and comments kept.
        original = '# top\ndashboard:\n  theme: default-large\nplugins:\n  enabled:\n    - boxp-notify\n'
        out = start(original)
        self.assertNotIn('WARNING', out)
        self.assertIn('[bootstrap] added webapp', out)
        changed = path.read_text()
        self.assertTrue(changed.startswith(original))
        loaded = yaml.safe_load(changed)
        self.assertEqual(loaded['webapp'], self.WEBAPP)
        self.assertEqual({k: v for k, v in loaded.items() if k != 'webapp'}, yaml.safe_load(original))
        self.assertEqual(path.stat().st_mode & 0o777, 0o640)
        self.assertFalse((self.root / 'data/config.yaml.tmp').exists())
        # Example 2: the same values -> nothing rewritten.
        out = self.run_block('PYWEBAPP', prefix)
        self.assertNotIn('WARNING', out)
        self.assertIn('webapp already configured', out)
        self.assertEqual(path.read_text(), changed)
        # Examples 3-5: other values, unsupported shapes, unreadable YAML -> warn, change nothing.
        for kept in (changed.replace('enabled: true', 'enabled: false'),
                     'webapp:\n  enabled: true\n  port: 9120\n',
                     'webapp: []\n',
                     'webapp:\n',
                     'webapp:\n  enabled: true\nwebapp:\n  enabled: false\n',
                     'model: [\n'):
            out = start(kept)
            self.assertIn('[bootstrap] WARNING', out, kept)
            self.assertEqual(path.read_text(), kept)
        # A file without a trailing newline gains one before the section.
        out = start('model: x')
        self.assertNotIn('WARNING', out)
        self.assertEqual(yaml.safe_load(path.read_text()), {'model': 'x', 'webapp': self.WEBAPP})

    def test_webapp_manifest_wiring(self):
        """The old dashboard slot is off and the gateway gets the OIDC env from the ExternalSecret."""
        deployment = yaml.safe_load((ROOT / 'argoproj/hermes-agent/deployment.yaml').read_text())
        gateway = [c for c in deployment['spec']['template']['spec']['containers'] if c['name'] == 'hermes-agent'][0]
        self.assertFalse([e['name'] for e in gateway['env'] if e['name'].startswith('HERMES_DASHBOARD')])
        self.assertIn({'secretRef': {'name': 'hermes-agent-webapp-oidc'}}, gateway.get('envFrom', []))
        es = yaml.safe_load((ROOT / 'argoproj/hermes-agent/external-secret-webapp-oidc.yaml').read_text())
        self.assertEqual(es['spec']['target']['name'], 'hermes-agent-webapp-oidc')
        self.assertEqual([d['extract']['key'] for d in es['spec']['dataFrom']], ['hermes-agent-webapp-oidc-credentials'])
        kustomization = yaml.safe_load((ROOT / 'argoproj/hermes-agent/kustomization.yaml').read_text())
        self.assertIn('external-secret-webapp-oidc.yaml', kustomization['resources'])


if __name__ == '__main__':
    unittest.main()
