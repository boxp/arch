#!/usr/bin/env python3
"""Measure merged runner PRs via GitHub; dates are UTC, end exclusive."""
import argparse
import concurrent.futures
import datetime
import json
import re
import subprocess

PREFIX = 'docker/codex-workspace/task-board/'


def runner_path(path):
    return path == PREFIX + 'task_board_runner.bb' or path.startswith(PREFIX + 'runner/')


def conflict_commit(message):
    first = message.partition('\n')[0].strip().lower()
    return bool(re.match(
        r"^(?:merge (?:branch |remote-tracking branch )?['\"]?(?:origin/)?(?:main|master)\b"
        r"|(?:resolve|fix|resolving|resolved)\b.*\bconflicts?\b)", first))


def in_window(timestamp, start, end):
    return start <= timestamp[:10] < end


def gh(*args):
    result = subprocess.run(['gh', *args], text=True, capture_output=True)
    if result.returncode:
        raise RuntimeError(result.stderr)
    return json.loads(result.stdout)


def details(number):
    # --paginate --slurp preserves all pages, including PRs with >100 files/commits.
    def pages(resource):
        return [item for page in gh('api', '--paginate', '--slurp', '-X', 'GET',
                                     f'repos/boxp/arch/pulls/{number}/{resource}', '-f', 'per_page=100') for item in page]
    files = pages('files')
    if len(files) >= 3000:
        raise RuntimeError(f'PR #{number}: file list may be truncated')
    paths = [f['filename'] for f in files if runner_path(f['filename']) or runner_path(f.get('previous_filename', ''))]
    if not paths:
        return None
    commits = pages('commits')
    if len(commits) >= 250:
        raise RuntimeError(f'PR #{number}: commit list may be truncated')
    matches = [{'sha': c['sha'], 'subject': c['commit']['message'].splitlines()[0]}
               for c in commits if conflict_commit(c['commit']['message'])]
    return {'number': number, 'paths': paths, 'commit_count': len(commits), 'matches': matches}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--start', required=True, help='inclusive UTC date YYYY-MM-DD')
    p.add_argument('--end', required=True, help='exclusive UTC date YYYY-MM-DD')
    a = p.parse_args()
    start, end = map(datetime.date.fromisoformat, (a.start, a.end))
    if start >= end:
        p.error('start must precede end')
    a.start, a.end = start.isoformat(), end.isoformat()
    last = (end - datetime.timedelta(days=1)).isoformat()
    prs = gh('search', 'prs', '--repo', 'boxp/arch', '--merged', '--merged-at', f'{a.start}..{last}',
             '--limit', '1000', '--json', 'number,closedAt')
    if len(prs) >= 1000:
        raise RuntimeError('search reached 1000 results; split the window')
    prs = [p for p in prs if in_window(p["closedAt"], a.start, a.end)]
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        results = sorted(filter(None, pool.map(details, (p['number'] for p in prs))), key=lambda x: x['number'])
    matched = sum(bool(p['matches']) for p in results)
    print(json.dumps({'start_inclusive_utc': a.start, 'end_exclusive_utc': a.end,
                      'days': (end-start).days, 'merged_prs_searched': len(prs),
                      'runner_prs': len(results), 'matched_prs': matched,
                      'ratio': matched / len(results) if results else None, 'prs': results}, indent=2))

if __name__ == '__main__':
    main()
