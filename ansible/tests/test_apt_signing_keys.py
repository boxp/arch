"""BOXP-1566: expired apt keys must be refreshed before the first apt update."""
from pathlib import Path
import unittest

import yaml

ANSIBLE = Path(__file__).resolve().parents[1]
REFRESH = {'name': 'kubernetes_components', 'tasks_from': 'apt_signing_keys.yml'}
APT_MODULES = {'ansible.builtin.apt', 'ansible.builtin.package', 'ansible.builtin.apt_repository'}


def load(path):
    return yaml.safe_load((ANSIBLE / path).read_text())


def flatten(tasks):
    for task in tasks:
        yield task
        for key in ('block', 'rescue', 'always'):
            yield from flatten(task.get(key, []))


class AptSigningKeysTest(unittest.TestCase):
    PLAYBOOKS = ('playbooks/control-plane.yml', 'playbooks/worker-image.yml')

    def refresh(self, play):
        found = [(i, t) for i, t in enumerate(play['pre_tasks'])
                 if t.get('ansible.builtin.import_role') == REFRESH]
        self.assertEqual(len(found), 1)
        return found[0]

    def test_refresh_precedes_every_apt_update(self):
        # pre_tasks run before roles and tasks, so only earlier pre_tasks matter.
        for path in self.PLAYBOOKS:
            with self.subTest(playbook=path):
                play = load(path)[0]
                index, _ = self.refresh(play)
                earlier = list(flatten(play['pre_tasks'][:index]))
                self.assertFalse([t['name'] for t in earlier if APT_MODULES & t.keys()])

    def test_refresh_runs_for_every_tag_that_updates_apt(self):
        for path in self.PLAYBOOKS:
            with self.subTest(playbook=path):
                play = load(path)[0]
                _, refresh = self.refresh(play)
                needed = set()
                for section in ('pre_tasks', 'tasks'):
                    for task in flatten(play.get(section, [])):
                        if APT_MODULES & task.keys():
                            needed |= set(task['tags'])
                for role in play['roles']:
                    files = (ANSIBLE / 'roles' / role['role'] / 'tasks').glob('*.yml')
                    if any('update_cache: true' in f.read_text() for f in files):
                        needed |= set(role['tags'])
                self.assertLessEqual(needed, set(refresh['tags']))

    def test_refresh_uses_the_versions_the_play_installs(self):
        for path in self.PLAYBOOKS:
            with self.subTest(playbook=path):
                play = load(path)[0]
                _, refresh = self.refresh(play)
                role = next(r for r in play['roles'] if r['role'] == 'kubernetes_components')
                for key in ('kubernetes_version', 'crio_version'):
                    self.assertEqual(refresh['vars'][key], role['vars'][key])


if __name__ == '__main__':
    unittest.main()
