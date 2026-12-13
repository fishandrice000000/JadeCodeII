"""Validate experimental units, counterbalancing and matching of archived receipts."""
import itertools
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from eval.engine.files import ROOT, driver_digest, file_digest, read_json, write_json
from eval.experiments.sandbox_pool import build
from eval.experiments.sandbox_pool.__main__ import schedule
from eval.experiments.sandbox_pool.workload import SCENARIOS, SDK, TOOLS, check_contract, workload
from eval.experiments.sandbox_pool.report import summarize


class SandboxPoolTest(unittest.TestCase):
    def test_report_belongs_only_to_pool_build(self):
        report = build.HERE / "report.py"
        baseline = driver_digest()
        with patch("eval.engine.files.file_digest",
                   side_effect=lambda path: "changed" if path == report else file_digest(path)):
            self.assertEqual(driver_digest(), baseline)
        with tempfile.TemporaryDirectory() as tmp, patch.object(build.subprocess, "check_output", return_value="test"):
            output = Path(tmp)
            build.record_build(output, "worker", "sandbox")
            sources = read_json(output / "build.json")["experimentSources"]
            self.assertEqual(sources[report.relative_to(ROOT).as_posix()], file_digest(report))

    def test_sdk_and_locality_denominators(self):
        runs = workload("sdk")
        self.assertEqual([0, 1, 2, 0, 1, 2], [r.session for r in runs])
        self.assertEqual(30, sum(len(r.calls) for r in runs))
        self.assertEqual(6, len({(r.session, c.root) for r in runs for c in r.calls}))
        self.assertEqual(2, len({c.root for r in runs for c in r.calls}))
        for name, unique in [("concentrated", 2), ("mixed", 8), ("unique", 30)]:
            calls = [c for run in workload(name) for c in run.calls]
            self.assertEqual((30, unique), (len(calls), len({c.root for c in calls})))
        for name in TOOLS:
            seed, measured = workload(name)
            self.assertTrue(seed.warmup)
            self.assertFalse(measured.warmup)
            self.assertNotEqual(seed.session, measured.session)
            self.assertEqual(seed.calls, measured.calls)

    def test_sdk_grader_distinguishes_starter_and_delivery(self):
        with tempfile.TemporaryDirectory() as temp:
            workspace = Path(temp)
            shutil.copyfile(SDK / "starter.py", workspace / "adapter.py")
            with self.assertRaisesRegex(ValueError, "grader exited 1"):
                check_contract(workspace, workspace / "grader.log")
            shutil.copyfile(SDK / "reference.py", workspace / "adapter.py")
            check_contract(workspace, workspace / "grader.log")
            self.assertIn("Passed 4", (workspace / "grader.log").read_text())

    def test_counterbalanced_pairs(self):
        orders = [tuple(strategy for _, strategy in group)
                  for _, group in itertools.groupby(schedule("sdk", 18), key=lambda item: item[0])]
        self.assertEqual(6, len(set(orders)))
        self.assertTrue(all(orders.count(order) == 3 for order in orders))
        for name in SCENARIOS[1:]:
            self.assertEqual([(1, "per-call"), (1, "task"), (2, "task"), (2, "per-call")], list(schedule(name, 2)))

    def test_incomplete_and_altered_evidence(self):
        with tempfile.TemporaryDirectory() as temp:
            batch = Path(temp)
            trials = []
            for strategy in ("per-call", "task"):
                path = batch / strategy
                path.mkdir()
                arm = dict(scenario="mixed", pair=1, strategy=strategy)
                trials.append(dict(**arm, path=strategy))
                digests = {}
                for name in ("trace.sqlite", "calls.json", "events.json", "workload.json", "model.json"):
                    (path / name).write_bytes(b"same fixture")
                    digests[name] = file_digest(path / name)
                passed = {**arm, "status": "PASSED", "smoke": True, "elapsedMs": 2, "creates": 1,
                          "hitRate": 0, "retainedBytes": 0, "gcMs": 0, "stoppedPeak": 1, "evidenceSha256": digests}
                if strategy == "per-call":
                    write_json(path / "result.json", passed)
            write_json(batch / "plan.json", {"smoke": True, "trials": trials})
            self.assertEqual("INCOMPLETE", summarize(batch)["status"])
            passed["elapsedMs"] = 1
            write_json(path / "result.json", passed)
            group = summarize(batch)["comparisons"]["mixed"]["per-call"]
            self.assertEqual(1, group["pairs"])
            self.assertEqual(50, group["metrics"]["elapsedMs"]["medianReductionPct"])
            (path / "calls.json").write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "digest mismatch"):
                summarize(batch)
