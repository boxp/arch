"""BOXP-920: worker_hwe_kernel decisions.

Expected values come from the Obsidian spec Projects/vrchat-avatar-on-lolice/worker-hwe-kernel-spec.md
(§2 pre-check examples, §3 post-boot examples), not from the implementation.
"""
import json
import re
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]

GOOD_VOLUMES = [
    {'name': 'pvc-a', 'robustness': 'healthy', 'running_nodes': ['golyat-3', 'golyat-4']},
    {'name': 'pvc-b', 'robustness': 'healthy', 'running_nodes': ['golyat-1', 'golyat-3', 'golyat-2']},
]


def run_role(tasks_from, variables, result_var):
    with tempfile.TemporaryDirectory() as tmp:
        out = Path(tmp) / 'out.json'
        vars_file = Path(tmp) / 'vars.json'
        vars_file.write_text(json.dumps(variables))
        pb = Path(tmp) / 'pb.yml'
        pb.write_text(f'''---
- hosts: localhost
  connection: local
  gather_facts: false
  vars_files:
    - {vars_file}
  tasks:
    - ansible.builtin.include_role:
        name: worker_hwe_kernel
        tasks_from: {tasks_from}
    - ansible.builtin.copy:
        content: "{{{{ {result_var} | to_json }}}}"
        dest: {out}
        mode: "0600"
''')
        cfg = Path(tmp) / 'ansible.cfg'
        cfg.write_text('[defaults]\n')
        env = dict(os.environ, ANSIBLE_ROLES_PATH=str(ROOT / 'roles'), ANSIBLE_CONFIG=str(cfg))
        res = subprocess.run(['ansible-playbook', '-i', 'localhost,', str(pb)], env=env, text=True,
                             capture_output=True, check=False)
        if res.returncode != 0:
            raise AssertionError(res.stdout + res.stderr)
        return json.loads(out.read_text())


def precheck(**over):
    v = {
        'worker_hwe_kernel_in_host': 'golyat-3',
        'worker_hwe_kernel_mode': 'apply',
        'worker_hwe_kernel_in_distro_version': '22.04',
        'worker_hwe_kernel_in_running_kernel': '5.15.0-203-generic',
        'worker_hwe_kernel_in_boot_free_mib': 800,
        'worker_hwe_kernel_in_grub_cfg': True,
        'worker_hwe_kernel_in_node_ready': True,
        'worker_hwe_kernel_in_volumes': GOOD_VOLUMES,
        'worker_hwe_kernel_in_pdb_blocked_pods': ['monitoring/prometheus-k8s-0'],
    }
    v.update(over)
    return run_role('decide_precheck', v, 'worker_hwe_kernel_precheck')


def post(target, running, ready):
    return run_role('decide_post', {
        'worker_hwe_kernel_target': target,
        'worker_hwe_kernel_in_post_running_kernel': running,
        'worker_hwe_kernel_in_post_node_ready': ready,
    }, 'worker_hwe_kernel_post')


