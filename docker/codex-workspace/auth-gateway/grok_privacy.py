#!/usr/bin/env python3
"""Read or explicitly change the setting using Grok's official privacy dialog."""
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time

TITLE = 'Settings › Coding data, retention, and training'
HELP = '↑/↓ nav  |  Enter select  |  double-click select  |  Esc cancel'
SUGGESTION = '❯ /privacy Open coding data, retention, and training settings'
ANSI = re.compile(r'\x1b\[[0-9;]*m')
DEADLINE = time.monotonic() + 32


def plain(screen):
    return ANSI.sub('', screen)


def wait_for(client, predicate):
    while time.monotonic() < DEADLINE:
        screen = client.capture()
        if predicate(screen):
            return screen
        time.sleep(0.15)
    raise RuntimeError('timeout')


def dialog(screen):
    rows = [cell.strip() for line in plain(screen).splitlines() for cell in line.split('│')]
    if plain(screen).count('┌─ ' + TITLE + ' ─') != 1 or rows.count(HELP) != 1:
        return None
    ins = [row for row in rows if row in ('○  Opt in', '●  Opt in')]
    outs = [row for row in rows if row in ('○  Opt out', '●  Opt out')]
    if len(ins) != 1 or len(outs) != 1:
        return None
    if ins[0].startswith('●') and outs[0].startswith('○'):
        return 'in'
    if ins[0].startswith('○') and outs[0].startswith('●'):
        return 'out'
    return None


def highlighted(screen, target):
    # The pinned CLI uses a dark grey background and bold text on the
    # focused row. The filled circle still identifies the saved setting.
    focus = re.compile(r'\x1b\[48;(?:2;54;54;54|5;237)m([○●])\x1b\[1m(?:\x1b\[38;[0-9;]+m)?  Opt (in|out)\x1b\[0m')
    return focus.findall(screen) == [('○', target)]


def interact(client, action):
    if action not in ('read', 'opt-in', 'opt-out'):
        raise ValueError('invalid action')
    wait_for(client, lambda s: re.search(r'Grok Build +1\.0\.116 +│', plain(s))
             and re.search(r'(?m)^ *│ ❯ +│ *$', plain(s)))
    client.send('-l', '/privacy')
    wait_for(client, lambda s: SUGGESTION in map(str.strip, plain(s).splitlines())
             and re.search(r'(?m)^ *│ ❯ /privacy +│ *$', plain(s)))
    client.send('Enter')
    screen = wait_for(client, lambda s: dialog(s) is not None)
    current = dialog(screen)
    target = {'opt-in': 'in', 'opt-out': 'out'}.get(action)
    if action == 'read' or current == target:
        return current
    client.send('Up' if target == 'in' else 'Down')
    wait_for(client, lambda s: dialog(s) == current and highlighted(s, target))
    client.send('Enter')
    wait_for(client, lambda s: TITLE not in plain(s))
    time.sleep(1)  # Let the CLI finish saving before opening a fresh session.
    return 'changed'


class Tmux:
    def __init__(self):
        self.directory = tempfile.mkdtemp(prefix='.privacy-', dir='.')
        self.cwd = os.path.abspath(self.directory)
        try:
            self.call('-f', '/dev/null', 'new-session', '-d', '-s', 'privacy', '-x', '120', '-y', '40', '-c', os.getcwd(), '/usr/bin/grok', '--no-memory')
        except BaseException:
            self.close()
            raise

    def call(self, *args):
        remaining = DEADLINE - time.monotonic()
        if remaining <= 0:
            raise RuntimeError('timeout')
        return subprocess.run(['/usr/bin/tmux', '-S', './sock', *args], cwd=self.cwd,
                              stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, timeout=remaining, check=True).stdout.decode('utf-8', 'strict')

    def capture(self):
        return self.call('capture-pane', '-p', '-e', '-t', 'privacy:0.0')

    def send(self, *keys):
        self.call('send-keys', '-t', 'privacy:0.0', *keys)

    def close(self):
        try:
            subprocess.run(['/usr/bin/tmux', '-S', './sock', 'kill-server'], cwd=self.cwd,
                           stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, timeout=1, check=False)
        except (OSError, subprocess.SubprocessError):
            pass
        shutil.rmtree(self.directory, ignore_errors=True)


def execute(action, factory=Tmux):
    client = factory()
    try:
        result = interact(client, action)
    finally:
        if hasattr(client, 'close'):
            client.close()
    if result != 'changed':
        return result
    client = factory()
    try:
        result = interact(client, 'read')
    finally:
        if hasattr(client, 'close'):
            client.close()
    if result != {'opt-in': 'in', 'opt-out': 'out'}.get(action):
        raise RuntimeError('unverified')
    return result


def main():
    if len(sys.argv) != 2 or sys.argv[1] not in ('read', 'opt-in', 'opt-out'):
        return 1
    try:
        result = execute(sys.argv[1])
        if result not in ('in', 'out'):
            return 1
        print(result)
        return 0
    except Exception:
        return 1


if __name__ == '__main__':
    sys.exit(main())
