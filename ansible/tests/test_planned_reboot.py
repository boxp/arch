"""BOXP-1170: planned reboot, check-only scheduled decision.

Expected values come from the Obsidian spec Projects/BOXP-1165/planned-reboot-spec.md
(§3 rules, §5 examples E1-E38), not from the implementation.
"""
import copy
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[1]
REPO_ROOT = ROOT.parent
ROLE = ROOT / 'roles' / 'planned_reboot'
PLAYBOOK = ROOT / 'playbooks' / 'planned-reboot.yml'
WORKFLOW = REPO_ROOT / '.github' / 'workflows' / 'planned-reboot.yml'
CONFIG = ROOT / 'vars' / 'planned_reboot.yml'
APPLY_TARGETS = REPO_ROOT / '.github' / 'scripts' / 'ansible-apply-targets.sh'

NODES = ['shanghai-1', 'shanghai-2', 'shanghai-3', 'golyat-1', 'golyat-2', 'golyat-3', 'golyat-4']
WORKERS = ['golyat-1', 'golyat-2', 'golyat-3', 'golyat-4']
CPS = ['shanghai-1', 'shanghai-2', 'shanghai-3']
DAY = 86400
# Sat 2026-12-12 13:00 JST = 04:00 UTC
W_SAT = 1797048000
# Sun 2026-12-13 13:00 JST
W_SUN = W_SAT + DAY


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
        name: planned_reboot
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


def host(kind, **over):
    h = {
        'kind': kind,
        'reachable': True,
        'reboot_required': False,
        'reboot_required_epoch': 0,
        'boot_epoch': W_SAT - 40 * DAY,
        'boot_date': '2026-11-02',
        'stop_marker': False,
        'boot_free_mib': 800,
        'grub_cfg': kind == 'worker',
        'running_series': '5.15' if kind == 'worker' else '6.18',
        'newest_series': '5.15' if kind == 'worker' else '6.18',
        'upgradable': [],
    }
    h.update(over)
    return h


def waiting(days, w=W_SAT):
    # Spec §2: the wait is counted from the last boot (the marker's mtime moves with every daily install).
    return {'reboot_required': True, 'reboot_required_epoch': w - 3600, 'boot_epoch': w - days * DAY - 3600}


def base(**over):
    hosts = {n: host('control-plane' if n in CPS else 'worker') for n in NODES}
    v = {
        'planned_reboot_kind': 'worker',
        'planned_reboot_phase': 'window',
        'planned_reboot_in_now_weekday': 6,      # ISO: Sat
        'planned_reboot_in_now_minutes': 13 * 60 + 5,
        'planned_reboot_in_now_date': '2026-12-12',
        'planned_reboot_in_window_epoch': W_SAT,
        'planned_reboot_in_window_date': '2026-12-12',
        'planned_reboot_holds': [],
        'planned_reboot_prerequisites_open': {},
        'planned_reboot_in_stop_all_markers': {n: 'absent' for n in CPS},
        'planned_reboot_in_nodes': [{'name': n, 'ready': True, 'unschedulable': False} for n in NODES],
        'planned_reboot_in_readyz_ok': True,
        'planned_reboot_in_mutations_known': True,
        'planned_reboot_in_mutations': [],
        'planned_reboot_in_hosts': hosts,
        'planned_reboot_in_volumes': [
            {'name': 'pvc-a', 'robustness': 'healthy',
             'replicas': [{'node': 'golyat-1', 'running': True}, {'node': 'golyat-2', 'running': True},
                          {'node': 'golyat-3', 'running': True}]},
        ],
        'planned_reboot_in_pods': [],
        'planned_reboot_in_pdb_blocked': {},
    }
    v.update(over)
    return v


def e1(**over):
    """E1: golyat-2 waits 10 days, golyat-3 waits 3 days."""
    v = base()
    v['planned_reboot_in_hosts']['golyat-2'].update(waiting(10))
    v['planned_reboot_in_hosts']['golyat-3'].update(waiting(3))
    for k, val in over.items():
        v[k] = val
    return v


def decide(v):
    return run_role('decide', v, 'planned_reboot_decision')


def reasons_of(got, name):
    return next(c['reasons'] for c in got['candidates'] if c['name'] == name)


