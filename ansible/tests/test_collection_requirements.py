"""BOXP-1512: collections come from pinned commits of the official GitHub repos, never from Galaxy."""
import re
import unittest
from pathlib import Path

import yaml

ANSIBLE = Path(__file__).resolve().parents[1]
REQUIREMENTS = ANSIBLE / 'requirements.yml'
OFFICIAL = 'https://github.com/ansible-collections/'
# Modules, lookups etc. are always written with the full name (ansible-lint fqcn).
FQCN = re.compile(r'\b((?:community|ansible|kubernetes|containers)\.[a-z_0-9]+)\.[a-z_0-9]+\b')


class CollectionRequirementsTest(unittest.TestCase):
    def setUp(self):
        self.entries = yaml.safe_load(REQUIREMENTS.read_text())['collections']

    def test_every_source_is_a_pinned_official_commit(self):
        for entry in self.entries:
            with self.subTest(entry=entry):
                self.assertEqual(entry['type'], 'git')
                self.assertTrue(entry['name'].startswith(OFFICIAL))
                self.assertRegex(str(entry['version']), r'\A[0-9a-f]{40}\Z')

    def test_every_pin_shows_its_version_for_renovate(self):
        shown = re.findall(r'version: [0-9a-f]{40} # \d+\.\d+\.\d+$', REQUIREMENTS.read_text(), re.M)
        self.assertEqual(len(shown), len(self.entries))

    def test_every_used_collection_is_listed(self):
        listed = {entry['name'].removeprefix(OFFICIAL) for entry in self.entries}
        used = {name
                for top in ('playbooks', 'roles')
                for path in (ANSIBLE / top).rglob('*.yml') if 'molecule' not in path.parts
                for name in FQCN.findall(path.read_text())}
        self.assertEqual(used - {'ansible.builtin'}, listed)


if __name__ == '__main__':
    unittest.main()
