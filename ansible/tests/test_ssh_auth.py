"""Run the ssh_auth role against a temporary sshd config tree (BOXP-1169).

Expected values come from Obsidian Projects/arch-ansible-plan/spec.md section 7
(and the policy Projects/BOXP-1165/os-kernel-update-policy.md section 12), not
from the implementation. The real /usr/sbin/sshd evaluates the temporary tree
with `sshd -T`, so first-match-wins and Match handling are the daemon's own.
systemctl / systemd-run / ssh / sudo are replaced by stubs that log their calls;
the host's sshd is never touched.
"""
import getpass
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import textwrap
import unittest

SSHD = shutil.which('sshd') or '/usr/sbin/sshd'
HAVE_SSHD = os.access(SSHD, os.X_OK)

EXPECTED_DROPIN_LINES = [
    'PubkeyAuthentication yes',
    'PasswordAuthentication no',
    'KbdInteractiveAuthentication no',
    'PermitRootLogin no',
    'PermitEmptyPasswords no',
]


@unittest.skipUnless(HAVE_SSHD, 'sshd binary is required (apt install openssh-server)')
class SshAuthRoleTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(__file__).resolve().parents[1]
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        shutil.copytree(self.root / 'roles' / 'ssh_auth', self.tmp / 'roles' / 'ssh_auth')
        self.playbook = self.tmp / 'test.yml'
        self.playbook.write_text(textwrap.dedent('''\
            ---
            - hosts: localhost
              connection: local
              gather_facts: false
              roles:
                - ssh_auth
            '''))
        cfg = self.tmp / 'ansible.cfg'
        cfg.write_text('[defaults]\n')
        self.env = dict(os.environ, ANSIBLE_ROLES_PATH=str(self.tmp / 'roles'), ANSIBLE_CONFIG=str(cfg))

        self.etc = self.tmp / 'etc' / 'ssh'
        self.dropins = self.etc / 'sshd_config.d'
        self.dropins.mkdir(parents=True)
        hostkey = self.tmp / 'hostkey'
        subprocess.run(['ssh-keygen', '-q', '-t', 'ed25519', '-N', '', '-f', str(hostkey)], check=True)
        # Same shape as the nodes: Include on line 12-ish, then the lines the
        # playbooks have always written into the main file.
        self.main = self.etc / 'sshd_config'
        self.main.write_text(textwrap.dedent(f'''\
            Include {self.dropins}/*.conf
            HostKey {hostkey}
            PidFile none
            PermitRootLogin no
            PubkeyAuthentication yes
            PasswordAuthentication no
            KbdInteractiveAuthentication no
            UsePAM yes
            '''))
        self.backups = self.tmp / 'backups'
        self.calls = self.tmp / 'calls.log'
        self.bin = self.tmp / 'bin'
        self.bin.mkdir()
        self.probe_reply = self.tmp / 'probe-reply'
        self.probe_reply.write_text('boxp@192.0.2.10: Permission denied (publickey).\n')
        # show -p SubState <timer> / show -p ActiveState <service>. With fire-on-stop,
        # `stop <timer>` first runs the rollback (the timer fired just before the stop).
        self._stub('systemctl', 'if [ "$1" = list-units ]; then cat "$STUB_DIR/units" 2>/dev/null; fi\n'
                   'if [ "$1" = show ] && [ "$3" = ActiveState ]; then\n'
                   '  cat "$STUB_DIR/service-state" 2>/dev/null || echo inactive; exit 0; fi\n'
                   'if [ "$1" = show ]; then cat "$STUB_DIR/timer-state" 2>/dev/null || echo waiting; fi\n'
                   'if [ "$1" = stop ] && [ -e "$STUB_DIR/fire-on-stop" ]; then rm "$STUB_DIR/fire-on-stop"\n'
                   '  for s in "$STUB_DIR"/backups/*/rollback.sh; do /bin/sh "$s"; done; fi\nexit 0')
        self._stub('systemd-run', 'exit 0')
        self._stub('sudo', 'exit 0')
        self._stub('ssh', 'cat "$STUB_DIR/probe-reply" >&2\nexit 255')

    def tearDown(self):
        self._tmp.cleanup()

    def _stub(self, name, body):
        path = self.bin / name
        path.write_text(f'#!/bin/sh\necho "{name} $*" >> "{self.calls}"\nSTUB_DIR="{self.tmp}"\n{body}\n')
        path.chmod(0o755)

    def run_role(self, *args, mode='enforce', live=False, success=True, check=False):
        cmd = ['ansible-playbook', '-i', 'localhost,', str(self.playbook),
               '-e', f'ssh_auth_mode={mode}',
               '-e', f'ssh_auth_config_dir={self.etc}',
               '-e', f'ssh_auth_sshd={SSHD}',
               '-e', f'ssh_auth_live={str(live).lower()}',
               '-e', f'ssh_auth_backup_root={self.backups}',
               '-e', f'ssh_auth_systemctl={self.bin / "systemctl"}',
               '-e', f'ssh_auth_systemd_run={self.bin / "systemd-run"}',
               '-e', f'ssh_auth_sudo={self.bin / "sudo"}',
               '-e', f'ssh_auth_ssh={self.bin / "ssh"}',
               '-e', 'ssh_auth_match_user=boxp',
               '-e', 'ssh_auth_match_host=golyat-x',
               '-e', 'ssh_auth_match_addr=192.0.2.10',
               '-e', f'ssh_auth_file_owner={getpass.getuser()}',
               '-e', 'ansible_become=false',
               *args]
        if check:
            cmd.append('--check')
        result = subprocess.run(cmd, env=self.env, text=True, capture_output=True)
        out = result.stdout + result.stderr
        if success:
            self.assertEqual(result.returncode, 0, out)
        else:
            self.assertNotEqual(result.returncode, 0, out)
        return out

    def effective(self):
        out = subprocess.run([SSHD, '-T', '-f', str(self.main), '-C', 'user=boxp,host=golyat-x,addr=192.0.2.10'],
                             check=True, text=True, capture_output=True).stdout
        return dict(line.split(' ', 1) for line in out.splitlines() if ' ' in line)

    def cloud_init_yes(self):
        path = self.dropins / '50-cloud-init.conf'
        path.write_text('PasswordAuthentication yes\n')
        return path

    def calls_text(self):
        return self.calls.read_text() if self.calls.exists() else ''

    # --- spec 7.2 examples ----------------------------------------------------

    def test_observe_writes_nothing_and_warns_about_password_yes(self):
        cloud = self.cloud_init_yes()
        out = self.run_role(mode='observe')
        self.assertFalse((self.dropins / '00-lolice-auth.conf').exists())
        self.assertTrue(cloud.exists())
        self.assertEqual(self.effective()['passwordauthentication'], 'yes')
        self.assertIn('passwordauthentication', out)
        self.assertIn('ssh_auth observe', out)

    def test_enforce_places_dropin_removes_cloud_init_and_password_becomes_no(self):
        cloud = self.cloud_init_yes()
        self.assertEqual(self.effective()['passwordauthentication'], 'yes')
        self.run_role()
        dropin = self.dropins / '00-lolice-auth.conf'
        self.assertEqual([line for line in dropin.read_text().splitlines() if line and not line.startswith('#')],
                         EXPECTED_DROPIN_LINES)
        self.assertEqual(oct(dropin.stat().st_mode & 0o777), '0o644')
        self.assertFalse(cloud.exists())
        eff = self.effective()
        self.assertEqual(eff['passwordauthentication'], 'no')
        self.assertEqual(eff['kbdinteractiveauthentication'], 'no')
        self.assertEqual(eff['pubkeyauthentication'], 'yes')
        self.assertEqual(eff['permitrootlogin'], 'no')
        self.assertEqual(eff['permitemptypasswords'], 'no')

    def test_enforce_second_run_changes_nothing(self):
        self.cloud_init_yes()
        self.run_role()
        out = self.run_role()
        self.assertRegex(out, r'changed=0\s')

    def test_later_dropins_are_kept(self):
        later = self.dropins / 'golyat-2.conf'
        later.write_text('PubkeyAuthentication yes\n')
        image = self.dropins / '60-cloudimg-settings.conf'
        image.write_text('PasswordAuthentication no\n')
        self.run_role()
        self.assertTrue(later.exists())
        self.assertTrue(image.exists())
        self.assertEqual(self.effective()['passwordauthentication'], 'no')

    def test_dropin_sorted_before_ours_fails_without_changes(self):
        early = self.dropins / '00-aaa.conf'
        early.write_text('PasswordAuthentication yes\n')
        cloud = self.cloud_init_yes()
        out = self.run_role(success=False)
        self.assertIn('00-aaa.conf', out)
        self.assertFalse((self.dropins / '00-lolice-auth.conf').exists())
        self.assertTrue(cloud.exists())

    def test_match_block_fails_before_any_change(self):
        # spec 7.1: sshd -T -C sees one assumed connection, so a Match line is refused
        # before anything (the main file included) is written.
        text = self.main.read_text().replace('PasswordAuthentication no', 'PasswordAuthentication yes')
        text += 'Match User boxp\n    PasswordAuthentication yes\n'
        self.main.write_text(text)
        cloud = self.cloud_init_yes()
        for mode in ('observe', 'enforce'):
            out = self.run_role(mode=mode, success=False)
            self.assertIn('Match', out)
        self.assertFalse((self.dropins / '00-lolice-auth.conf').exists())
        self.assertTrue(cloud.exists())
        self.assertEqual(self.main.read_text(), text)

    def test_match_line_in_a_dropin_fails_even_when_values_agree(self):
        # The assumed connection agrees; a real client from another address may not.
        (self.dropins / '90-site.conf').write_text('match address 10.0.0.0/8\n    PasswordAuthentication no\n')
        for mode in ('observe', 'enforce'):
            out = self.run_role(mode=mode, success=False)
            self.assertIn('90-site.conf', out)
        self.assertFalse((self.dropins / '00-lolice-auth.conf').exists())

    def test_commented_match_is_fine(self):
        with self.main.open('a') as f:
            f.write('#Match User anoncvs\n#\tX11Forwarding no\n')
        self.run_role()
        self.assertEqual(self.effective()['passwordauthentication'], 'no')

    def test_missing_include_fails(self):
        self.main.write_text(self.main.read_text().replace(f'Include {self.dropins}/*.conf\n', ''))
        out = self.run_role(success=False)
        self.assertIn('Include', out)
        self.assertFalse((self.dropins / '00-lolice-auth.conf').exists())

    def test_missing_include_leaves_main_file_untouched(self):
        # Spec 7.1: the checks run before anything is written, main file included.
        text = self.main.read_text().replace(f'Include {self.dropins}/*.conf\n', '')
        text = text.replace('PasswordAuthentication no', 'PasswordAuthentication yes')
        self.main.write_text(text)
        self.run_role(success=False)
        self.assertEqual(self.main.read_text(), text)

    def test_dropin_sorted_before_ours_leaves_main_file_untouched(self):
        text = self.main.read_text().replace('PasswordAuthentication no', 'PasswordAuthentication yes')
        self.main.write_text(text)
        (self.dropins / '00-aaa.conf').write_text('PasswordAuthentication no\n')
        self.run_role(success=False)
        self.assertEqual(self.main.read_text(), text)

    def test_observe_does_not_touch_main_file(self):
        text = self.main.read_text().replace('PasswordAuthentication no', 'PasswordAuthentication yes')
        self.main.write_text(text)
        out = self.run_role(mode='observe')
        self.assertEqual(self.main.read_text(), text)
        self.assertIn('PasswordAuthentication', out)

    def test_unknown_mode_fails(self):
        self.run_role(mode='off', success=False)
        self.assertFalse((self.dropins / '00-lolice-auth.conf').exists())

    def test_check_mode_reports_pending_dropin_without_writing(self):
        cloud = self.cloud_init_yes()
        out = self.run_role(check=True)
        self.assertFalse((self.dropins / '00-lolice-auth.conf').exists())
        self.assertTrue(cloud.exists())
        self.assertIn('pending', out)

    def test_check_mode_fails_when_dropin_in_place_but_effective_differs(self):
        self.run_role()
        with self.main.open('a') as f:
            f.write('Match Address 192.0.2.0/24\n    PasswordAuthentication yes\n')
        self.run_role(check=True, success=False)

    # --- live flow with stubbed systemd / ssh ------------------------------------

    def test_live_apply_arms_timer_verifies_and_disarms(self):
        self.cloud_init_yes()
        self.run_role(live=True)
        calls = self.calls_text()
        self.assertRegex(calls, r'systemd-run .*--on-active=600 .*--unit=lolice-sshd-rollback-')
        self.assertIn('systemctl try-reload-or-restart ssh.service', calls)
        self.assertIn('sudo -n true', calls)
        self.assertIn('PreferredAuthentications=none', calls)
        self.assertRegex(calls, r'systemctl stop lolice-sshd-rollback-\S+\.timer')
        # Order: timer armed before the reload; disarmed after the last probe.
        self.assertLess(calls.index('systemd-run'), calls.index('try-reload-or-restart'))
        self.assertLess(calls.rindex('PreferredAuthentications=none'), calls.index('systemctl stop'))
        backups = list(self.backups.iterdir())
        self.assertEqual(len(backups), 1)
        self.assertTrue((backups[0] / 'sshd_config').exists())
        self.assertTrue((backups[0] / 'sshd_config.d' / '50-cloud-init.conf').exists())
        self.assertTrue((backups[0] / 'rollback.sh').exists())
        self.assertEqual(self.effective()['passwordauthentication'], 'no')

    def test_live_second_run_does_not_touch_sshd(self):
        self.cloud_init_yes()
        self.run_role(live=True)
        self.calls.unlink()
        self.run_role(live=True)
        calls = self.calls_text()
        self.assertNotIn('systemd-run', calls)
        self.assertNotIn('try-reload-or-restart', calls)

    def test_live_probe_offering_password_rolls_back_immediately(self):
        cloud = self.cloud_init_yes()
        self.probe_reply.write_text('boxp@192.0.2.10: Permission denied (publickey,password).\n')
        out = self.run_role(live=True, success=False)
        self.assertIn('publickey', out)
        # Restored from the backup by rollback.sh, timer removed.
        self.assertFalse((self.dropins / '00-lolice-auth.conf').exists())
        self.assertTrue(cloud.exists())
        self.assertEqual(self.effective()['passwordauthentication'], 'yes')
        self.assertRegex(self.calls_text(), r'systemctl stop lolice-sshd-rollback-\S+\.timer')

    def test_live_main_file_drift_alone_is_applied_under_the_timer(self):
        self.run_role(live=True)
        self.calls.unlink()
        self.main.write_text(self.main.read_text().replace('PasswordAuthentication no', 'PasswordAuthentication yes'))
        self.run_role(live=True)
        calls = self.calls_text()
        self.assertIn('PasswordAuthentication no\n', self.main.read_text())
        self.assertNotIn('PasswordAuthentication yes', self.main.read_text())
        self.assertRegex(calls, r'systemd-run .*--unit=lolice-sshd-rollback-')
        self.assertLess(calls.index('systemd-run'), calls.index('try-reload-or-restart'))
        self.assertRegex(calls, r'systemctl stop lolice-sshd-rollback-\S+\.timer')
        backups = sorted(self.backups.iterdir())
        self.assertIn('PasswordAuthentication yes', (backups[-1] / 'sshd_config').read_text())

    def test_live_elapsed_rollback_timer_is_not_reported_as_success(self):
        cloud = self.cloud_init_yes()
        (self.tmp / 'timer-state').write_text('elapsed\n')
        out = self.run_role(live=True, success=False)
        self.assertIn('rollback', out)
        self.assertFalse((self.dropins / '00-lolice-auth.conf').exists())
        self.assertTrue(cloud.exists())
        self.assertEqual(self.effective()['passwordauthentication'], 'yes')

    def test_live_rollback_firing_just_before_the_stop_is_not_success(self):
        # spec 7.2: SubState was still waiting, then the timer fired before the stop.
        cloud = self.cloud_init_yes()
        (self.tmp / 'fire-on-stop').write_text('')
        out = self.run_role(live=True, success=False)
        self.assertIn('fired', out)
        self.assertFalse((self.dropins / '00-lolice-auth.conf').exists())
        self.assertTrue(cloud.exists())
        self.assertEqual(self.effective()['passwordauthentication'], 'yes')

    def test_live_rollback_service_running_at_the_stop_is_not_success(self):
        cloud = self.cloud_init_yes()
        (self.tmp / 'service-state').write_text('activating\n')
        out = self.run_role(live=True, success=False)
        self.assertIn('activating', out)
        self.assertFalse((self.dropins / '00-lolice-auth.conf').exists())
        self.assertTrue(cloud.exists())
        self.assertEqual(self.effective()['passwordauthentication'], 'yes')

    def test_live_refuses_when_previous_rollback_timer_is_pending(self):
        cloud = self.cloud_init_yes()
        (self.tmp / 'units').write_text('lolice-sshd-rollback-20261209T000000Z.timer loaded active waiting\n')
        out = self.run_role(live=True, success=False)
        self.assertIn('lolice-sshd-rollback', out)
        self.assertFalse((self.dropins / '00-lolice-auth.conf').exists())
        self.assertTrue(cloud.exists())
        self.assertNotIn('systemd-run', self.calls_text())