class DecideTest(unittest.TestCase):
    def assert_common(self, got):
        self.assertEqual(got['mode'], 'check')
        self.assertIs(got['executed'], False)

    def assert_target(self, v, target):
        got = decide(v)
        self.assert_common(got)
        self.assertEqual((got['verdict'], got['target']), ('target', target), got)
        return got

    def assert_defer(self, v, fragment):
        got = decide(v)
        self.assert_common(got)
        self.assertEqual((got['verdict'], got['target']), ('defer', ''), got)
        every = got['global_reasons'] + [r for c in got['candidates'] for r in c['reasons']]
        self.assertTrue(any(fragment in r for r in every), every)
        return got

    def test_e1_longest_wait_first(self):
        got = self.assert_target(e1(), 'golyat-2')
        self.assertEqual([c['name'] for c in got['candidates']], ['golyat-2', 'golyat-3'])
        self.assertEqual(got['candidates'][0]['waiting_days'], 10)
        self.assertIs(got['notify'], True)

    def test_e2_node_stop_marker_skips_node(self):
        v = e1()
        v['planned_reboot_in_hosts']['golyat-2']['stop_marker'] = True
        got = self.assert_target(v, 'golyat-3')
        self.assertIn('node stopped', reasons_of(got, 'golyat-2'))

    def test_e3_no_candidates(self):
        got = decide(base())
        self.assertEqual((got['verdict'], got['target']), ('none', ''))
        self.assertIs(got['notify'], False)

    def test_e4_stop_all(self):
        v = e1()
        v['planned_reboot_in_stop_all_markers']['shanghai-3'] = 'present'
        got = decide(v)
        self.assertEqual((got['verdict'], got['target']), ('stopped', ''))
        self.assertIs(got['notify'], True)

    def test_e4_stop_all_wins_over_no_candidates(self):
        v = base()
        v['planned_reboot_in_stop_all_markers']['shanghai-1'] = 'present'
        self.assertEqual(decide(v)['verdict'], 'stopped')

    def test_e5_hold(self):
        v = e1(planned_reboot_holds=[{'until': '2026-12-12', 'kinds': ['worker'], 'reason': 'trip'}])
        self.assert_defer(v, 'hold until 2026-12-12')

    def test_e6_hold_other_kind(self):
        v = e1(planned_reboot_holds=[{'until': '2026-12-12', 'kinds': ['control-plane'], 'reason': 'x'}])
        self.assert_target(v, 'golyat-2')

    def test_e7_hold_expired(self):
        v = e1(planned_reboot_holds=[{'until': '2026-12-11', 'kinds': ['worker'], 'reason': 'x'}])
        self.assert_target(v, 'golyat-2')

    def test_e8_late_start(self):
        self.assert_defer(e1(planned_reboot_in_now_minutes=14 * 60 + 10), 'late start')

    def test_e9_outside_window_wrong_day(self):
        self.assert_defer(e1(planned_reboot_in_now_weekday=5, planned_reboot_in_now_date='2026-12-11'),
                          'outside window')

    def test_e9_outside_window_before_start(self):
        self.assert_defer(e1(planned_reboot_in_now_minutes=12 * 60 + 59), 'outside window')

    def test_e10_notice_ignores_time(self):
        v = e1(planned_reboot_phase='notice', planned_reboot_in_now_weekday=5,
               planned_reboot_in_now_date='2026-12-11')
        got = self.assert_target(v, 'golyat-2')
        self.assertIs(got['notify'], True)

    def test_e11_node_not_ready(self):
        v = e1()
        v['planned_reboot_in_nodes'][6]['ready'] = False
        self.assert_defer(v, 'node not ready: golyat-4')

    def test_e11_node_missing_from_cluster(self):
        v = e1()
        v['planned_reboot_in_nodes'] = v['planned_reboot_in_nodes'][:6]
        self.assert_defer(v, 'node not ready: golyat-4')

    def test_e12_node_cordoned(self):
        v = e1()
        v['planned_reboot_in_nodes'][3]['unschedulable'] = True
        self.assert_defer(v, 'node cordoned: golyat-1')

    def test_readyz(self):
        self.assert_defer(e1(planned_reboot_in_readyz_ok=False), 'apiserver not ready')

    def test_e13_mutation_running(self):
        self.assert_defer(e1(planned_reboot_in_mutations=['apply-ansible']), 'mutation running: apply-ansible')

    def test_e14_mutation_unknown(self):
        self.assert_defer(e1(planned_reboot_in_mutations_known=False), 'mutation state unknown')

    def test_e15_recent_reboot_same_kind(self):
        v = e1()
        v['planned_reboot_in_hosts']['golyat-3']['boot_epoch'] = W_SAT - 20 * 3600
        self.assert_defer(v, 'recent reboot: golyat-3')

    def test_e16_reboot_older_than_24h(self):
        v = e1()
        v['planned_reboot_in_hosts']['golyat-3']['boot_epoch'] = W_SAT - 25 * 3600
        self.assert_target(v, 'golyat-2')

    def cp_base(self, **over):
        v = base(planned_reboot_kind='control-plane', planned_reboot_in_now_weekday=7,
                 planned_reboot_in_now_date='2026-12-13', planned_reboot_in_window_epoch=W_SUN,
                 planned_reboot_in_window_date='2026-12-13')
        v['planned_reboot_in_hosts']['shanghai-1'].update(waiting(5, W_SUN))
        v.update(over)
        return v

    def test_e17_other_kind_previous_day(self):
        v = self.cp_base()
        v['planned_reboot_in_hosts']['golyat-2'].update(boot_epoch=W_SAT + 1800, boot_date='2026-12-12')
        self.assert_target(v, 'shanghai-1')

    def test_e18_other_kind_same_day(self):
        v = self.cp_base()
        v['planned_reboot_in_hosts']['golyat-2'].update(boot_epoch=W_SUN - 4 * 3600, boot_date='2026-12-13')
        self.assert_defer(v, 'other kind rebooted same day: golyat-2')

    def test_cp_upgradable_only_is_candidate_last(self):
        v = self.cp_base()
        v['planned_reboot_in_hosts']['shanghai-2']['upgradable'] = ['libc6']
        got = self.assert_target(v, 'shanghai-1')
        self.assertEqual([c['name'] for c in got['candidates']], ['shanghai-1', 'shanghai-2'])
        self.assertEqual(got['candidates'][1]['waiting_days'], -1)

    def test_e19_last_replica(self):
        v = e1()
        v['planned_reboot_in_volumes'].append(
            {'name': 'pvc-last', 'robustness': 'healthy',
             'replicas': [{'node': 'golyat-2', 'running': True}, {'node': 'golyat-1', 'running': False}]})
        got = self.assert_target(v, 'golyat-3')
        self.assertIn('last replica: pvc-last', reasons_of(got, 'golyat-2'))

    def test_volume_not_healthy(self):
        v = e1()
        v['planned_reboot_in_volumes'][0]['robustness'] = 'degraded'
        got = self.assert_defer(v, 'volume not healthy: pvc-a')
        self.assertTrue(any(r.startswith('volume not healthy: pvc-a') for r in reasons_of(got, 'golyat-3')))

    def test_e20_only_copy_detached(self):
        v = e1()
        v['planned_reboot_in_volumes'].append(
            {'name': 'pvc-rep1', 'robustness': 'unknown',
             'replicas': [{'node': 'golyat-2', 'running': False}]})
        got = self.assert_target(v, 'golyat-3')
        self.assertIn('only copy: pvc-rep1', reasons_of(got, 'golyat-2'))

    def test_e21_pdb_blocked(self):
        v = e1(planned_reboot_in_pdb_blocked={'golyat-2': ['langfuse/langfuse-web-x']})
        got = self.assert_target(v, 'golyat-3')
        self.assertIn('pdb blocked: langfuse/langfuse-web-x', reasons_of(got, 'golyat-2'))

    def test_e22_pdb_allowlisted(self):
        v = e1(planned_reboot_in_pdb_blocked={'golyat-2': ['monitoring/prometheus-k8s-0']})
        self.assert_target(v, 'golyat-2')

    def test_e23_ssh_path_pod(self):
        v = e1(planned_reboot_in_pods=[
            {'key': 'bastion/bastion-cloudflared-abc', 'node': 'golyat-2', 'namespace': 'bastion',
             'labels': {'app': 'bastion-cloudflared'}, 'terminal': False, 'gpu': False},
            {'key': 'bastion/bastion-xyz', 'node': 'golyat-3', 'namespace': 'bastion',
             'labels': {'app': 'bastion'}, 'terminal': False, 'gpu': False}])
        got = self.assert_target(v, 'golyat-3')
        self.assertIn('ssh path pod on node: bastion/bastion-cloudflared-abc', reasons_of(got, 'golyat-2'))

    def test_e24_gpu_workload(self):
        v = base()
        v['planned_reboot_in_hosts']['golyat-4'].update(waiting(4))
        v['planned_reboot_in_pods'] = [
            {'key': 'ai/infer-1', 'node': 'golyat-4', 'namespace': 'ai', 'labels': {},
             'terminal': False, 'gpu': True}]
        self.assert_defer(v, 'gpu workload: ai/infer-1')

    def test_e24_finished_gpu_pod_is_ignored(self):
        v = base()
        v['planned_reboot_in_hosts']['golyat-4'].update(waiting(4))
        v['planned_reboot_in_pods'] = [
            {'key': 'ai/infer-1', 'node': 'golyat-4', 'namespace': 'ai', 'labels': {},
             'terminal': True, 'gpu': True}]
        self.assert_target(v, 'golyat-4')

    def test_e24b_daemonset_gpu_pod_is_ignored(self):
        v = base()
        v['planned_reboot_in_hosts']['golyat-4'].update(waiting(4))
        v['planned_reboot_in_pods'] = [
            {'key': 'intel-device-plugins/intel-gpu-exporter-x', 'node': 'golyat-4',
             'namespace': 'intel-device-plugins', 'labels': {}, 'terminal': False, 'gpu': True, 'daemonset': True}]
        self.assert_target(v, 'golyat-4')

    def test_e25_series_change(self):
        v = e1()
        v['planned_reboot_in_hosts']['golyat-2']['newest_series'] = '6.8'
        got = self.assert_target(v, 'golyat-3')
        self.assertIn('series change (B): 5.15 -> 6.8', reasons_of(got, 'golyat-2'))

    def test_e26_prerequisite_open(self):
        v = e1(planned_reboot_prerequisites_open={'golyat-2': ['multipathd blacklist (BOXP-267)']})
        got = self.assert_target(v, 'golyat-3')
        self.assertIn('prerequisite open: multipathd blacklist (BOXP-267)', reasons_of(got, 'golyat-2'))

    def test_e27_armbian_package(self):
        v = self.cp_base()
        v['planned_reboot_in_hosts']['shanghai-1']['upgradable'] = ['libc6', 'linux-image-current-sunxi64']
        self.assert_defer(v, 'armbian package pending (C): linux-image-current-sunxi64')

    def test_worker_boot_and_grub(self):
        v = e1()
        v['planned_reboot_in_hosts']['golyat-2'].update(boot_free_mib=120)
        v['planned_reboot_in_hosts']['golyat-3'].update(grub_cfg=False)
        got = self.assert_defer(v, '/boot free 120MiB < 300MiB')
        self.assertIn('/boot/grub/grub.cfg missing', reasons_of(got, 'golyat-3'))

    def test_e28_long_wait_notifies(self):
        v = base()
        v['planned_reboot_in_hosts']['golyat-2'].update(waiting(31), stop_marker=True)
        got = self.assert_defer(v, 'node stopped')
        self.assertIs(got['notify'], True)

    def test_e29_short_defer_does_not_notify(self):
        v = base()
        v['planned_reboot_in_hosts']['golyat-2'].update(waiting(10), stop_marker=True)
        got = self.assert_defer(v, 'node stopped')
        self.assertIs(got['notify'], False)

    def test_e29_notice_defer_notifies(self):
        v = base(planned_reboot_phase='notice')
        v['planned_reboot_in_hosts']['golyat-2'].update(waiting(10), stop_marker=True)
        self.assertIs(decide(v)['notify'], True)

    def test_e30_facts_unavailable(self):
        v = e1()
        v['planned_reboot_in_hosts']['golyat-2'] = {'kind': 'worker', 'reachable': False}
        got = self.assert_target(v, 'golyat-3')
        # An unreachable node stays a candidate (its wait is unknown) so the report shows it.
        self.assertEqual([c['name'] for c in got['candidates']], ['golyat-3', 'golyat-2'])
        self.assertEqual(got['candidates'][1]['waiting_days'], -1)
        self.assertIn('facts unavailable', reasons_of(got, 'golyat-2'))

    def test_e31_stop_all_unreadable(self):
        v = e1()
        v['planned_reboot_in_stop_all_markers']['shanghai-2'] = 'unreadable'
        self.assert_defer(v, 'stop-all marker unreadable: shanghai-2')

    def test_e32_notice_none(self):
        got = decide(base(planned_reboot_phase='notice'))
        self.assertEqual(got['verdict'], 'none')
        self.assertIs(got['notify'], False)

    def e33(self, **over):
        return e1(planned_reboot_prerequisites_open={'golyat-2': ['p2'], 'golyat-3': ['p3']}, **over)

    def test_e33_prospect_while_prerequisites_open(self):
        got = self.assert_defer(self.e33(), 'prerequisite open: p2')
        self.assertEqual(got['target_without_prerequisites'], 'golyat-2')
        self.assertIn('golyat-2', got['message'])

    def test_e34_no_prospect_under_global_reason(self):
        got = self.assert_defer(self.e33(planned_reboot_holds=[{'until': '2026-12-12', 'kinds': ['worker'],
                                                                'reason': 'x'}]), 'hold')
        self.assertEqual(got['target_without_prerequisites'], '')

    def test_e35_prospect_skips_other_reasons(self):
        v = self.e33()
        v['planned_reboot_in_volumes'].append(
            {'name': 'pvc-last', 'robustness': 'healthy', 'replicas': [{'node': 'golyat-2', 'running': True}]})
        got = self.assert_defer(v, 'last replica: pvc-last')
        self.assertEqual(got['target_without_prerequisites'], 'golyat-3')

    def test_e36_prospect_is_the_target(self):
        got = self.assert_target(e1(planned_reboot_prerequisites_open={'golyat-2': ['p2']}), 'golyat-3')
        self.assertEqual(got['target_without_prerequisites'], 'golyat-3')

    def test_e37_node_stop_marker_unreadable(self):
        v = e1()
        v['planned_reboot_in_hosts']['golyat-2']['stop_marker_unreadable'] = True
        got = self.assert_target(v, 'golyat-3')
        self.assertIn('node stop marker unreadable', reasons_of(got, 'golyat-2'))

    def test_prospect_equals_target(self):
        self.assertEqual(decide(e1())['target_without_prerequisites'], 'golyat-2')

    def test_single_copy_volumes_listed_for_target(self):
        v = e1()
        v['planned_reboot_in_volumes'].append(
            {'name': 'pvc-two', 'robustness': 'healthy',
             'replicas': [{'node': 'golyat-2', 'running': True}, {'node': 'golyat-4', 'running': True}]})
        got = self.assert_target(v, 'golyat-2')
        self.assertEqual(got['single_copy_volumes'], ['pvc-two'])
        self.assertIn('pvc-two', got['message'])

    def test_worker_run_ignores_cp_candidates(self):
        v = base()
        v['planned_reboot_in_hosts']['shanghai-1'].update(waiting(9))
        self.assertEqual(decide(v)['verdict'], 'none')

    def test_defer_message_lists_reasons_plainly(self):
        v = e1(planned_reboot_prerequisites_open={'golyat-2': ['p2', 'q2'], 'golyat-3': ['p3']})
        got = decide(v)
        self.assertIn('golyat-2: prerequisite open: p2; prerequisite open: q2', got['message'])
        self.assertNotIn("['", got['message'])

    def test_message_says_check_only(self):
        got = decide(e1())
        self.assertIn('golyat-2', got['message'])
        self.assertIn('check', got['message'])

    def test_invalid_kind_or_phase_is_refused(self):
        with self.assertRaises(AssertionError):
            decide(e1(planned_reboot_kind='all'))
        with self.assertRaises(AssertionError):
            decide(e1(planned_reboot_phase='apply'))


