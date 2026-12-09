import json
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

from importlib.util import module_from_spec, spec_from_file_location

ROOT = Path(__file__).resolve().parents[1]
spec = spec_from_file_location("aggregate_ansible_plan", ROOT / ".github/scripts/aggregate_ansible_plan.py")
aggregate_module = module_from_spec(spec)
spec.loader.exec_module(aggregate_module)


def plan(node="shanghai-1", playbook="control-plane", **overrides):
    value = {
        "node": node, "playbook": playbook, "has_changes": False,
        "stats": {}, "changed_tasks": [], "failed_tasks": [],
    }
    value.update(overrides)
    return value


class AggregationTests(unittest.TestCase):
    def aggregate(self, records, expected=("shanghai-1",), results=None):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            inputs = list(records)
            existing_status = {r.get("node") for r in inputs if "job_status" in r}
            inputs.extend({"node": node, "job_status": "success"} for node in expected if node not in existing_status)
            for index, record in enumerate(inputs):
                suffix = "-status.json" if "job_status" in record else ".fmt.json"
                (path / f"record-{index}{suffix}").write_text(json.dumps(record))
            return aggregate_module.aggregate(path, list(expected), results or {"plan": "success"})

    def test_repeated_processing_and_duplicate_artifacts_are_idempotent(self):
        result = self.aggregate([plan(), plan()], results={"plan": "success"})
        again = self.aggregate([plan(), plan(), plan()], results={"plan": "success"})
        self.assertEqual(len(result["plans"]), 1)
        self.assertEqual(result, again)
        self.assertFalse(result["has_changes"])

    def test_missing_node_never_reports_no_changes(self):
        result = self.aggregate([], expected=("shanghai-1", "golyat-4"))
        self.assertTrue(result["has_changes"])
        self.assertTrue(any(p["status"] == "missing" for p in result["plans"]))

    def test_task_failure_and_job_failure_never_report_no_changes(self):
        failed = plan(failed_tasks=[{"name": "broken"}])
        result = self.aggregate([failed], results={"plan": "failure"})
        self.assertTrue(result["has_changes"])
        self.assertEqual(result["plans"][0]["status"], "failed")
        stat_failure = self.aggregate([plan(stats={"host": {"failures": 1, "unreachable": 0}})])
        self.assertTrue(stat_failure["has_changes"])
        self.assertEqual(stat_failure["plans"][0]["status"], "failed")

    def test_skip_is_reported_as_attention_not_clean(self):
        result = self.aggregate([plan(playbook="cp-memory-headroom")])
        self.assertTrue(result["has_changes"])
        self.assertEqual(result["plans"][0]["status"], "skipped")

    def test_unreachable_skip_preserves_skip_reason(self):
        result = self.aggregate([plan(playbook="ssh-connectivity", stats={"shanghai-1": {"unreachable": 1}})])
        self.assertTrue(result["problems"])
        self.assertEqual(result["plans"][0]["status"], "skipped")

    def test_cp_plan_lock_skip_is_a_named_skip_not_a_missing_result(self):
        # BOXP-855 spec §5.1: lock 待ち超えは名前付き skip。必須結果の欠落ではなく skip 理由を出す。
        result = self.aggregate([plan(playbook="cp-plan-lock")])
        self.assertTrue(result["has_changes"])
        self.assertEqual(result["plans"][0]["status"], "skipped")
        self.assertIn("Plan skipped for shanghai-1: cp-plan-lock", result["problems"])
        self.assertFalse(any("Required" in p for p in result["problems"]))

    def test_all_nodes_and_node_specific_results_are_complete_once(self):
        nodes = ["shanghai-1", "shanghai-2", "shanghai-3", "golyat-4"]
        records = []
        for node in nodes:
            primary = "worker-image" if node == "golyat-4" else "control-plane"
            expected = [primary, f"node-{node}"]
            records.extend(plan(node, playbook) for playbook in expected)
            records.append({"node": node, "job_status": "success", "expected_playbooks": expected})
        result = self.aggregate(records, nodes, {"control-plane": "success", "worker": "success"})
        self.assertEqual(result["problems"], [])
        self.assertFalse(result["has_changes"])
        self.assertEqual(len(result["plans"]), 8)
        self.assertTrue(all(p["status"] == "complete" for p in result["plans"]))

    def test_cancelled_group_never_reports_clean(self):
        result = self.aggregate([plan()], results={"control-plane": "cancelled", "worker": "success"})
        self.assertTrue(result["has_changes"])
        self.assertIn("cancelled", " ".join(result["problems"]))

    def test_partial_node_result_is_not_clean(self):
        result = self.aggregate(
            [plan(), {"node": "shanghai-1", "job_status": "failure"}],
            results={"plan": "failure"},
        )
        self.assertTrue(result["has_changes"])
        self.assertEqual(result["plans"][0]["status"], "partial")

    def test_missing_required_playbook_is_partial(self):
        result = self.aggregate([])
        self.assertTrue(result["has_changes"])
        self.assertTrue(any("No plan artifact" in problem for problem in result["problems"]))

    def test_missing_node_specific_playbook_from_manifest_is_partial(self):
        result = self.aggregate([
            plan(),
            {"node": "shanghai-1", "job_status": "success",
             "expected_playbooks": ["control-plane", "node-shanghai-1"]},
        ])
        self.assertTrue(result["has_changes"])
        self.assertTrue(any(p["playbook"] == "node-shanghai-1" and p["status"] == "missing" for p in result["plans"]))

    def test_raw_ansible_json_is_not_treated_as_formatted_result(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / "raw.json").write_text(json.dumps(plan()))
            result = aggregate_module.aggregate(path, ["shanghai-1"], {"plan": "success"})
        self.assertTrue(result["has_changes"])
        self.assertEqual(result["plans"][0]["status"], "missing")

    def test_conflicting_duplicate_marks_incomplete(self):
        result = self.aggregate([plan(), plan(has_changes=True)])
        self.assertTrue(result["has_changes"])
        self.assertIn("Conflicting duplicate", " ".join(result["problems"]))


