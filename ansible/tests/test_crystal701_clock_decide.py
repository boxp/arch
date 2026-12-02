"""BOXP-906: crystal701_clock timer decision table (spec §6.2, expected values from the spec examples)."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]

# (D, S, M, R, U, E) -> (timer, create_marker)  — Obsidian crystal701-clock-spec.md §6.2 例
# U = timer unit was already installed before this apply, E = timer was enabled AND active before this apply.
CASES = [
    ('enabled', False, True, '', True, True, 'enabled', False),
    ('enabled', False, True, '', False, False, 'enabled', False),
    ('enabled', False, False, '', False, False, 'stopped', False),
    ('enabled', False, True, 'stopped', True, False, 'enabled', False),
    ('enabled', False, True, 'enabled', True, False, 'stopped', True),
    ('enabled', False, True, '', True, False, 'stopped', True),
    ('enabled', True, True, 'enabled', True, True, 'stopped', False),
    ('stopped', False, True, 'enabled', True, True, 'stopped', False),
    ('stopped', False, True, 'stopped', True, False, 'stopped', False),
    ('enabled', False, True, 'enabled', True, True, 'enabled', False),
]


class Crystal701DecideTest(unittest.TestCase):
    def decide(self, d, s, m, r, u, e):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / 'out.json'
            pb = Path(tmp) / 'pb.yml'
            pb.write_text(f'''---
- hosts: localhost
  connection: local
  gather_facts: false
  tasks:
    - ansible.builtin.include_role:
        name: crystal701_clock
        tasks_from: decide
      vars:
        crystal701_clock_timer: {d}
        crystal701_clock_in_stop_marker: {str(s).lower()}
        crystal701_clock_in_material: {str(m).lower()}
        crystal701_clock_in_record: "{r}"
        crystal701_clock_in_unit_present: {str(u).lower()}
        crystal701_clock_in_running_before: {str(e).lower()}
    - ansible.builtin.copy:
        content: "{{{{ crystal701_clock_decision | to_json }}}}"
        dest: {out}
        mode: "0600"
''')
            cfg = Path(tmp) / 'ansible.cfg'
            cfg.write_text('[defaults]\n')
            env = dict(os.environ, ANSIBLE_ROLES_PATH=str(ROOT / 'roles'), ANSIBLE_CONFIG=str(cfg))
            res = subprocess.run(['ansible-playbook', '-i', 'localhost,', str(pb)], env=env, text=True,
                                 capture_output=True, check=False)
            self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
            return json.loads(out.read_text())

    def test_spec_examples(self):
        for d, s, m, r, u, e, timer, marker in CASES:
            with self.subTest(D=d, S=s, M=m, R=r, U=u, E=e):
                got = self.decide(d, s, m, r, u, e)
                self.assertEqual(got['timer'], timer)
                self.assertEqual(str(got['create_marker']).lower() == 'true', marker)

    def test_rejects_unknown_desired_state(self):
        with self.assertRaises(AssertionError):
            self.decide('on', False, True, '', False, True)


if __name__ == '__main__':
    unittest.main()