def k8s_list(items):
    return json.dumps({'items': items})


class DeriveTest(unittest.TestCase):
    def test_derive_from_raw_objects(self):
        longhorn = k8s_list([
            {'kind': 'Volume', 'metadata': {'name': 'pvc-a'}, 'status': {'robustness': 'healthy'}},
            {'kind': 'Volume', 'metadata': {'name': 'pvc-d'}, 'status': {'state': 'detached'}},
            {'kind': 'Replica', 'metadata': {'name': 'r1'},
             'spec': {'volumeName': 'pvc-a', 'nodeID': 'golyat-1'}, 'status': {'currentState': 'running'}},
            {'kind': 'Replica', 'metadata': {'name': 'r2'},
             'spec': {'volumeName': 'pvc-a', 'nodeID': 'golyat-2'}, 'status': {'currentState': 'stopped'}},
            {'kind': 'Replica', 'metadata': {'name': 'r3'},
             'spec': {'volumeName': 'pvc-d', 'nodeID': 'golyat-3'}, 'status': {}},
        ])
        nodes = k8s_list([
            {'metadata': {'name': 'golyat-1'}, 'spec': {},
             'status': {'conditions': [{'type': 'Ready', 'status': 'True'}]}},
            {'metadata': {'name': 'golyat-2'}, 'spec': {'unschedulable': True},
             'status': {'conditions': [{'type': 'Ready', 'status': 'Unknown'}]}},
        ])
        pods = k8s_list([
            {'metadata': {'namespace': 'monitoring', 'name': 'prometheus-k8s-0', 'labels': {'app': 'prom'}},
             'spec': {'nodeName': 'golyat-1', 'containers': [{'resources': {}}]},
             'status': {'phase': 'Running'}},
            {'metadata': {'namespace': 'ai', 'name': 'infer', 'labels': {}},
             'spec': {'nodeName': 'golyat-4',
                      'containers': [{'resources': {'limits': {'gpu.intel.com/i915': '1'}}}]},
             'status': {'phase': 'Running'}},
            {'metadata': {'namespace': 'ai', 'name': 'done', 'labels': {}},
             'spec': {'nodeName': 'golyat-4', 'containers': [{}]},
             'status': {'phase': 'Succeeded'}},
            {'metadata': {'namespace': 'gpu', 'name': 'exporter', 'labels': {},
                          'ownerReferences': [{'kind': 'DaemonSet', 'name': 'exporter'}]},
             'spec': {'nodeName': 'golyat-4',
                      'containers': [{'resources': {'requests': {'gpu.intel.com/i915': '1'}}}]},
             'status': {'phase': 'Running'}},
        ])
        pdbs = k8s_list([
            {'metadata': {'namespace': 'monitoring', 'name': 'p'},
             'spec': {'selector': {'matchLabels': {'app': 'prom'}}}, 'status': {'disruptionsAllowed': 0}},
        ])
        got = run_role('derive', {
            'planned_reboot_in_longhorn_json': longhorn, 'planned_reboot_in_nodes_json': nodes,
            'planned_reboot_in_pods_json': pods, 'planned_reboot_in_pdbs_json': pdbs,
        }, "{'volumes': planned_reboot_in_volumes, 'nodes': planned_reboot_in_nodes, "
           "'pods': planned_reboot_in_pods, 'pdb': planned_reboot_in_pdb_blocked}")
        self.assertEqual(got['volumes'], [
            {'name': 'pvc-a', 'robustness': 'healthy',
             'replicas': [{'node': 'golyat-1', 'running': True}, {'node': 'golyat-2', 'running': False}]},
            {'name': 'pvc-d', 'robustness': 'unknown', 'replicas': [{'node': 'golyat-3', 'running': False}]},
        ])
        self.assertEqual(got['nodes'], [{'name': 'golyat-1', 'ready': True, 'unschedulable': False},
                                        {'name': 'golyat-2', 'ready': False, 'unschedulable': True}])
        self.assertEqual([(p['key'], p['node'], p['terminal'], p['gpu'], p['daemonset']) for p in got['pods']], [
            ('monitoring/prometheus-k8s-0', 'golyat-1', False, False, False),
            ('ai/infer', 'golyat-4', False, True, False),
            ('ai/done', 'golyat-4', True, False, False),
            ('gpu/exporter', 'golyat-4', False, True, True),
        ])
        self.assertEqual(got['pdb'], {'golyat-1': ['monitoring/prometheus-k8s-0']})