class SshAuthPlaybookWiringTest(unittest.TestCase):
    """spec 7.1: live / effective checks follow chroot_build or ansible_facts.is_chroot,
    never whether /proc/1/root is a symlink (it always is on a real host)."""

    def render(self, playbook, extra=()):
        import yaml
        root = Path(__file__).resolve().parents[1]
        plays = yaml.safe_load((root / "playbooks" / playbook).read_text())

        def find(node):
            if isinstance(node, dict):
                role = node.get("ansible.builtin.import_role") or {}
                if isinstance(role, dict) and role.get("name") == "ssh_auth":
                    return node.get("vars", {})
                for value in node.values():
                    hit = find(value)
                    if hit is not None:
                        return hit
            if isinstance(node, list):
                for value in node:
                    hit = find(value)
                    if hit is not None:
                        return hit
            return None

        role_vars = find(plays)
        # The play's own chroot detection, run on this (real, non-chroot) host.
        detect = [task for play in plays for key in ("pre_tasks", "tasks") for task in play.get(key) or []
                  if task.get("name") in ("Check if running in chroot environment", "Detect chroot environment")]
        self.assertEqual(len(detect), 2, playbook)
        # Non-root CI runners may not stat /proc/1/root (the plays run with become);
        # /proc/self/root is the same kind of procfs symlink and is readable.
        for task in detect:
            stat = task.get("ansible.builtin.stat")
            if stat:
                stat["path"] = stat["path"].replace("/proc/1/root", "/proc/self/root")
        self.assertIsNotNone(role_vars, playbook)
        with tempfile.TemporaryDirectory() as tmp:
            pb = Path(tmp) / "wiring.yml"
            pb.write_text(yaml.safe_dump([{
                "hosts": "localhost", "connection": "local", "gather_facts": True,
                "vars": {"probe_live": role_vars["ssh_auth_live"],
                         "probe_check": role_vars["ssh_auth_effective_check"]},
                "tasks": [
                    *detect,
                    {"ansible.builtin.debug": {"msg": "LIVE={{ probe_live | bool }} CHECK={{ probe_check | bool }}"}},
                ],
            }]))
            env = dict(os.environ, ANSIBLE_CONFIG=str(Path(tmp) / "none.cfg"))
            result = subprocess.run(["ansible-playbook", "-i", "localhost,", str(pb), *extra],
                                    env=env, text=True, capture_output=True)
        out = result.stdout + result.stderr
        self.assertEqual(result.returncode, 0, out)
        return out

    def test_control_plane_real_node_runs_live_and_effective_checks(self):
        self.assertIn("LIVE=True CHECK=True", self.render("control-plane.yml"))

    def test_control_plane_chroot_build_only_writes(self):
        self.assertIn("LIVE=False CHECK=False", self.render("control-plane.yml", ("-e", "chroot_build=true")))

    def test_worker_real_node_runs_live_and_effective_checks(self):
        self.assertIn("LIVE=True CHECK=True", self.render("worker-image.yml"))

    def test_worker_chroot_build_only_writes(self):
        self.assertIn("LIVE=False CHECK=False", self.render("worker-image.yml", ("-e", "chroot_build=true")))


if __name__ == '__main__':
    unittest.main()
