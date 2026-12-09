"""BOXP-269: per-node worker image settings resolve from vars/worker_nodes.yml.

Covers the three contracts the P0 pipeline change relies on:
- every golyat worker has an IP and hardware entry, consistent with the
  production inventory;
- playbooks/worker-image.yml resolves the interface / GPU decision from the
  node name (image builds) while live runs keep the historical GPU default;
- G1: golyat-1..3 are planned (and get NODE_IPS) as existing-OS workers,
  while the apply resolver still defaults to the pre-existing nodes until the
  separate registration change;
- G1: live runs on existing-OS nodes skip what only a fresh image may change
  (Obsidian Projects/arch-ansible-plan/spec.md section 6);
- vars/nodes.yml (shared with the control plane playbooks) is untouched, so
  merging this change resolves to a worker-only apply.
"""
import json
import re
import subprocess
import sys
import unittest
from pathlib import Path

import yaml
from ansible.parsing.dataloader import DataLoader
from ansible.template import Templar, trust_as_template

ANSIBLE_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = ANSIBLE_DIR.parent
NODES = ANSIBLE_DIR / 'vars/nodes.yml'
WORKER_NODES = ANSIBLE_DIR / 'vars/worker_nodes.yml'
APPLY_TARGETS_SCRIPT = REPO_ROOT / '.github/scripts/ansible-apply-targets.sh'
PLAYBOOK = ANSIBLE_DIR / 'playbooks/worker-image.yml'
INVENTORY = ANSIBLE_DIR / 'inventories/production/hosts.yml'
NODE_CONFIG_SCRIPT = REPO_ROOT / 'scripts/images/worker-node-config.py'
S3_VERIFY_SCRIPT = REPO_ROOT / 'scripts/images/verify-gpu-worker-image-s3.sh'
BUILD_SCRIPT = REPO_ROOT / 'scripts/images/build-gpu-worker-image.sh'
BUILD_WORKFLOW = REPO_ROOT / '.github/workflows/build-worker-image.yml'
APPLY_WORKFLOW = REPO_ROOT / '.github/workflows/apply-ansible.yml'
PLAN_WORKFLOW = REPO_ROOT / '.github/workflows/plan-ansible.yml'
PLAN_NODE_WORKFLOW = REPO_ROOT / '.github/workflows/plan-ansible-node.yml'
PLAN_CP_WORKFLOW = REPO_ROOT / '.github/workflows/plan-ansible-control-plane.yml'
PLAN_CP_SUPERVISOR = REPO_ROOT / '.github/scripts/ansible-plan-cp-supervisor.sh'

WORKERS = ['golyat-1', 'golyat-2', 'golyat-3', 'golyat-4']
EXPECTED = {
    'golyat-1': ('192.168.10.101', 'enp3s0', False),
    'golyat-2': ('192.168.10.105', 'enx207bd2213354', False),
    'golyat-3': ('192.168.10.106', 'enp3s0', False),
    'golyat-4': ('192.168.10.107', 'enp44s0', True),
}
INTERFACE_RE = re.compile(r'^[a-z][a-z0-9]*$')


def load_nodes():
    return yaml.safe_load(NODES.read_text())


def load_workers():
    return yaml.safe_load(WORKER_NODES.read_text())['worker_nodes']


def load_vars():
    variables = dict(load_nodes())
    variables['worker_nodes'] = load_workers()
    return variables