class GatherNodeTest(unittest.TestCase):
    """The node read runs unchanged on the test machine (it only stats, lists and reads /proc)."""

    def test_reads_local_node(self):
        with tempfile.TemporaryDirectory() as markers:
            (Path(markers) / 'stop').write_text('')
            got = run_role('gather_node', {'planned_reboot_marker_dir': markers},
                           "{'host': planned_reboot_host, 'stop_all': planned_reboot_stop_all}")
        h = got['host']
        self.assertEqual((h['kind'], h['reachable'], h['stop_marker']), ('worker', True, True))
        self.assertEqual(got['stop_all'], 'absent')
        self.assertIsInstance(h['boot_epoch'], int)
        self.assertGreater(h['boot_epoch'], 1600000000)
        self.assertRegex(h['boot_date'], r'^\d{4}-\d{2}-\d{2}$')
        self.assertRegex(h['running_series'], r'^\d+\.\d+$')
        self.assertIsInstance(h['reboot_required'], bool)
        self.assertIsInstance(h['upgradable'], list)
        self.assertIsInstance(h['boot_free_mib'], int)
        self.assertIs(h['stop_marker_unreadable'], False)

    @unittest.skipIf(os.geteuid() == 0, 'root can search any directory')
    def test_unsearchable_marker_dir_is_unreadable_not_absent(self):
        # Spec §3 G3/N1: a marker whose presence cannot be checked is not taken as absent.
        with tempfile.TemporaryDirectory() as tmp:
            markers = Path(tmp) / 'm'
            markers.mkdir()
            (markers / 'stop-all').write_text('')
            markers.chmod(0o600)
            try:
                got = run_role('gather_node', {'planned_reboot_marker_dir': str(markers)},
                               "{'host': planned_reboot_host, 'stop_all': planned_reboot_stop_all}")
            finally:
                markers.chmod(0o700)
        self.assertEqual(got['stop_all'], 'unreadable')
        self.assertIs(got['host']['stop_marker'], False)
        self.assertIs(got['host']['stop_marker_unreadable'], True)

    def test_missing_marker_dir_is_absent(self):
        with tempfile.TemporaryDirectory() as tmp:
            got = run_role('gather_node', {'planned_reboot_marker_dir': str(Path(tmp) / 'none')},
                           "{'host': planned_reboot_host, 'stop_all': planned_reboot_stop_all}")
        self.assertEqual(got['stop_all'], 'absent')
        self.assertEqual((got['host']['stop_marker'], got['host']['stop_marker_unreadable']), (False, False))