class PrecheckTest(unittest.TestCase):
    def test_proceeds_with_allowlisted_pod_deleted(self):
        got = precheck()
        self.assertEqual(got['verdict'], 'proceed')
        self.assertEqual(got['reasons'], [])
        self.assertEqual(got['delete_pods'], ['monitoring/prometheus-k8s-0'])

    def test_proceeds_without_pdb_blocked_pods(self):
        got = precheck(worker_hwe_kernel_in_pdb_blocked_pods=[])
        self.assertEqual(got['verdict'], 'proceed')
        self.assertEqual(got['delete_pods'], [])

    def assert_fail(self, fragment, **over):
        got = precheck(**over)
        self.assertEqual(got['verdict'], 'fail', got)
        self.assertTrue(any(fragment in r for r in got['reasons']), got['reasons'])
        self.assertEqual(got['delete_pods'], [])

    def test_host_not_allowed(self):
        self.assert_fail('host not allowed', worker_hwe_kernel_in_host='golyat-1')

    def test_distro(self):
        self.assert_fail('not ubuntu 22.04', worker_hwe_kernel_in_distro_version='24.04')

    def test_boot_free(self):
        self.assert_fail('/boot free', worker_hwe_kernel_in_boot_free_mib=120)

    def test_grub_cfg(self):
        self.assert_fail('grub.cfg', worker_hwe_kernel_in_grub_cfg=False)

    def test_node_not_ready(self):
        self.assert_fail('node not ready', worker_hwe_kernel_in_node_ready=False)

    def test_last_replica(self):
        vols = GOOD_VOLUMES + [{'name': 'v1', 'robustness': 'healthy', 'running_nodes': ['golyat-3']}]
        self.assert_fail('last replica: v1', worker_hwe_kernel_in_volumes=vols)

    def test_degraded_volume(self):
        vols = GOOD_VOLUMES + [{'name': 'v2', 'robustness': 'degraded', 'running_nodes': ['golyat-3', 'golyat-1']}]
        self.assert_fail('not healthy: v2', worker_hwe_kernel_in_volumes=vols)

    def test_pdb_blocked_outside_allowlist(self):
        self.assert_fail('pdb blocked: langfuse/langfuse-web-x',
                         worker_hwe_kernel_in_pdb_blocked_pods=['monitoring/prometheus-k8s-0',
                                                                'langfuse/langfuse-web-x'])

    def test_apply_already_hwe(self):
        got = precheck(worker_hwe_kernel_in_running_kernel='6.8.0-90-generic')
        self.assertEqual(got['verdict'], 'already')
        self.assertEqual(got['delete_pods'], [])

    def test_rollback_already_ga(self):
        got = precheck(worker_hwe_kernel_mode='rollback')
        self.assertEqual(got['verdict'], 'already')

    def test_rollback_from_hwe_proceeds(self):
        got = precheck(worker_hwe_kernel_mode='rollback', worker_hwe_kernel_in_running_kernel='6.8.0-90-generic')
        self.assertEqual(got['verdict'], 'proceed')

    def test_check_mode_never_changes(self):
        got = precheck(worker_hwe_kernel_mode='check')
        self.assertEqual(got['verdict'], 'check-ok')
        self.assertEqual(got['delete_pods'], [])

    def test_unknown_mode_rejected(self):
        with self.assertRaises(AssertionError):
            precheck(worker_hwe_kernel_mode='upgrade')


class PostBootTest(unittest.TestCase):
    def test_commit(self):
        self.assertEqual(post('6.8.0-90-generic', '6.8.0-90-generic', True)['action'], 'commit')

    def test_not_booted_target(self):
        self.assertEqual(post('6.8.0-90-generic', '5.15.0-203-generic', True)['action'], 'not-booted-target')

    def test_revert_when_not_ready(self):
        self.assertEqual(post('6.8.0-90-generic', '6.8.0-90-generic', False)['action'], 'revert')


class GrubEntryTest(unittest.TestCase):
    def test_entry_title(self):
        got = run_role('grub_entry', {'worker_hwe_kernel_in_entry_kernel': '6.8.0-90-generic'},
                       'worker_hwe_kernel_grub_entry')
        self.assertEqual(got, 'Advanced options for Ubuntu>Ubuntu, with Linux 6.8.0-90-generic')


def k8s_list(items):
    return json.dumps({'items': items})


def pod(ns, name, labels=None, phase='Running'):
    return {'metadata': {'namespace': ns, 'name': name, 'labels': labels or {}}, 'status': {'phase': phase}}


def pdb(ns, allowed, match_labels=None, match_expressions=None):
    sel = {}
    if match_labels is not None:
        sel['matchLabels'] = match_labels
    if match_expressions is not None:
        sel['matchExpressions'] = match_expressions
    return {'metadata': {'namespace': ns, 'name': 'p'}, 'spec': {'selector': sel},
            'status': {'disruptionsAllowed': allowed}}


def volume(name, robustness='healthy'):
    return {'kind': 'Volume', 'metadata': {'name': name}, 'status': {'robustness': robustness}}


def replica(vol, node, state='running'):
    return {'kind': 'Replica', 'metadata': {'name': vol + '-' + node}, 'spec': {'volumeName': vol, 'nodeID': node},
            'status': {'currentState': state}}


def derive(longhorn, pods, pdbs):
    v = {'worker_hwe_kernel_in_host': 'golyat-3',
         'worker_hwe_kernel_in_longhorn_json': k8s_list(longhorn),
         'worker_hwe_kernel_in_pods_json': k8s_list(pods),
         'worker_hwe_kernel_in_pdbs_json': k8s_list(pdbs)}
    with_vols = run_role('derive', v, 'worker_hwe_kernel_in_volumes')
    blocked = run_role('derive', v, 'worker_hwe_kernel_in_pdb_blocked_pods')
    return with_vols, blocked