class WorkerNodesVarsTest(unittest.TestCase):
    def test_every_worker_has_ip_and_hardware_entry(self):
        workers = load_workers()
        for node in WORKERS:
            with self.subTest(node=node):
                ip, interface, gpu = EXPECTED[node]
                worker = workers[node]
                self.assertEqual(worker['ip'], ip)
                self.assertEqual(worker['interface'], interface)
                self.assertIs(worker['gpu_host_tools'], gpu)
                self.assertRegex(worker['interface'], INTERFACE_RE)
                self.assertTrue(worker.get('hardware'))

    def test_only_golyat_4_bakes_gpu_host_tools(self):
        gpu_nodes = sorted(n for n, w in load_workers().items() if w['gpu_host_tools'])
        self.assertEqual(gpu_nodes, ['golyat-4'])

    def test_worker_ips_match_production_inventory(self):
        workers = load_workers()
        inventory = yaml.safe_load(INVENTORY.read_text())
        hosts = inventory['all']['children']['workers']['hosts']
        for node in WORKERS:
            with self.subTest(node=node):
                self.assertEqual(hosts[node]['node_ip'], workers[node]['ip'])
                self.assertEqual(hosts[node]['ansible_host'], workers[node]['ip'])
        self.assertEqual(sorted(workers), sorted(hosts))

    def test_shared_nodes_yml_is_not_widened(self):
        # nodes.yml is loaded by the control plane playbooks as well; P0 leaves
        # it alone so that a merge does not resolve to a control plane apply.
        nodes = load_nodes()
        self.assertEqual(nodes['node_ips'], {
            'shanghai-1': '192.168.10.102', 'shanghai-2': '192.168.10.103',
            'shanghai-3': '192.168.10.104', 'golyat-4': '192.168.10.107'})
        self.assertNotIn('worker_nodes', nodes)
        for node, ip in nodes['node_ips'].items():
            if node in load_workers():
                self.assertEqual(load_workers()[node]['ip'], ip)


class WorkerImagePlaybookResolutionTest(unittest.TestCase):
    def render(self, node, chroot_build, extra=None):
        loader = DataLoader()
        play = loader.load_from_file(str(PLAYBOOK))[0]
        variables = load_vars()
        variables['node_name'] = node
        variables['chroot_build'] = chroot_build
        for key, value in play['vars'].items():
            variables[key] = trust_as_template(value) if isinstance(value, str) else value
        # `extra` emulates -e extra vars, which outrank play vars.
        variables.update(extra or {})
        templar = Templar(loader=loader, variables=variables)
        return {
            key: templar.template(trust_as_template('{{ ' + key + ' }}'))
            for key in ('node_ip', 'worker_static_network_interface', 'worker_install_gpu_host_tools',
                        'worker_configure_static_network', 'worker_existing_os', 'worker_management')
        }

    def test_image_build_resolves_interface_ip_and_gpu_from_node_name(self):
        for node, (ip, interface, gpu) in EXPECTED.items():
            with self.subTest(node=node):
                rendered = self.render(node, chroot_build=True)
                self.assertEqual(rendered['node_ip'], ip)
                self.assertEqual(rendered['worker_static_network_interface'], interface)
                self.assertEqual(bool(rendered['worker_install_gpu_host_tools']), gpu)

    def test_live_run_keeps_gpu_host_tools_off_by_default(self):
        # apply-ansible.yml does not pass worker_install_gpu_host_tools, so a
        # live golyat-4 run must keep the pre-BOXP-269 default (false).
        rendered = self.render('golyat-4', chroot_build=False)
        self.assertEqual(rendered['worker_static_network_interface'], 'enp44s0')
        self.assertFalse(bool(rendered['worker_install_gpu_host_tools']))

    def test_explicit_extra_var_overrides_node_defaults(self):
        rendered = self.render('golyat-1', chroot_build=True,
                               extra={'worker_install_gpu_host_tools': True,
                                      'worker_static_network_interface': 'enp9s9'})
        self.assertTrue(rendered['worker_install_gpu_host_tools'])
        self.assertEqual(rendered['worker_static_network_interface'], 'enp9s9')

    def test_live_static_network_is_only_on_for_golyat_4(self):
        # Spec 6.1: golyat-4 keeps its live systemd-networkd static address
        # (previously forced by the workflows' -e); existing-OS nodes keep netplan.
        expected = {'golyat-1': False, 'golyat-2': False, 'golyat-3': False, 'golyat-4': True}
        for node, static in expected.items():
            with self.subTest(node=node):
                rendered = self.render(node, chroot_build=False)
                self.assertIs(bool(rendered['worker_configure_static_network']), static)
        rendered = self.render('golyat-4', chroot_build=False)
        self.assertEqual(rendered['worker_static_network_interface'], 'enp44s0')

    def test_management_mode_resolution(self):
        # Spec 6.2: existing_os only applies to live runs; image builds bake everything.
        cases = [
            ('golyat-1', False, 'existing_os', True),
            ('golyat-2', False, 'existing_os', True),
            ('golyat-3', False, 'existing_os', True),
            ('golyat-4', False, 'image', False),
            ('golyat-1', True, 'existing_os', False),
            ('golyat-4', True, 'image', False),
        ]
        for node, build, management, existing in cases:
            with self.subTest(node=node, build=build):
                rendered = self.render(node, chroot_build=build)
                self.assertEqual(rendered['worker_management'], management)
                self.assertIs(bool(rendered['worker_existing_os']), existing)

    def test_playbook_asserts_known_node_and_static_network_default_off(self):
        play = yaml.safe_load(PLAYBOOK.read_text())[0]
        self.assertEqual(play['vars']['worker_configure_static_network'],
                         '{{ worker_node.live_static_network | default(false) | bool }}')
        guard = play['pre_tasks'][0]
        self.assertEqual(guard['name'], 'Require a known worker node_name')
        self.assertIn('node_name in worker_nodes', guard['ansible.builtin.assert']['that'])
        self.assertIn('node_name not in node_ips or node_ips[node_name] == worker_nodes[node_name].ip',
                      guard['ansible.builtin.assert']['that'])
        self.assertEqual(play['vars_files'], ['../vars/nodes.yml', '../vars/worker_nodes.yml'])
        metadata = next(t for t in play['tasks'] if t['name'] == 'Record worker image build metadata')
        self.assertNotIn("default('golyat-4')", metadata['ansible.builtin.copy']['content'])

    def test_image_metadata_records_the_baked_versions_and_is_build_only(self):
        # The 2026-10-22 golyat-1 build recorded kubernetes_version=1.32 (the
        # role default) because the pins were role params only. The record
        # must use the play-level worker_* pins and must not run on a live apply.
        play = yaml.safe_load(PLAYBOOK.read_text())[0]
        role = next(r for r in play['roles'] if r['role'] == 'kubernetes_components')
        for key in ('kubernetes_version', 'kubernetes_package_version', 'crio_version', 'crio_package_version'):
            self.assertEqual(role['vars'][key], '{{ worker_' + key + ' }}')
            self.assertIn('worker_' + key, play['vars'])
        metadata = next(t for t in play['tasks'] if t['name'] == 'Record worker image build metadata')
        content = metadata['ansible.builtin.copy']['content']
        self.assertIn('kubernetes_version={{ worker_kubernetes_version }}', content)
        self.assertIn('crio_package_version={{ worker_crio_package_version }}', content)
        self.assertEqual(metadata['when'], 'worker_image_build | bool')
        self.assertEqual(play['vars']['worker_kubernetes_version'], '1.37.2')
        self.assertEqual(play['vars']['worker_crio_package_version'], '1.37.4-1.1')