# Modules a check-only role may use: reads, pure facts and the local report.
READ_ONLY_MODULES = {
    'ansible.builtin.assert', 'ansible.builtin.command', 'ansible.builtin.debug', 'ansible.builtin.fail',
    'ansible.builtin.include_tasks', 'ansible.builtin.set_fact', 'ansible.builtin.shell',
    'ansible.builtin.slurp', 'ansible.builtin.stat', 'ansible.builtin.copy', 'ansible.builtin.include_role',
    'ansible.builtin.include_vars', 'ansible.builtin.setup',
}
TASK_KEYS = {'name', 'vars', 'when', 'register', 'changed_when', 'failed_when', 'no_log', 'become',
             'delegate_to', 'run_once', 'loop', 'loop_control', 'args', 'check_mode', 'ignore_errors',
             'ignore_unreachable', 'tags'}
MUTATING_WORDS = ['ansible.builtin.reboot', 'shutdown', 'kubectl cordon', 'kubectl uncordon', 'kubectl drain',
                  'kubectl delete', 'kubectl patch', 'kubectl label', 'kubectl annotate', 'kubectl apply',
                  '- cordon', '- uncordon', '- drain', '- delete', '- patch', '- apply', "'cordon'", "'drain'",
                  "'delete'", "'patch'", 'evict', 'apt-get install', 'apt-get upgrade', 'apt install',
                  'apt upgrade', 'grub-reboot', 'grub-set-default', 'update-grub', 'systemctl', 'touch ', 'rm ',
                  'mkdir', 'cp-mutation-lock.sh acquire', 'dpkg -i', 'tee ', ' > /', '>> /']