class DeriveTest(unittest.TestCase):
    def test_volumes_on_host(self):
        vols, _ = derive([volume('a'), volume('b', 'degraded'), volume('c'),
                          replica('a', 'golyat-3'), replica('a', 'golyat-4'),
                          replica('b', 'golyat-3'), replica('b', 'golyat-1', 'stopped'),
                          replica('c', 'golyat-1')], [], [])
        self.assertEqual(vols, [
            {'name': 'a', 'robustness': 'healthy', 'running_nodes': ['golyat-3', 'golyat-4']},
            {'name': 'b', 'robustness': 'degraded', 'running_nodes': ['golyat-3']},
        ])

    def test_pdb_blocked_pods(self):
        pods = [pod('monitoring', 'prometheus-k8s-0', {'app.kubernetes.io/name': 'prometheus', 'x': '1'}),
                pod('monitoring', 'alertmanager-main-0', {'app.kubernetes.io/name': 'alertmanager'}),
                pod('longhorn-system', 'instance-manager-1', {'longhorn.io/component': 'instance-manager'}),
                pod('calico-system', 'typha', {'k8s-app': 'calico-typha'}),
                pod('exp', 'e1', {'a': 'b'}),
                pod('done', 'job-1', {'app': 'j'}, phase='Succeeded')]
        pdbs = [pdb('monitoring', 0, {'app.kubernetes.io/name': 'prometheus'}),
                pdb('monitoring', 1, {'app.kubernetes.io/name': 'alertmanager'}),
                pdb('longhorn-system', 0, {'longhorn.io/component': 'instance-manager'}),
                pdb('calico-system', 0, {'k8s-app': 'calico-kube-controllers'}),
                pdb('exp', 0, match_expressions=[{'key': 'a', 'operator': 'Exists'}]),
                pdb('done', 0, {'app': 'j'})]
        _, blocked = derive([], pods, pdbs)
        self.assertEqual(blocked, ['monitoring/prometheus-k8s-0', 'exp/e1'])


if __name__ == '__main__':
    unittest.main()


# Spec §3 "ログに出してよいもの": kubectl reads of cluster objects never print raw output,
# and the Ready jsonpath reaches kubectl with its quotes intact.
TASKS_DIR = ROOT / 'roles' / 'worker_hwe_kernel' / 'tasks'
READY_EXPR = '{.status.conditions[?(@.type=="Ready")].status}'
LEAK = 'LEAKED-MACHINE-ID-0123456789'


def _tasks(node):
    for t in node or []:
        yield t
        for key in ('block', 'rescue', 'always'):
            yield from _tasks(t.get(key))


def role_tasks():
    import yaml
    for f in sorted(TASKS_DIR.glob('*.yml')):
        for t in _tasks(yaml.safe_load(f.read_text())):
            yield f.name, t


def command_text(task):
    for mod in ('ansible.builtin.command', 'ansible.builtin.shell'):
        if mod in task:
            v = task[mod]
            if isinstance(v, dict):
                return ' '.join(v['argv']) if isinstance(v.get('argv'), list) else str(v.get('argv', v.get('cmd', '')))
            return str(v)
    return ''


FAKE_KUBECTL = f'''#!/bin/bash
for a in "$@"; do
  if [ "$a" = "-o" ]; then next=1; continue; fi
  if [ -n "$next" ]; then
    if [ "$a" = 'jsonpath={READY_EXPR}' ] && [ -z "$FAKE_FAIL" ]; then echo True; exit 0; fi
    echo '{{"status":{{"nodeInfo":{{"machineID":"{LEAK}"}}}}}}'
    echo "error: jsonpath broken: {LEAK}" >&2
    exit 1
  fi
done
echo "unexpected args" >&2; exit 2
'''