class WorkflowGraphTests(unittest.TestCase):
    @staticmethod
    def job_block(workflow, name):
        lines = workflow.splitlines()
        start = lines.index(f"  {name}:")
        end = next((i for i in range(start + 1, len(lines)) if re.match(r"^  [a-zA-Z0-9_-]+:$", lines[i])), len(lines))
        return "\n".join(lines[start:end])

    def test_control_plane_is_supervised_worker_is_independent_and_comment_waits_for_both(self):
        workflow = (ROOT / ".github/workflows/plan-ansible.yml").read_text()
        cp = self.job_block(workflow, "control-plane")
        worker = self.job_block(workflow, "worker")
        comment = self.job_block(workflow, "comment")
        # BOXP-855: CP 3台は1つの job の supervisor が動かす。上限は 1..3 (1 = 従来の直列)。
        self.assertIn("uses: ./.github/workflows/plan-ansible-control-plane.yml", cp)
        self.assertRegex(cp, r"max_parallel: '[123]'")
        self.assertIn("actions: read", cp)
        self.assertNotIn("needs:", cp)
        # BOXP-269 G1: golyat-1..4 を1台ずつ (fail-fast なし) Plan する。
        self.assertIn("node: [golyat-1, golyat-2, golyat-3, golyat-4]", worker)
        self.assertIn("max-parallel: 1", worker)
        self.assertIn("fail-fast: false", worker)
        self.assertIn("node: ${{ matrix.node }}", worker)
        self.assertIn("--expected-nodes shanghai-1 shanghai-2 shanghai-3 golyat-1 golyat-2 golyat-3 golyat-4", comment)
        self.assertNotIn("needs:", worker)
        self.assertIn("needs: [control-plane, worker]", comment)
        # BOXP-845: 置き換えられた (キャンセルされた) run はコメントを出さない。
        # job の失敗・timeout は workflow のキャンセルではないので、従来どおり集約してコメントする。
        self.assertIn("if: ${{ !cancelled() }}", comment)
        self.assertNotIn("always()", comment.split("steps:", 1)[0])
        self.assertIn("pattern: plan-*", comment)

    def test_superseded_run_of_same_pr_is_cancelled(self):
        workflow = (ROOT / ".github/workflows/plan-ansible.yml").read_text()
        header = workflow.split("\njobs:\n", 1)[0]
        self.assertIn("concurrency:", header)
        self.assertIn("group: ${{ github.workflow }}-${{ github.event.pull_request.number }}", header)
        self.assertIn("cancel-in-progress: true", header)
        # pull_request 以外のトリガーを足すと PR 番号が空になり、全 run が1つの group で取り消し合う。
        self.assertEqual(re.findall(r"^  ([a-z_]+):", header.split("on:", 1)[1].split("concurrency:", 1)[0], re.M), ["pull_request"])

    def test_shared_node_workflow_keeps_safety_guards_and_always_artifact(self):
        workflow = (ROOT / ".github/workflows/plan-ansible-node.yml").read_text()
        for expected in (
            "CP_PLAN_MIN_MEMAVAILABLE_MIB: '600'", "CP_PLAN_HEADROOM_WAIT_SECONDS: '300'",
            "CP_PLAN_HEADROOM_POLL_SECONDS: '30'", "--check --diff", "continue-on-error: true",
            "Record node job status", "if: always()", "actions/upload-artifact@",
            "expected_playbooks", "node-${NODE}",
        ):
            self.assertIn(expected, workflow)
        # BOXP-269 G1: 静的ネットワークは vars/worker_nodes.yml から解決する (全 golyat への -e 固定をしない)。
        self.assertNotIn("worker_static_network_interface=enp44s0", workflow)
        self.assertNotIn("worker_configure_static_network=true", workflow)


    def test_control_plane_workflow_keeps_safety_guards_and_always_artifact(self):
        workflow = (ROOT / ".github/workflows/plan-ansible-control-plane.yml").read_text()
        for expected in (
            "CP_PLAN_MIN_MEMAVAILABLE_MIB: '600'", "CP_PLAN_HEADROOM_WAIT_SECONDS: '300'",
            "CP_PLAN_HEADROOM_POLL_SECONDS: '30'", "ansible-plan-cp-supervisor.sh",
            "CP_PLAN_MAX_PARALLEL: ${{ inputs.max_parallel }}", "Record missing node status",
            "if: always()", "name: plan-control-planes", "expected_playbooks",
        ):
            self.assertIn(expected, workflow)
        node_script = (ROOT / ".github/scripts/ansible-plan-cp-node.sh").read_text()
        self.assertIn("--check --diff", node_script)
        self.assertIn("cp-memory-headroom", node_script)