def all_tasks():
    files = sorted((ROLE / 'tasks').glob('*.yml')) + [PLAYBOOK]
    for f in files:
        doc = yaml.safe_load(f.read_text())
        plays = doc if f == PLAYBOOK else [{'tasks': doc}]
        for play in plays:
            for section in ('pre_tasks', 'tasks', 'post_tasks'):
                for t in play.get(section) or []:
                    yield f, t


class CheckOnlyGuardTest(unittest.TestCase):
    """Spec §0/§8: nothing changes in this stage, whatever the input."""

    def test_only_read_only_modules(self):
        for f, t in all_tasks():
            mods = [k for k in t if k not in TASK_KEYS]
            self.assertEqual(len(mods), 1, (f.name, t.get('name')))
            self.assertIn(mods[0], READ_ONLY_MODULES, (f.name, t.get('name')))
            if mods[0] == 'ansible.builtin.copy':
                # The only write is the report on the Actions runner.
                self.assertEqual(t.get('delegate_to'), 'localhost', (f.name, t.get('name')))
            if mods[0] in ('ansible.builtin.command', 'ansible.builtin.shell'):
                self.assertEqual(t.get('changed_when'), False, (f.name, t.get('name')))

    def test_no_mutating_commands(self):
        for f in sorted((ROLE / 'tasks').glob('*.yml')) + [PLAYBOOK]:
            text = f.read_text()
            body = '\n'.join(line for line in text.splitlines() if not line.lstrip().startswith('#'))
            for word in MUTATING_WORDS:
                self.assertNotIn(word, body, f'{f.name}: {word}')
        # Every kubectl call is a read: `get` (and the readyz read is `get --raw`).
        for f, t in all_tasks():
            cmd = t.get('ansible.builtin.command')
            if isinstance(cmd, dict) and 'argv' in cmd:
                argv = cmd['argv']
                text = argv if isinstance(argv, str) else ' '.join(map(str, argv))
                if 'kubectl' in text:
                    self.assertRegex(text, r"\bget\b", (f.name, t.get('name')))

    def test_workflow_has_no_execute_entry(self):
        wf = yaml.safe_load(WORKFLOW.read_text())
        on = wf[True] if True in wf else wf['on']
        inputs = on['workflow_dispatch']['inputs']
        self.assertEqual(sorted(inputs), ['kind', 'phase'])
        self.assertEqual(inputs['kind']['options'], ['worker', 'control-plane'])
        self.assertEqual(inputs['phase']['options'], ['notice', 'window'])
        self.assertEqual(sorted(s['cron'] for s in on['schedule']), ['0 4 * * 0', '0 4 * * 5', '0 4 * * 6'])
        self.assertEqual(sorted(on), ['schedule', 'workflow_dispatch'])
        text = WORKFLOW.read_text()
        self.assertNotIn('cp-mutation-lock.sh', text)
        self.assertIn('planned_reboot_mode=check', text)

    def test_workflow_stays_out_of_the_mutation_group(self):
        wf = yaml.safe_load(WORKFLOW.read_text())
        self.assertEqual(wf['concurrency'], {'group': 'lolice-planned-reboot', 'cancel-in-progress': False})
        for job in wf['jobs'].values():
            self.assertEqual(job['permissions'], {'id-token': 'write', 'contents': 'read', 'actions': 'read'})

    def test_mutation_runs_read_by_status(self):
        # Spec §3 G6 / E38: unfinished runs are queried by status, not picked from the newest 100 runs.
        text = WORKFLOW.read_text()
        for status in ('in_progress', 'queued', 'waiting', 'pending', 'requested'):
            self.assertIn(status, text)
        self.assertIn('runs?status=', text)
        self.assertNotIn('select(.status != "completed")', text)

    def test_schedule_maps_to_kind_and_phase(self):
        text = WORKFLOW.read_text()
        for line in ("'0 4 * * 5') echo \"worker:notice\"",
                     "'0 4 * * 6') echo \"worker:window control-plane:notice\"",
                     "'0 4 * * 0') echo \"control-plane:window\""):
            self.assertIn(line, text)

    def test_role_mode_is_check_only(self):
        defaults = yaml.safe_load((ROLE / 'defaults' / 'main.yml').read_text())
        self.assertEqual(defaults['planned_reboot_mode'], 'check')
        main = (ROLE / 'tasks' / 'main.yml').read_text()
        self.assertIn("planned_reboot_mode == 'check'", main)

    def test_apply_ansible_targets_nothing(self):
        files = [str(p.relative_to(REPO_ROOT)) for p in
                 sorted(ROLE.rglob('*.yml')) + [PLAYBOOK, CONFIG, Path(__file__)]]
        res = subprocess.run(['bash', str(APPLY_TARGETS), '-C', str(REPO_ROOT)] + files,
                             text=True, capture_output=True, check=True)
        self.assertEqual(json.loads(res.stdout), [])