def run_ready_task(name, fail=False):
    import yaml
    task = next(t for _, t in role_tasks() if t.get('name') == name)
    task = {k: v for k, v in task.items()
            if k not in ('delegate_to', 'become', 'until', 'retries', 'delay')}
    task['register'] = 'r'
    with tempfile.TemporaryDirectory() as tmp:
        b = Path(tmp) / 'bin'
        b.mkdir()
        (b / 'kubectl').write_text(FAKE_KUBECTL)
        (b / 'kubectl').chmod(0o755)
        out = Path(tmp) / 'out.txt'
        pb = Path(tmp) / 'pb.yml'
        pb.write_text(yaml.safe_dump([{
            'hosts': 'localhost', 'connection': 'local', 'gather_facts': False,
            'vars': {'worker_hwe_kernel_kubeconfig': '/dev/null', 'inventory_hostname': 'golyat-3',
                     'worker_hwe_kernel_ready_timeout': 10},
            'tasks': [task, {'ansible.builtin.copy': {'content': '{{ r.stdout | default("") }}|{{ r.rc }}',
                                                       'dest': str(out), 'mode': '0600'}}],
        }]))
        cfg = Path(tmp) / 'ansible.cfg'
        cfg.write_text('[defaults]\n')
        env = dict(os.environ, ANSIBLE_ROLES_PATH=str(ROOT / 'roles'), ANSIBLE_CONFIG=str(cfg),
                   PATH=f'{b}:{os.environ["PATH"]}')
        if fail:
            env['FAKE_FAIL'] = '1'
        res = subprocess.run(['ansible-playbook', '-i', 'localhost,', str(pb)], env=env, text=True,
                             capture_output=True, check=False)
        return res, (out.read_text() if out.exists() else None)


class LogSafetyTest(unittest.TestCase):
    def test_object_reads_are_no_log(self):
        reads = [(f, t) for f, t in role_tasks()
                 if 'kubectl' in command_text(t) and re.search(r"\bget\b", command_text(t))]
        self.assertGreaterEqual(len(reads), 5)
        for f, t in reads:
            if 'custom-columns' in command_text(t):
                continue  # namespace/name/phase only (spec allows it)
            self.assertIs(t.get('no_log'), True, f'{f}: {t.get("name")}')

    def test_ready_reads_keep_quotes(self):
        for name in ('Read node Ready condition', 'Wait for the node to be Ready'):
            res, out = run_ready_task(name)
            self.assertEqual(out, 'True|0', name + res.stdout + res.stderr)
            self.assertNotIn(LEAK, res.stdout + res.stderr, name)

    def test_failed_ready_read_does_not_print_node(self):
        # The read itself does not fail the play (the gather assert reports rc only);
        # the raw Node output must not reach the log either way.
        for name in ('Read node Ready condition', 'Wait for the node to be Ready'):
            res, out = run_ready_task(name, fail=True)
            self.assertNotIn(LEAK, res.stdout + res.stderr, name)
            self.assertTrue(out is not None and out.endswith('|1'), name)
        assert_task = next(t for _, t in role_tasks() if t.get('name') == 'Fail on a cluster read error (rc only)')
        self.assertIn('rc={{ _hwe_ready.rc }}', assert_task['ansible.builtin.assert']['fail_msg'])
        self.assertNotIn('stdout', str(assert_task) + str(assert_task))
        self.assertNotIn('stderr', str(assert_task))


class PickTargetTest(unittest.TestCase):
    """Spec §3: apply boots the newest installed 6.8 kernel, rollback the newest 5.15."""

    def pick(self, mode, files):
        with tempfile.TemporaryDirectory() as boot:
            for f in files:
                (Path(boot) / f).write_text('')
            got = run_role('pick_target', {'worker_hwe_kernel_mode': mode, 'worker_hwe_kernel_boot_dir': boot},
                           '_hwe_target.stdout')
            return got

    FILES = ['vmlinuz-5.15.0-203-generic', 'vmlinuz-5.15.0-99-generic',
             'vmlinuz-6.8.0-149-generic', 'vmlinuz-6.8.0-40-generic']

    def test_apply_picks_newest_hwe(self):
        self.assertEqual(self.pick('apply', self.FILES), '6.8.0-149-generic')

    def test_rollback_picks_newest_ga(self):
        self.assertEqual(self.pick('rollback', self.FILES), '5.15.0-203-generic')


class CommandShapeTest(unittest.TestCase):
    def test_shell_commands_are_single_line(self):
        # A newline inside a folded shell command splits a pipeline (first apply run, 2026-12-04).
        for f, t in role_tasks():
            if 'ansible.builtin.shell' in t and isinstance(t['ansible.builtin.shell'], str):
                cmd = t['ansible.builtin.shell'].strip()
                for line in cmd.split('\n')[1:]:
                    self.assertFalse(line.lstrip().startswith('|'), f'{f}: {t.get("name")}: {cmd!r}')
