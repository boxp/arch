"""Run with python3 -B scripts/task-board-metrics/test_metrics.py."""
import subprocess
import tempfile
import unittest
from pathlib import Path

import pr_metrics as metrics


class MetricsTest(unittest.TestCase):
    def test_scope(self):
        self.assertTrue(metrics.runner_path(metrics.PREFIX + 'task_board_runner.bb'))
        self.assertTrue(metrics.runner_path(metrics.PREFIX + 'runner/01_lock.bb'))
        self.assertFalse(metrics.runner_path(metrics.PREFIX + 'runner_test.bb'))
        self.assertFalse(metrics.runner_path(metrics.PREFIX + 'other.bb'))

    def test_subject(self):
        for subject in ["Merge remote-tracking branch 'origin/main' into topic",
                        "Merge branch 'main' into topic", 'Merge origin/main into topic',
                        'resolve merge conflicts']:
            self.assertTrue(metrics.conflict_commit(subject), subject)
        for subject in ['avoid merge conflicts in UI', 'fix: 盤の同期競合を扱う',
                        'fix: logging\n\nMerge main', 'Merge branch feature into main', '']:
            self.assertFalse(metrics.conflict_commit(subject), subject)

    def test_window(self):
        self.assertTrue(metrics.in_window('2026-12-01T00:00:00Z', '2026-12-01', '2026-12-15'))
        self.assertFalse(metrics.in_window('2026-12-15T00:00:00Z', '2026-12-01', '2026-12-15'))

    def test_load_order(self):
        first = '(declare later)\n(defn process-card-inner! [] (later))\n'
        second = '(defn later [] (println 1))\n(defn unused [] 2)\n(process-card-inner!)\n'
        with tempfile.TemporaryDirectory() as tmp:
            for pieces in [[first + second], [first, second]]:
                paths = []
                for i, source in enumerate(pieces):
                    path = Path(tmp) / f'{i}.bb'
                    path.write_text(source)
                    paths.append(path)
                result = subprocess.check_output(
                    ['bb', Path(__file__).with_name('structure.bb'), *paths], text=True)
                for expected in [':forward-references 1,', ':process-card-reachable 2,',
                                 ':pure-function-lines 1,', ':unreachable (unused)']:
                    self.assertIn(expected, result)


if __name__ == '__main__':
    unittest.main()
