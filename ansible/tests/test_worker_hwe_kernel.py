"""BOXP-920: worker_hwe_kernel decisions.

Expected values come from the Obsidian spec Projects/vrchat-avatar-on-lolice/worker-hwe-kernel-spec.md
(§2 pre-check examples, §3 post-boot examples), not from the implementation.
"""
import json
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