class AnsibleExitTests(unittest.TestCase):
    def test_ansible_failures_fail_job_but_formatter_changes_do_not(self):
        workflow = (ROOT / ".github/workflows/plan-ansible-node.yml").read_text()
        function = workflow.split("          run_ansible() {", 1)[1].split('          if [[ "$NODE"', 1)[0]
        function = "run_ansible() {" + function
        for ansible_exit, formatter_exit, expected in [(0, 0, 0), (0, 2, 0), (2, 2, 2), (0, 1, 1), (0, 127, 1), (4, 0, 4)]:
            with self.subTest(ansible=ansible_exit, formatter=formatter_exit), tempfile.TemporaryDirectory() as directory:
                script = f'''set -e
mkdir plan_outputs
ansible-playbook() {{ echo '{{}}'; return {ansible_exit}; }}
ansible-plan-formatter() {{ cat; return {formatter_exit}; }}
{function}
run_ansible fake.yml shanghai-1 control-plane plan_outputs/result.fmt.json
'''
                result = subprocess.run(["bash", "-c", script], cwd=directory, capture_output=True, text=True)
                self.assertEqual(result.returncode, expected, result.stderr)
                if ansible_exit in (0, 2):
                    self.assertTrue((Path(directory) / "plan_outputs/result.fmt.json").exists())

    def test_cp_node_script_keeps_the_same_exit_rules(self):
        # BOXP-855: CP 用に切り出した run_ansible も node workflow と同じ終了コードの決まりを守る。
        script_path = ROOT / ".github/scripts/ansible-plan-cp-node.sh"
        for ansible_exit, formatter_exit, expected in [(0, 0, 0), (0, 2, 0), (2, 2, 2), (0, 1, 1), (4, 0, 4)]:
            with self.subTest(ansible=ansible_exit, formatter=formatter_exit), tempfile.TemporaryDirectory() as directory:
                d = Path(directory)
                (d / "ansible/.venv/bin").mkdir(parents=True)
                (d / "ansible/.venv/bin/activate").write_text("")
                (d / "ansible/playbooks").mkdir()
                bin_dir = d / "bin"
                bin_dir.mkdir()
                for name, body in {
                    "ssh": "echo 4000000",
                    "ansible-playbook": f"echo '{{}}'; exit {ansible_exit}",
                    "ansible-plan-formatter": f"cat; exit {formatter_exit}",
                }.items():
                    (bin_dir / name).write_text(f"#!/bin/sh\n{body}\n")
                    (bin_dir / name).chmod(0o755)
                env = {"PATH": f"{bin_dir}:/usr/bin:/bin", "CP_PLAN_OUTPUT_DIR": "ansible/plan_outputs"}
                result = subprocess.run(["bash", str(script_path), "shanghai-1"], cwd=directory,
                                        capture_output=True, text=True, env=env)
                self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
                if ansible_exit in (0, 2):
                    self.assertTrue((d / "ansible/plan_outputs/shanghai-1-control-plane.fmt.json").exists())

    def test_cp_node_script_skips_on_low_memory(self):
        script_path = ROOT / ".github/scripts/ansible-plan-cp-node.sh"
        with tempfile.TemporaryDirectory() as directory:
            d = Path(directory)
            bin_dir = d / "bin"
            bin_dir.mkdir()
            (bin_dir / "ssh").write_text("#!/bin/sh\necho 100000\n")
            (bin_dir / "ssh").chmod(0o755)
            env = {"PATH": f"{bin_dir}:/usr/bin:/bin", "CP_PLAN_OUTPUT_DIR": "out",
                   "CP_PLAN_HEADROOM_WAIT_SECONDS": "0"}
            result = subprocess.run(["bash", str(script_path), "shanghai-2"], cwd=directory,
                                    capture_output=True, text=True, env=env)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            record = json.loads((d / "out/shanghai-2-cp-memory-headroom.fmt.json").read_text())
            self.assertEqual(record["playbook"], "cp-memory-headroom")


if __name__ == "__main__":
    unittest.main()