def find_task(tasks, name):
    return next(t for t in tasks if t.get('name') == name)


def as_list(when):
    if when is None:
        return []
    return when if isinstance(when, list) else [when]


class ExistingOsModeTest(unittest.TestCase):
    """BOXP-269 G1 (spec section 6): what a live run leaves alone on golyat-1..3."""

    def setUp(self):
        self.play = yaml.safe_load(PLAYBOOK.read_text())[0]

    def test_every_worker_declares_a_management_mode(self):
        workers = load_workers()
        self.assertEqual({n: w.get('management') for n, w in workers.items()}, {
            'golyat-1': 'existing_os', 'golyat-2': 'existing_os',
            'golyat-3': 'existing_os', 'golyat-4': 'image'})
        for node, worker in workers.items():
            with self.subTest(node=node):
                self.assertIs(worker['live_static_network'], node == 'golyat-4')

    def test_existing_os_nodes_keep_their_supplementary_groups(self):
        workers = load_workers()
        self.assertEqual(workers['golyat-1']['user_groups'],
                         ['sudo', 'adm', 'cdrom', 'dip', 'plugdev', 'lxd', 'docker'])
        for node in ('golyat-2', 'golyat-3'):
            self.assertEqual(workers[node]['user_groups'], ['sudo', 'adm', 'cdrom', 'dip', 'plugdev', 'lxd'])
        self.assertNotIn('user_groups', workers['golyat-4'])
        role = next(r for r in self.play['roles'] if r['role'] == 'user_management')
        self.assertEqual(role['vars']['user_management_groups'], "{{ worker_node.user_groups | default(['sudo']) }}")

    def test_mode_guard_rejects_unknown_mode_and_static_network_on_existing_os(self):
        guard = find_task(self.play['pre_tasks'],
                          'Require a known management mode and keep existing-OS nodes off the image network')
        that = guard['ansible.builtin.assert']['that']
        self.assertIn("worker_management in ['image', 'existing_os']", that)
        self.assertIn('not (worker_existing_os | bool and worker_configure_static_network | bool)', that)
        self.assertEqual(guard['tags'], ['always'])

    def test_full_kubernetes_role_is_skipped_on_existing_os(self):
        # system_preparation switches iptables to legacy and kubelet.yml swaps
        # kubeadm's kubelet config for one with serverTLSBootstrap.
        role = next(r for r in self.play['roles'] if r['role'] == 'kubernetes_components')
        self.assertEqual(role['when'], 'not (worker_existing_os | bool)')
        imports = [t for t in self.play['tasks'] if 'ansible.builtin.import_role' in t]
        self.assertEqual([t['ansible.builtin.import_role'] for t in imports], [
            {'name': 'kubernetes_components', 'tasks_from': 'crio.yml'},
            {'name': 'kubernetes_components', 'tasks_from': 'kubernetes.yml'}])
        for task in imports:
            self.assertEqual(task['when'], 'worker_existing_os | bool')
        crio, kube = imports
        self.assertEqual(crio['vars']['crio_package_version'], '{{ worker_crio_package_version }}')
        self.assertEqual(kube['vars']['kubernetes_package_version'], '{{ worker_kubernetes_package_version }}')

    def test_image_gc_layers_on_kubeadm_config_for_existing_os(self):
        role = next(r for r in self.play['roles'] if r['role'] == 'worker_kubelet_image_gc')
        value = role['vars']['worker_kubelet_config_file']
        loader = DataLoader()
        for existing, expected in ((True, '/var/lib/kubelet/config.yaml'),
                                   (False, '/etc/kubernetes/kubelet-config.yaml')):
            with self.subTest(existing=existing):
                templar = Templar(loader=loader, variables={'worker_existing_os': existing})
                self.assertEqual(templar.template(trust_as_template(value)), expected)
        dropin_dir = find_task(self.play['pre_tasks'], 'Create kubelet systemd drop-in directory on existing-OS nodes')
        self.assertEqual(dropin_dir['ansible.builtin.file']['path'], '/etc/systemd/system/kubelet.service.d')

    def test_image_only_tasks_are_skipped_on_existing_os(self):
        gated = {
            'pre_tasks': ['Install extra modules for installed generic kernels',
                          'Install first boot SSH host key service',
                          'Create ssh.service.wants directory',
                          'Enable first boot SSH host key service via symlink'],
            'tasks': ['Install root filesystem grow script',
                      'Install root filesystem grow systemd service',
                      'Enable root filesystem grow service via symlink'],
        }
        for section, names in gated.items():
            for name in names:
                with self.subTest(task=name):
                    when = as_list(find_task(self.play[section], name).get('when'))
                    self.assertTrue(any('not (worker_existing_os | bool)' in str(w) for w in when), when)

    def test_network_tasks_stay_behind_the_static_network_flag(self):
        for name in ('Remove worker netplan static configuration',
                     'Configure worker static network with systemd-networkd',
                     'Enable systemd-networkd service via symlink'):
            with self.subTest(task=name):
                self.assertEqual(find_task(self.play['pre_tasks'], name)['when'],
                                 'worker_configure_static_network | bool')


