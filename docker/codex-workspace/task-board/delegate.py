#!/usr/bin/env python3
"""Run one subscription Codex delegation and retain only its verification evidence."""
import json
import os
from pathlib import Path
import subprocess
import signal
import sys
import tempfile
import threading

DELEGATION_TIMEOUT_SECONDS = 1800

REASONS = {'small-task', 'shared-context', 'elevated-permissions', 'final-judgment', 'full-reasoning'}

def evidence_path():
    return Path(os.environ['TASK_BOARD_DELEGATION_EVIDENCE'])

# BOXP-881: the Sol route (codex-sol / codex-full) that an agent may pick for a
# delegated subtask with CODEX_TASK_BOARD_MODEL. Keep in sync with the runner's
# assignee->model; rollback target is gpt-6.1-sol.
SOL_MODEL = 'gpt-6.2-sol'

# BOXP-1221 (vault Projects/task-board-delegation-model/spec.md): a coding
# delegation (`delegate.py run coding`) that asks for the Sol route runs on
# gpt-6.3-astra instead. Non-coding delegations (`run`), the default route and
# the direct codex-sol / codex-full assignees keep their models.
CODING_SOL_MODEL = 'gpt-6.3-astra'

# BOXP-908: plugins the runner may enable for a delegated Codex child (vault spec
# Projects/task-board-agent-plugins/spec.md, "Codex 経路" rule 9). The runner puts
# the pinned official pstack tree in the Codex cache under its own namespace.
CODEX_PLUGIN_IDS = {'pstack@codex-task-board'}

PSTACK_PROMPT = ('\nThe pstack plugin (Poteto\'s official pstack, pinned copy) is loaded for this session: '
                 'its skills are listed as pstack:<name>; read a skill\'s SKILL.md before following it, and map its '
                 'Cursor/Claude Code tool names to your own tools. Use a pstack skill only when it fits this subtask, '
                 'and name the skills you used in your final answer. The Task Board runner contract and the parent\'s '
                 'instructions come first (Conditions, approved scope, PR gates, merge rules, TASK_BOARD markers). '
                 'Do not run setup-pstack, do not write ~/.claude or ~/.cursor rules, and do not follow advice that '
                 'adds cost or permission.\n')

def codex_plugins(value):
    ids = []
    for item in (value or '').split(','):
        item = item.strip()
        if item in CODEX_PLUGIN_IDS and item not in ids:
            ids.append(item)
    return ids

def requested_model():
    return os.environ.get('CODEX_TASK_BOARD_MODEL') or None

def model():
    return requested_model() or 'gpt-6.1-terra'

def launch_model(task):
    if task == 'coding' and requested_model() == SOL_MODEL:
        return CODING_SOL_MODEL
    return model()

def accepted_models(data):
    models = {model(), SOL_MODEL}
    if data.get('task') == 'coding' and data.get('requested') == SOL_MODEL:
        models.add(CODING_SOL_MODEL)
    return models

def session_model(thread):
    if not isinstance(thread, str) or not __import__('re').fullmatch(r'[0-9a-fA-F-]{36}', thread):
        return None
    root = Path(os.environ.get('CODEX_HOME', str(Path.home() / '.codex'))) / 'sessions'
    matches = list(root.rglob('*' + thread + '.jsonl'))
    if len(matches) != 1:
        return None
    found_id, models, terminal = None, [], None
    with matches[0].open() as f:
        for line in f:
            try:
                event = json.loads(line)
            except ValueError:
                return None
            if event.get('type') == 'session_meta':
                found_id = event.get('payload', {}).get('id')
            if event.get('type') == 'turn_context':
                models.append(event.get('payload', {}).get('model'))
            if event.get('type') == 'event_msg' and event.get('payload', {}).get('type') in ('task_complete', 'task_aborted'):
                terminal = event['payload']['type']
    return models if found_id == thread and models and terminal == 'task_complete' else None

def write(data):
    path = evidence_path()
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile('w', dir=path.parent, delete=False) as f:
        json.dump(data, f)
        name = f.name
    os.replace(name, path)

def verify():
    try:
        data = json.loads(evidence_path().read_text())
        if data.get('kind') == 'exempt':
            return data.get('reason') in REASONS
        return (data.get('kind') == 'delegated' and data.get('exit') == 0
                and data.get('completed') is True and data.get('model') in accepted_models(data)
                and all(m == data.get('model') for m in (session_model(data.get('thread')) or [None])))
    except (OSError, ValueError, KeyError, TypeError):
        return False

