#!/usr/bin/env python3
"""Reversibly split or join a stage-0 task board runner."""
import argparse
from pathlib import Path

# File names reflect the existing order, not new module boundaries.
SECTIONS = [
    ("01-board-lock", None),
    ("02-recovery-workspace", b"(defn close-interrupted-lock!"),
    ("03-quota-review", b"(defn provider-quota-status"),
    ("04-agents", b"(def review-designation-marker-re"),
    ("05-coder-continuation", b"(defn localllm-coder-sandbox-args"),
    ("06-findings-wait", b";; Records whose Notes write and pending-file write both failed."),
    ("07-handoff", b"(defn committed-chain-length"),
    ("08-process-card", b"(defn process-card-inner!"),
    ("09-worktrees", b"(defn ticket-assignee"),
    ("10-prune-loop", b"(defn prune-ghq-worktrees!"),
    ("11-self-tests", b"(defn run-tests*!"),
    ("12-shutdown-home", b"(defn drain-in-flight!"),
]
HEADER_END = b'(def runner-entry-file *file*)\n'
CLI = b'\n;; Only dispatch when executed as a script (`bb task_board_runner.bb ...`), so that\n'
LOAD_START = b';; BOXP-1246: load definitions in their original order in the current namespace.\n'
LOAD_END = b';; BOXP-1246: end of ordered runner parts.\n'
NAMES = [name + '.bb' for name, _ in SECTIONS]

def unique(data, marker):
    if data.count(marker) != 1:
        raise ValueError(f'expected exactly one marker: {marker!r}')
    return data.index(marker)

def loader():
    lines = [f'                "{name}"' for name in NAMES]
    names = "\n".join(lines)
    return (LOAD_START + f"""(let [dir (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "runner")]
  (doseq [part [
{names}
  ]]
    (load-file (str (fs/path dir part)))))
""".encode() + LOAD_END)


def split(path):
    data = path.read_bytes()
    h = unique(data, HEADER_END) + len(HEADER_END)
    c = unique(data, CLI)
    body = data[h:c]
    offsets = [0] + [unique(body, b'\n\n' + m) + 1 for _, m in SECTIONS[1:]] + [len(body)]
    if offsets != sorted(offsets) or len(set(offsets)) != len(offsets):
        raise ValueError('markers out of order')
    parts = [body[a:b] for a, b in zip(offsets, offsets[1:])]
    if any(p.count(b'\n') > 4300 for p in parts):
        raise ValueError('part exceeds 4300 lines; adjust markers after review')
    directory = path.parent / 'runner'
    if directory.exists():
        raise ValueError(f'{directory} already exists')
    directory.mkdir()
    for name, part in zip(NAMES, parts):
        (directory / name).write_bytes(part)
    path.write_bytes(data[:h] + b'\n' + loader() + data[c:])

def join(path, output):
    data = path.read_bytes()
    h = unique(data, HEADER_END) + len(HEADER_END)
    start = unique(data, LOAD_START)
    end = unique(data, LOAD_END) + len(LOAD_END)
    if data[start:end] != loader() or data[h:start] != b'\n' or data[end:end+1] != b'\n':
        raise ValueError('unexpected loader framing')
    body = b''.join((path.parent / 'runner' / n).read_bytes() for n in NAMES)
    with output.open("xb") as out:
        out.write(data[:h] + body + data[end:])

parser = argparse.ArgumentParser()
parser.add_argument('action', choices=['split', 'join'])
parser.add_argument('runner', type=Path)
parser.add_argument('output', type=Path, nargs='?')
a = parser.parse_args()
if a.action == 'split':
    if a.output: parser.error('split does not take output')
    split(a.runner)
else:
    if not a.output or a.output.resolve() == a.runner.resolve(): parser.error('join requires a distinct output')
    join(a.runner, a.output)