class WorkerNodeConfigScriptTest(unittest.TestCase):
    def run_script(self, node):
        return subprocess.run([sys.executable, '-I', str(NODE_CONFIG_SCRIPT), node, '--repo-root', str(REPO_ROOT)],  # noqa: S603
                              capture_output=True, text=True, check=False)

    def test_prints_node_expectations(self):
        for node, (ip, interface, gpu) in EXPECTED.items():
            with self.subTest(node=node):
                result = self.run_script(node)
                self.assertEqual(result.returncode, 0, result.stderr)
                values = dict(line.split('=', 1) for line in result.stdout.splitlines())
                self.assertEqual(values['NODE_IP'], ip)
                self.assertEqual(values['NETWORK_INTERFACE'], interface)
                self.assertEqual(values['GPU_HOST_TOOLS'], 'true' if gpu else 'false')
                self.assertEqual(values['KUBERNETES_PACKAGE_VERSION'], '1.37.2-1.1')
                self.assertEqual(values['CRIO_PACKAGE_VERSION'], '1.37.4-1.1')
                self.assertEqual(values['GATEWAY'], '192.168.10.1')

    def test_rejects_non_worker_and_unknown_nodes(self):
        for node in ('shanghai-1', 'golyat-9'):
            with self.subTest(node=node):
                result = self.run_script(node)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(node, result.stderr)