INPUTS = REPO_ROOT / '.github' / 'scripts' / 'planned-reboot-inputs.sh'


def inputs(run, now):
    res = subprocess.run(['bash', str(INPUTS), run, str(now), '/tmp/r.json'], text=True,
                         capture_output=True, check=False)
    if res.returncode != 0:
        raise AssertionError(res.stderr)
    return json.loads(res.stdout)


class InputsTest(unittest.TestCase):
    """Spec §1: W is 13:00 JST today (window) or tomorrow (notice); G1 reads JST weekday and minutes."""

    def test_friday_worker_notice_looks_at_saturday(self):
        got = inputs('worker:notice', W_SAT - DAY + 300)      # Fri 13:05 JST
        self.assertEqual((got['planned_reboot_in_now_weekday'], got['planned_reboot_in_now_minutes'],
                          got['planned_reboot_in_now_date']), (5, 13 * 60 + 5, '2026-12-11'))
        self.assertEqual((got['planned_reboot_in_window_date'], got['planned_reboot_in_window_epoch']),
                         ('2026-12-12', W_SAT))

    def test_saturday_worker_window(self):
        got = inputs('worker:window', W_SAT + 600)             # Sat 13:10 JST
        self.assertEqual((got['planned_reboot_in_now_weekday'], got['planned_reboot_in_window_epoch']),
                         (6, W_SAT))

    def test_saturday_cp_notice_looks_at_sunday(self):
        got = inputs('control-plane:notice', W_SAT + 600)
        self.assertEqual((got['planned_reboot_in_window_date'], got['planned_reboot_in_window_epoch']),
                         ('2026-12-13', W_SUN))

    def test_late_sunday_cp_window(self):
        got = inputs('control-plane:window', W_SUN + 70 * 60)  # Sun 14:10 JST
        self.assertEqual((got['planned_reboot_in_now_weekday'], got['planned_reboot_in_now_minutes']),
                         (7, 14 * 60 + 10))

    def test_rejects_unknown_run(self):
        with self.assertRaises(AssertionError):
            inputs('worker:apply', W_SAT)


class ConfigTest(unittest.TestCase):
    def test_config_defaults(self):
        cfg = yaml.safe_load(CONFIG.read_text())
        self.assertEqual(cfg['planned_reboot_holds'], [])
        # Policy §13.6: prerequisites still open when the check-only stage starts.
        open_ = cfg['planned_reboot_prerequisites_open']
        for n in CPS:
            self.assertTrue(open_[n], n)
        for n in ('golyat-1', 'golyat-3'):
            self.assertTrue(any('multipathd' in i for i in open_[n]), n)


if __name__ == '__main__':
    unittest.main()
