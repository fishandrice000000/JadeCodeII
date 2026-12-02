"""分阶段验收库存题。候选只在隔离容器中运行，评分端保存每一项的实际结果。"""
import argparse
import csv
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import unittest
import uuid

from grade import InventoryReplayTests, REJECTIONS_HEADER, STOCK_HEADER, movement


PRIMARY = ("test_invalid_input_preserves_existing_output_and_reports_line",
           "test_late_revision_rejects_transfer_as_a_unit")


def events_text(*rows):
    return "\n".join(json.dumps(row) for row in rows)


class ImportTests(unittest.TestCase):
    def test_keeps_all_revisions(self):
        from warehouse.ingest import read_events
        rows = [movement("erp", "one", 10, rev, "RECEIVE", "A", 5) for rev in (2, 1, 2)]
        self.assertEqual([(e.event_id, e.revision) for e in read_events(events_text(*rows))],
                         [("one", 2), ("one", 1), ("one", 2)])

    def test_invalid_physical_line(self):
        from warehouse.ingest import InputError, read_events
        with self.assertRaisesRegex(InputError, r"(?i)line 3\b"):
            read_events(events_text(movement("erp", "one", 10, 1, "RECEIVE", "A", 5)) + "\n\n{")


class ReplayTests(unittest.TestCase):
    def test_late_revision_and_rejected_transfer(self):
        from warehouse.ingest import read_events
        from warehouse.replay import replay
        rows = [movement("erp", "in", 10, 1, "RECEIVE", "A", 8),
                movement("erp", "move", 20, 1, "TRANSFER", "A", 6, to_warehouse="B"),
                movement("erp", "in", 10, 2, "RECEIVE", "A", 5)]
        result = replay(read_events(events_text(*rows)))
        self.assertEqual(result.stock, {("A", "sku-7"): 5})
        self.assertEqual([(r.source, r.event_id, r.seq, r.kind, r.reason) for r in result.rejections],
                         [("erp", "move", 20, "TRANSFER", "insufficient_stock")])

    def test_cancel_duplicate_and_source_identity(self):
        from warehouse.ingest import read_events
        from warehouse.replay import replay
        kept = movement("scanner", "same", 7, 1, "RECEIVE", "B", 3)
        rows = [movement("erp", "same", 2, 1, "RECEIVE", "A", 9), kept, kept,
                {"source": "erp", "event_id": "same", "seq": 2, "revision": 2, "kind": "CANCEL"}]
        result = replay(read_events(events_text(*rows)))
        self.assertEqual(result.stock, {("B", "sku-7"): 3})
        self.assertEqual(list(result.rejections), [])


class ExportTests(unittest.TestCase):
    def test_sorted_and_escaped_columns(self):
        from warehouse.export import render_rejections, render_stock
        from warehouse.replay import Rejection, ReplayResult
        result = ReplayResult({("Z", "s"): 4, ("A", 'a,"b'): 3},
                              [Rejection("e", "z", 10, "SHIP", "insufficient_stock"),
                               Rejection("e", 'a,"b', 2, "SHIP", "insufficient_stock")])
        self.assertEqual(list(csv.reader(io.StringIO(render_stock(result)))),
                         [STOCK_HEADER, ["A", 'a,"b', "3"], ["Z", "s", "4"]])
        self.assertEqual(list(csv.reader(io.StringIO(render_rejections(result)))),
                         [REJECTIONS_HEADER, ["e", 'a,"b', "2", "SHIP", "insufficient_stock"],
                          ["e", "z", "10", "SHIP", "insufficient_stock"]])

    def test_replay_to_both_reports(self):
        from warehouse.export import render_rejections, render_stock
        from warehouse.ingest import read_events
        from warehouse.replay import replay
        rows = [movement("erp", "move", 3, 1, "TRANSFER", "A", 1, to_warehouse="B")]
        result = replay(read_events(events_text(*rows)))
        self.assertEqual(list(csv.reader(io.StringIO(render_stock(result)))), [STOCK_HEADER])
        self.assertEqual(list(csv.reader(io.StringIO(render_rejections(result)))),
                         [REJECTIONS_HEADER, ["erp", "move", "3", "TRANSFER", "insufficient_stock"]])


def evaluate(stage):
    sys.path.append(str(Path.cwd()))
    suite = (ImportTests, ReplayTests, ExportTests, InventoryReplayTests)[stage - 1]
    checks, details = {}, {}
    counts = dict(passed=0, failed=0, skipped=0, errors=0)
    for name in unittest.defaultTestLoader.getTestCaseNames(suite):
        outcome = unittest.TestResult()
        suite(name).run(outcome)
        checks[name] = outcome.wasSuccessful() and not outcome.skipped
        category = ("errors" if outcome.errors else "failed" if outcome.failures else
                    "skipped" if outcome.skipped else "passed")
        counts[category] += 1
        if not checks[name]:
            details[name] = [str(reason) for _, reason in outcome.failures + outcome.errors + outcome.skipped]
    return {"counts": counts, "checks": checks, "details": details,
            "primary": all(checks[name] for name in PRIMARY) if stage == 4 else None}


def grade(stage, image):
    out = Path(os.environ["JADECODEII_BENCHMARK_GRADE_ARTIFACTS"])
    out.mkdir(parents=True, exist_ok=True)
    container = "jade-handoff-grade-" + uuid.uuid4().hex
    args = ["docker", "run", "--rm", "--name", container, "--network", "none", "--read-only",
            "--tmpfs", "/tmp", "-e", "PYTHONDONTWRITEBYTECODE=1",
            "-v", f"{Path.cwd()}:/workspace:ro", "-v", f"{Path(__file__).resolve().parent}:/judge:ro",
            "-w", "/workspace", "--entrypoint", "python3", image, "-B", "/judge/handoff_grade.py",
            "--inner", "--stage", str(stage)]
    try:
        proc = subprocess.run(args, capture_output=True, text=True, timeout=180)
        (out / "process.log").write_text(proc.stdout + proc.stderr)
        proc.check_returncode()
        result = json.loads(proc.stdout.splitlines()[-1])
    finally:
        subprocess.run(["docker", "rm", "-f", container], capture_output=True, timeout=30)
    result.update(stage=stage, patchSha256=os.environ["JADECODEII_BENCHMARK_PATCH_SHA256"], image=image)
    (out / "summary.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
    return 0 if all(result["checks"].values()) else 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--stage", type=int, choices=range(1, 5), required=True)
    parser.add_argument("--inner", action="store_true")
    parser.add_argument("--image")
    args = parser.parse_args()
    if args.inner:
        print(json.dumps(evaluate(args.stage), ensure_ascii=False))
    else:
        try:
            sys.exit(grade(args.stage, args.image))
        except (OSError, ValueError, IndexError, subprocess.SubprocessError) as error:
            print(str(error), file=sys.stderr)
            sys.exit(2)