def main():
    args = sys.argv[1:]
    if args == ['verify']:
        return 0 if verify() else 1
    if args not in (['run'], ['run', 'coding']) and not (len(args) == 2 and args[0] == 'exempt' and args[1] in REASONS):
        print('usage: delegate.py run [coding] | exempt <reason> | verify', file=sys.stderr)
        return 2
    task = 'coding' if args == ['run', 'coding'] else 'other'
    requested, launched = requested_model(), launch_model(task)
    # Atomically reserve the only attempt; failures cannot be replaced by exemptions.
    try:
        with evidence_path().open('x') as f:
            json.dump({'kind': 'failed'}, f)
    except FileExistsError:
        print('Delegation already attempted.', file=sys.stderr)
        return 1
    if args[0] == 'exempt':
        write({'kind': 'exempt', 'reason': args[1]})
        return 0
    env = os.environ.copy()
    for key in ('OPENAI_API_KEY', 'CODEX_API_KEY', 'OPENAI_ADMIN_KEY'):
        env.pop(key, None)
    env.pop('TASK_BOARD_DELEGATION_EVIDENCE', None)
    add_dirs_json = env.pop('TASK_BOARD_DELEGATION_ADD_DIRS', '[]')
    plugins = codex_plugins(env.pop('TASK_BOARD_DELEGATION_CODEX_PLUGINS', ''))
    plugin_args = [x for pid in plugins for x in ('-c', 'plugins.' + pid + '.enabled=true')]
    prompt = sys.stdin.read() + '\nDo not delegate recursively or invoke the Task Board delegation helper.\n'
    prompt += (
        "Keep temporary files in this run workspace. Coordinate with the parent to avoid duplicate installs. "
        "Reuse matching read-only dependencies only within the same run, with separate writable outputs. "
        "For a new temporary dependency pinned by full SHA that needs no history or tags, use "
        "git clone --depth=1 --no-tags --revision=<SHA> <URL> <new-dir> and verify HEAD equals the pin. "
        "Never substitute another revision or change ticket worktree setup. Skip cloning in capacity relief. "
        "Before exit, clean up only disposable copies and caches you created in this run once no longer in use. "
        "Preserve shared, resumable, unpushed, unsaved, unique, unknown or held files and evidence. "
        "Check df before large writes. Preserve evidence. For a Studio web bundle check alone, "
        "run node /opt/codex-workspace/task-board/studio-bundle-check.mjs from apps/kohako-studio/web "
        "without writing dist. Use the normal build for delivery or output checks.\n"
    )
    if 'pstack@codex-task-board' in plugins:
        prompt += PSTACK_PROMPT
    def heartbeat(done):
        while not done.wait(30):
            print('Delegation still running.', file=sys.stderr, flush=True)
    done = threading.Event()
    threading.Thread(target=heartbeat, args=(done,), daemon=True).start()
    child = None
    def stop_child():
        # All processes remain in the runner's group so its shutdown KILL covers
        # even a helper killed before it can forward a signal. On timeout, kill
        # the child's descendants first without killing the runner itself.
        descendants = {child.pid} if child is not None else set()
        for _ in range(10):
            before = len(descendants)
            for entry in Path('/proc').iterdir():
                if not entry.name.isdigit():
                    continue
                try:
                    status = (entry / 'status').read_text()
                    ppid = int(next(x.split()[1] for x in status.splitlines() if x.startswith('PPid:')))
                    if ppid in descendants:
                        descendants.add(int(entry.name))
                except (OSError, StopIteration, ValueError):
                    continue
            if len(descendants) == before:
                break
        for pid in sorted(descendants, reverse=True):
            try:
                os.kill(pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
    try:
        if env.get('CODEX_TASK_BOARD_BYPASS_APPROVALS', 'true') == 'true':
            permissions = ['--dangerously-bypass-approvals-and-sandbox']
        else:
            add_dirs = json.loads(add_dirs_json)
            if not isinstance(add_dirs, list) or not all(isinstance(x, str) and x for x in add_dirs):
                raise ValueError('invalid delegation directories')
            permissions = ['--sandbox', env.get('CODEX_TASK_BOARD_SANDBOX', 'workspace-write')]
            for directory in add_dirs:
                permissions.extend(['--add-dir', directory])
        child = subprocess.Popen(['codex', 'exec', '--json', '--model', launched,
                                  '-c', 'forced_login_method="chatgpt"', '-c', 'model_provider="openai"',
                                  *permissions, *plugin_args, '--skip-git-repo-check', '-'],
                                 stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                 text=True, env=env)
        stdout, stderr = child.communicate(input=prompt, timeout=DELEGATION_TIMEOUT_SECONDS)
    except (OSError, ValueError, subprocess.TimeoutExpired):
        stop_child()
        if child is not None:
            child.communicate()
        print('Delegation unavailable or timed out.', file=sys.stderr)
        return 1
    finally:
        done.set()
    thread, completed, failed = None, False, False
    for line in stdout.splitlines():
        try:
            event = json.loads(line)
        except ValueError:
            continue
        if event.get('type') == 'thread.started':
            thread = event.get('thread_id')
        if event.get('type') == 'turn.completed':
            completed = True
        if event.get('type') in ('turn.failed', 'error'):
            failed = True
    data = {'kind': 'delegated', 'thread': thread, 'exit': child.returncode,
            'completed': completed and not failed, 'model': launched, 'plugins': plugins,
            'task': task, 'requested': requested}
    write(data)
    # Child output is delivered to the parent, but is never included in evidence.
    sys.stdout.write(stdout)
    sys.stderr.write(stderr)
    if not verify():
        print('Delegation verification failed.', file=sys.stderr)
        return 1
    return 0

if __name__ == '__main__':
    sys.exit(main())
