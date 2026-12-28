import importlib.util
from pathlib import Path
import unittest
import subprocess
import sys

SCRIPT = Path(__file__).resolve().parents[2] / 'docker/codex-workspace/auth-gateway/grok_privacy.py'
spec = importlib.util.spec_from_file_location('grok_privacy', SCRIPT)
privacy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(privacy)

WELCOME = '│  ⠀⣀  Grok Build  1.0.116     │\n│ ❯       │'
COMMAND = '    ❯ /privacy Open coding data, retention, and training settings\n  │ ❯ /privacy    │'
OUT = ('┌─ Settings › Coding data, retention, and training ─── [✗] ─┐\n'
       '│  ○  Opt in   │\n│  ●  Opt out    │\n'
       '│ ❯   │  ↑/↓ nav  |  Enter select  |  double-click select  |  Esc cancel  │   │')
IN = OUT.replace('○  Opt in', '●  Opt in').replace('●  Opt out', '○  Opt out')
HIGHLIGHT_OUT = IN.replace('○  Opt out', '\x1b[48;2;54;54;54m○\x1b[1m\x1b[38;2;225;225;225m  Opt out\x1b[0m')
HIGHLIGHT_IN = OUT.replace('○  Opt in', '\x1b[48;2;54;54;54m○\x1b[1m\x1b[38;2;225;225;225m  Opt in\x1b[0m')


class Fake:
    def __init__(self, screens):
        self.screens = iter(screens)
        self.keys = []

    def capture(self):
        return next(self.screens)

    def send(self, *keys):
        self.keys.append(keys)


class PrivacyTests(unittest.TestCase):
    def test_read_out_does_not_select(self):
        client = Fake([WELCOME, COMMAND, OUT])
        self.assertEqual(privacy.interact(client, 'read'), 'out')
        self.assertEqual(client.keys, [('-l', '/privacy'), ('Enter',)])

    def test_read_in(self):
        self.assertEqual(privacy.interact(Fake([WELCOME, COMMAND, IN]), 'read'), 'in')

    def test_existing_in_does_not_select(self):
        client = Fake([WELCOME, COMMAND, IN])
        self.assertEqual(privacy.interact(client, 'opt-in'), 'in')
        self.assertEqual(client.keys, [('-l', '/privacy'), ('Enter',)])

    def test_opt_in_requires_highlight_then_select(self):
        client = Fake([WELCOME, COMMAND, OUT, HIGHLIGHT_IN, WELCOME])
        self.assertEqual(privacy.interact(client, 'opt-in'), 'changed')
        self.assertEqual(client.keys, [('-l', '/privacy'), ('Enter',), ('Up',), ('Enter',)])

    def test_existing_out_does_not_select(self):
        client = Fake([WELCOME, COMMAND, OUT])
        self.assertEqual(privacy.interact(client, 'opt-out'), 'out')
        self.assertEqual(client.keys, [('-l', '/privacy'), ('Enter',)])

    def test_opt_out_requires_highlight_then_select(self):
        client = Fake([WELCOME, COMMAND, IN, HIGHLIGHT_OUT, WELCOME])
        self.assertEqual(privacy.interact(client, 'opt-out'), 'changed')
        self.assertEqual(client.keys, [('-l', '/privacy'), ('Enter',), ('Down',), ('Enter',)])

    def test_opt_out_ambiguous_dialog_never_navigates(self):
        client = Fake([WELCOME, COMMAND, IN.replace('●  Opt in', '○  Opt in')])
        with self.assertRaises(Exception):
            privacy.interact(client, 'opt-out')
        self.assertNotIn(('Down',), client.keys)

    def test_opt_out_wrong_focus_never_selects(self):
        client = Fake([WELCOME, COMMAND, IN, IN])
        with self.assertRaises(Exception):
            privacy.interact(client, 'opt-out')
        self.assertEqual(client.keys[-1], ('Down',))

    def test_opt_out_rechecks_in_fresh_session(self):
        clients = iter([Fake([WELCOME, COMMAND, IN, HIGHLIGHT_OUT, WELCOME]), Fake([WELCOME, COMMAND, OUT])])
        self.assertEqual(privacy.execute('opt-out', lambda: next(clients)), 'out')

    def test_opt_out_recheck_mismatch_fails_without_retry(self):
        first = Fake([WELCOME, COMMAND, IN, HIGHLIGHT_OUT, WELCOME])
        second = Fake([WELCOME, COMMAND, IN])
        clients = iter([first, second])
        with self.assertRaises(Exception):
            privacy.execute('opt-out', lambda: next(clients))
        self.assertEqual(second.keys, [('-l', '/privacy'), ('Enter',)])

    def test_unknown_dialog_fails_without_navigation(self):
        client = Fake([WELCOME, COMMAND, OUT.replace('●  Opt out', '○  Opt out')])
        with self.assertRaises(Exception):
            privacy.interact(client, 'opt-in')
        self.assertNotIn(('Up',), client.keys)

    def test_unhighlighted_target_never_selected(self):
        client = Fake([WELCOME, COMMAND, OUT, OUT])
        with self.assertRaises(Exception):
            privacy.interact(client, 'opt-in')
        self.assertEqual(client.keys[-1], ('Up',))

    def test_malformed_suggestion_never_entered(self):
        client = Fake([WELCOME, COMMAND.replace('Open coding data', 'Other coding data')])
        with self.assertRaises(Exception):
            privacy.interact(client, 'read')
        self.assertEqual(client.keys, [('-l', '/privacy')])

    def test_shared_background_is_not_a_highlight(self):
        screen = OUT.replace('○  Opt in', '\x1b[44m○  Opt in\x1b[0m').replace('●  Opt out', '\x1b[44m●  Opt out\x1b[0m')
        self.assertFalse(privacy.highlighted(screen, 'in'))

    def test_foreground_color_is_not_a_highlight(self):
        screen = OUT.replace('○  Opt in', '\x1b[38;5;7m○  Opt in\x1b[0m')
        self.assertFalse(privacy.highlighted(screen, 'in'))

    def test_invalid_command_is_silent(self):
        result = subprocess.run([sys.executable, '-I', str(SCRIPT), 'bad'], capture_output=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, b'')
        self.assertEqual(result.stderr, b'')

    def test_recheck_after_change_uses_fresh_client(self):
        clients = iter([Fake([WELCOME, COMMAND, OUT, HIGHLIGHT_IN, WELCOME]), Fake([WELCOME, COMMAND, IN])])
        self.assertEqual(privacy.execute('opt-in', lambda: next(clients)), 'in')

    def test_failed_recheck_does_not_report_success(self):
        clients = iter([Fake([WELCOME, COMMAND, OUT, HIGHLIGHT_IN, WELCOME]), Fake([WELCOME, COMMAND, OUT])])
        with self.assertRaises(Exception):
            privacy.execute('opt-in', lambda: next(clients))


if __name__ == '__main__':
    unittest.main()
