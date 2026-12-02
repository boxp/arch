#!/usr/bin/env python3
import json
import os
from pathlib import Path
import subprocess
import signal
import time
import tempfile
import unittest

HELPER = Path(__file__).resolve().parents[2] / 'docker/codex-workspace/task-board/delegate.py'
THREAD = '11111111-1111-4111-8111-111111111111'

class Contract(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        (root / 'bin').mkdir()
        (root / 'home/sessions').mkdir(parents=True)
        self.env = dict(os.environ, PATH=str(root / 'bin') + ':' + os.environ['PATH'],
                        CODEX_HOME=str(root / 'home'), TASK_BOARD_DELEGATION_EVIDENCE=str(root / 'evidence.json'))
        self.env.pop('CODEX_TASK_BOARD_MODEL', None)
        self.fake = root / 'bin/codex'
        self.fake.write_text('''#!/usr/bin/env python3
import json, os, pathlib, sys
assert not os.environ.get("OPENAI_API_KEY")
assert not os.environ.get("TASK_BOARD_DELEGATION_EVIDENCE")
assert not os.environ.get("TASK_BOARD_DELEGATION_ADD_DIRS")
assert not os.environ.get("TASK_BOARD_DELEGATION_CODEX_PLUGINS")
if os.environ.get("TEST_ARGUMENTS_FILE"):
    pathlib.Path(os.environ["TEST_ARGUMENTS_FILE"]).write_text(json.dumps(sys.argv))
if os.environ.get("TEST_PROMPT_FILE"):
    pathlib.Path(os.environ["TEST_PROMPT_FILE"]).write_text(sys.stdin.read())
model = sys.argv[sys.argv.index("--model") + 1]
id = "11111111-1111-4111-8111-111111111111"
path = pathlib.Path(os.environ["CODEX_HOME"]) / "sessions" / ("rollout-" + id + ".jsonl")
path.write_text(json.dumps({"type":"session_meta", "payload":{"id":id}})+"\\n"+json.dumps({"type":"turn_context", "payload":{"model":os.environ.get("ACTUAL_MODEL", model)}})+"\\n"+json.dumps({"type":"event_msg", "payload":{"type":"task_complete"}})+"\\n")
print(json.dumps({"type":"thread.started", "thread_id":id}))
if os.environ.get("COMPLETE", "yes") == "yes": print(json.dumps({"type":"turn.completed"}))
sys.exit(int(os.environ.get("CHILD_EXIT", "0")))
''')
        self.fake.chmod(0o755)
        self.env['OPENAI_API_KEY'] = 'secret'

    def tearDown(self): self.tmp.cleanup()
    def call(self, *args):
        return subprocess.run(['python3', str(HELPER), *args], input='work', text=True, env=self.env, capture_output=True).returncode
    def test_success_and_model_override(self):
        self.env['CODEX_TASK_BOARD_MODEL'] = 'custom-model'
        self.assertEqual(self.call('run'), 0)
        self.assertEqual(self.call('verify'), 0)
        self.env['CODEX_TASK_BOARD_MODEL'] = 'another-model'
        self.assertNotEqual(self.call('verify'), 0)
    def test_sol_route_delegation_verifies_without_override(self):
        # BOXP-881: an agent may pick the Sol route (gpt-6.2-sol) for one delegated
        # subtask; the runner verifies it without CODEX_TASK_BOARD_MODEL set.
        self.env['CODEX_TASK_BOARD_MODEL'] = 'gpt-6.2-sol'
        self.assertEqual(self.call('run'), 0)
        del self.env['CODEX_TASK_BOARD_MODEL']
        self.assertEqual(self.call('verify'), 0)
    def test_old_sol_or_mismatched_session_is_rejected(self):
        self.env['CODEX_TASK_BOARD_MODEL'] = 'gpt-6.1-sol'
        self.assertEqual(self.call('run'), 0)
        del self.env['CODEX_TASK_BOARD_MODEL']
        self.assertNotEqual(self.call('verify'), 0)
    def test_sol_evidence_with_other_session_model_is_rejected(self):
        self.env.update(CODEX_TASK_BOARD_MODEL='gpt-6.2-sol', ACTUAL_MODEL='gpt-6.1-terra')
        self.assertNotEqual(self.call('run'), 0)
        del self.env['CODEX_TASK_BOARD_MODEL']
        self.assertNotEqual(self.call('verify'), 0)
    def test_sandbox_add_dirs(self):
        args_file = Path(self.tmp.name) / 'args.json'
        self.env.update(CODEX_TASK_BOARD_BYPASS_APPROVALS='false',
                        TASK_BOARD_DELEGATION_ADD_DIRS=json.dumps(['/vault with spaces', '/git/common']),
                        TEST_ARGUMENTS_FILE=str(args_file))
        self.assertEqual(self.call('run'), 0)
        args = json.loads(args_file.read_text())
        self.assertEqual([args[i + 1] for i, arg in enumerate(args) if arg == '--add-dir'],
                         ['/vault with spaces', '/git/common'])
        self.assertIn('workspace-write', args)
        self.assertNotIn('--dangerously-bypass-approvals-and-sandbox', args)

    def plugin_call(self, value):
        args_file = Path(self.tmp.name) / 'args.json'
        prompt_file = Path(self.tmp.name) / 'prompt.txt'
        self.env.update(TEST_ARGUMENTS_FILE=str(args_file), TEST_PROMPT_FILE=str(prompt_file))
        if value is not None:
            self.env['TASK_BOARD_DELEGATION_CODEX_PLUGINS'] = value
        self.assertEqual(self.call('run'), 0)
        evidence = json.loads(Path(self.env['TASK_BOARD_DELEGATION_EVIDENCE']).read_text())
        return json.loads(args_file.read_text()), prompt_file.read_text(), evidence
    def test_codex_plugins_only_allow_listed_ids(self):
        # BOXP-908 spec rule 9: only pstack@codex-task-board is enabled; others are ignored.
        args, prompt, evidence = self.plugin_call('pstack@codex-task-board,evil@x, pstack@cursor-plugins')
        enabled = [args[i + 1] for i, arg in enumerate(args) if arg == '-c' and args[i + 1].startswith('plugins.')]
        self.assertEqual(enabled, ['plugins.pstack@codex-task-board.enabled=true'])
        self.assertEqual(args[-1], '-')
        self.assertIn('pstack', prompt)
        self.assertIn('TASK_BOARD', prompt)
        self.assertIn('setup-pstack', prompt)
        self.assertNotIn('evil', prompt)
        self.assertEqual(evidence['plugins'], ['pstack@codex-task-board'])
        self.assertEqual(self.call('verify'), 0)
    def test_no_codex_plugins_keeps_previous_behaviour(self):
        args, prompt, evidence = self.plugin_call(None)
        self.assertFalse(any(a.startswith('plugins.') for a in args))
        self.assertNotIn('pstack', prompt)
        self.assertEqual(evidence['plugins'], [])
    def test_unknown_codex_plugins_only_are_ignored(self):
        args, prompt, evidence = self.plugin_call('evil@x')
        self.assertFalse(any(a.startswith('plugins.') for a in args))
        self.assertNotIn('pstack', prompt)
        self.assertEqual(evidence['plugins'], [])

    def test_failure_modes(self):
        self.assertNotEqual(self.call('verify'), 0)
        for key, value in [('CHILD_EXIT', '1'), ('COMPLETE', 'no'), ('ACTUAL_MODEL', 'wrong')]:
            self.env[key] = value
            self.assertNotEqual(self.call('run'), 0)
            self.assertNotEqual(self.call('verify'), 0)
            self.assertNotEqual(self.call('exempt', 'small-task'), 0)
            self.assertNotEqual(self.call('run'), 0)
            del self.env[key]
            Path(self.env['TASK_BOARD_DELEGATION_EVIDENCE']).unlink()
        self.fake.write_text('#!/bin/sh\nexit 127\n')
        self.assertNotEqual(self.call('run'), 0)
        self.assertNotEqual(self.call('verify'), 0)
    def process_fixture(self):
        self.pid_file = Path(self.tmp.name) / 'pids'
        self.env['TEST_PID_FILE'] = str(self.pid_file)
        self.fake.write_text("""#!/usr/bin/env python3
import os, pathlib, subprocess, sys, time
child = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(60)'])
pathlib.Path(os.environ['TEST_PID_FILE']).write_text(str(os.getpid()) + ' ' + str(child.pid))
time.sleep(60)
""")

    def wait_for_pids(self):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            if self.pid_file.exists():
                return [int(x) for x in self.pid_file.read_text().split()]
            time.sleep(0.02)
        self.fail('child and grandchild did not start')

    def assert_processes_stopped(self, pids):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            running = []
            for pid in pids:
                try:
                    status = Path(f'/proc/{pid}/status').read_text()
                    if not any(line.startswith('State:') and 'Z' in line.split()[1] for line in status.splitlines()):
                        running.append(pid)
                except (FileNotFoundError, ProcessLookupError):
                    # /proc/<pid> が open 後 read 前に消えると ESRCH (ProcessLookupError) になる。
                    # どちらもプロセスが既に停止したことを意味する。
                    pass
            if not running:
                return
            time.sleep(0.02)
        self.fail(f'processes still running: {running}')

    def test_timeout_stops_child_and_grandchild(self):
        self.process_fixture()
        harness = ('import importlib.util, sys; '
                   'spec = importlib.util.spec_from_file_location("delegate", sys.argv[1]); '
                   'm = importlib.util.module_from_spec(spec); spec.loader.exec_module(m); '
                   'm.DELEGATION_TIMEOUT_SECONDS = 1; sys.argv = [sys.argv[1], "run"]; sys.exit(m.main())')
        proc = subprocess.Popen(['python3', '-c', harness, str(HELPER)], stdin=subprocess.PIPE,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=self.env)
        try:
            proc.stdin.write('work')
            proc.stdin.close()
            pids = self.wait_for_pids()
            self.assertNotEqual(proc.wait(timeout=5), 0)
            self.assert_processes_stopped(pids)
            self.assertEqual(json.loads(Path(self.env['TASK_BOARD_DELEGATION_EVIDENCE']).read_text())['kind'], 'failed')
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait()
            proc.stdout.close()
            proc.stderr.close()

    def test_runner_group_shutdown_stops_child_and_grandchild(self):
        self.process_fixture()
        proc = subprocess.Popen(['python3', str(HELPER), 'run'], stdin=subprocess.PIPE,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                                env=self.env, start_new_session=True)
        try:
            proc.stdin.write('work')
            proc.stdin.close()
            pids = self.wait_for_pids()
            os.killpg(proc.pid, signal.SIGTERM)
            self.assertNotEqual(proc.wait(timeout=5), 0)
            self.assert_processes_stopped(pids)
        finally:
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            proc.wait()
            proc.stdout.close()
            proc.stderr.close()

    def test_exemption(self):
        self.assertNotEqual(self.call('exempt', 'unavailable'), 0)
        self.assertEqual(self.call('exempt', 'small-task'), 0)
        self.assertEqual(self.call('verify'), 0)

if __name__ == '__main__': unittest.main()