class WorkflowScopeGuardTest(unittest.TestCase):
    """BOXP-269 G1: golyat-1..3 are planned, have NODE_IPS and are apply
    resolver default targets (#16535, spec section 6.1)."""

    def test_apply_resolver_default_and_plan_matrix(self):
        apply = yaml.safe_load(APPLY_WORKFLOW.read_text())
        # apply-ansible.yml derives its matrix from the changed files (BOXP-267
        # #13813); the allowed node set is the resolver's default list.
        self.assertEqual(apply['jobs']['apply']['strategy']['matrix']['node'],
                         '${{ fromJSON(needs.select-targets.outputs.nodes) }}')
        self.assertIn('ALL_NODES <<<"${ANSIBLE_APPLY_NODES:-shanghai-1 shanghai-2 shanghai-3 golyat-1 golyat-2 golyat-3 golyat-4}"',
                      APPLY_TARGETS_SCRIPT.read_text())
        self.assertEqual(json.loads(apply['jobs']['apply']['env']['NODE_IPS']),
                         {'shanghai-1': '192.168.10.102', 'shanghai-2': '192.168.10.103',
                          'shanghai-3': '192.168.10.104', 'golyat-1': '192.168.10.101',
                          'golyat-2': '192.168.10.105', 'golyat-3': '192.168.10.106',
                          'golyat-4': '192.168.10.107'})
        for node in WORKERS:
            self.assertEqual(json.loads(apply['jobs']['apply']['env']['NODE_IPS'])[node], load_workers()[node]['ip'])
        plan = yaml.safe_load(PLAN_WORKFLOW.read_text())
        # BOXP-855: CP の Plan は matrix ではなく1つの job の supervisor が回す。
        # 対象は reusable workflow の NODE_IPS と supervisor の既定ノード列で縛る。
        self.assertEqual(plan['jobs']['control-plane']['uses'],
                         './.github/workflows/plan-ansible-control-plane.yml')
        plan_cp = yaml.safe_load(PLAN_CP_WORKFLOW.read_text())
        self.assertEqual(sorted(json.loads(plan_cp['jobs']['plan']['env']['NODE_IPS'])),
                         ['shanghai-1', 'shanghai-2', 'shanghai-3'])
        self.assertIn('NODES <<<"${CP_PLAN_NODES:-shanghai-1 shanghai-2 shanghai-3}"',
                      PLAN_CP_SUPERVISOR.read_text())
        self.assertEqual(plan['jobs']['worker']['with']['node'], '${{ matrix.node }}')
        self.assertEqual(plan['jobs']['worker']['strategy']['matrix']['node'], WORKERS)
        self.assertEqual(plan['jobs']['worker']['strategy']['max-parallel'], 1)
        self.assertIs(plan['jobs']['worker']['strategy']['fail-fast'], False)
        plan_node = yaml.safe_load(PLAN_NODE_WORKFLOW.read_text())
        self.assertEqual(json.loads(plan_node['jobs']['plan']['env']['NODE_IPS']),
                         json.loads(apply['jobs']['apply']['env']['NODE_IPS']))

    def test_this_change_resolves_to_a_worker_only_apply(self):
        # The files G1 touches under ansible/ must not make apply-ansible
        # target the control plane (merge must not trigger a CP apply).
        changed = [str(p.relative_to(REPO_ROOT)) for p in (
            PLAYBOOK, WORKER_NODES, Path(__file__).resolve(),
            ANSIBLE_DIR / 'tests/test_verify_gpu_worker_image.py')]
        result = subprocess.run([str(APPLY_TARGETS_SCRIPT), '-C', str(REPO_ROOT), *changed],  # noqa: S603
                                capture_output=True, text=True, check=True)
        resolved = json.loads(result.stdout)
        self.assertEqual(resolved, WORKERS)
        self.assertFalse([n for n in resolved if n.startswith('shanghai-')])

    def test_live_worker_runs_do_not_force_golyat_4_network_on_every_worker(self):
        # Extra vars outrank vars/worker_nodes.yml: forcing enp44s0 + static
        # network for every golyat-* would rewrite golyat-1..3's network.
        for workflow in (APPLY_WORKFLOW, PLAN_NODE_WORKFLOW):
            with self.subTest(workflow=workflow.name):
                text = workflow.read_text()
                self.assertNotIn('worker_static_network_interface=enp44s0', text)
                self.assertNotIn('worker_configure_static_network=true', text)

    def test_build_script_passes_resolved_settings_to_playbook_and_verifier(self):
        # The build defaults CONFIGURE_STATIC_NETWORK=true while the playbook
        # keeps worker_configure_static_network=false for live runs, so the
        # script must forward every resolved value as an extra var; the image
        # verifier then checks the same values against the finished root tree.
        text = BUILD_SCRIPT.read_text()
        self.assertIn('CONFIGURE_STATIC_NETWORK="${CONFIGURE_STATIC_NETWORK:-true}"', text)
        playbook_cmds = [line for line in text.splitlines() if 'ansible-playbook' in line]
        self.assertEqual(len(playbook_cmds), 1)
        cmd = playbook_cmds[0]
        self.assertIn('playbooks/worker-image.yml', cmd)
        for extra_var in (
            '-e node_name=${NODE_NAME}',
            '-e worker_install_gpu_host_tools=${INSTALL_GPU_HOST_TOOLS}',
            '-e worker_configure_static_network=${CONFIGURE_STATIC_NETWORK}',
            '-e worker_static_network_interface=${WORKER_NETWORK_INTERFACE}',
            '-e chroot_build=true',
        ):
            with self.subTest(extra_var=extra_var):
                self.assertIn(extra_var, cmd)
        verifier = text[text.index('verify-gpu-worker-image.sh'):text.index('--report "$verify_report"')]
        for option in (
            '--node "$NODE_NAME"',
            '--interface "$WORKER_NETWORK_INTERFACE"',
            '--gpu-host-tools "$INSTALL_GPU_HOST_TOOLS"',
            '--static-network "$CONFIGURE_STATIC_NETWORK"',
        ):
            with self.subTest(option=option):
                self.assertIn(option, verifier)

    def test_build_workflow_is_dispatch_only_with_auto_gpu_default(self):
        workflow = yaml.safe_load(BUILD_WORKFLOW.read_text())
        self.assertEqual(list(workflow[True].keys()), ['workflow_dispatch'])
        gpu_input = workflow[True]['workflow_dispatch']['inputs']['install_gpu_host_tools']
        self.assertEqual(gpu_input['type'], 'choice')
        self.assertEqual(gpu_input['default'], 'auto')
        self.assertEqual(gpu_input['options'], ['auto', 'true', 'false'])
        text = BUILD_WORKFLOW.read_text()
        self.assertIn('verify_report', text)
        self.assertIn('latest.verify.txt', text)

    def test_build_workflow_verifies_s3_objects_after_upload(self):
        workflow = yaml.safe_load(BUILD_WORKFLOW.read_text())
        steps = workflow['jobs']['build-image']['steps']
        names = [step.get('name') for step in steps]
        upload = names.index('Upload image to S3')
        verify = names.index('Verify S3 objects')
        self.assertLess(upload, verify)
        self.assertLess(verify, names.index('Build summary'))
        self.assertEqual(steps[upload]['id'], 'upload')
        self.assertIn('started_at=', steps[upload]['run'])
        run = steps[verify]['run']
        self.assertIn('scripts/images/verify-gpu-worker-image-s3.sh', run)
        self.assertIn('steps.upload.outputs.started_at', run)
        self.assertIn('GITHUB_STEP_SUMMARY', run)

    def test_s3_verifier_awk_node_list_matches_yaml(self):
        # verify-gpu-worker-image-s3.sh lists the other nodes with awk (no
        # PyYAML on the runner); keep that parse in step with the real file.
        script = S3_VERIFY_SCRIPT.read_text()
        match = re.search(r"awk '([^']+)' \"\$worker_nodes_file\"", script)
        self.assertIsNotNone(match, 'awk node parser not found in S3 verifier')
        result = subprocess.run(['awk', match.group(1), str(WORKER_NODES)], check=True,  # noqa: S603, S607
                                capture_output=True, text=True)
        self.assertEqual(result.stdout.split(), list(load_workers().keys()))


if __name__ == '__main__':
    unittest.main()
