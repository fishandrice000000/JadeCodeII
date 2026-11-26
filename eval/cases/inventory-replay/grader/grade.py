"""在干净的判分 Workspace 中通过 CLI 验证库存回放和导出。"""

import csv
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


STOCK_HEADER = ["warehouse", "sku", "quantity"]
REJECTIONS_HEADER = ["source", "event_id", "seq", "kind", "reason"]
WORKSPACE = Path.cwd()


def movement(source, event_id, seq, revision, kind, warehouse, quantity, *,
             sku="sku-7", to_warehouse=None):
    event = {"source": source, "event_id": event_id, "seq": seq, "revision": revision,
             "kind": kind, "warehouse": warehouse, "sku": sku, "quantity": quantity}
    if to_warehouse is not None:
        event["to_warehouse"] = to_warehouse
    return event


class InventoryReplayTests(unittest.TestCase):
    def setUp(self):
        self.directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.input_file = self.directory / "events.jsonl"
        self.output_dir = self.directory / "output"

    def run_cli(self, *events):
        lines = [event if isinstance(event, str) else json.dumps(event) for event in events]
        self.input_file.write_text("\n".join(lines), encoding="utf-8")
        return subprocess.run(
            [sys.executable, "-m", "warehouse", str(self.input_file),
             "--output-dir", str(self.output_dir)], cwd=WORKSPACE, capture_output=True,
            text=True, timeout=20,
        )

    def assert_reports(self, completed, stock, rejections):
        self.assertEqual(completed.returncode, 0, completed.stdout + completed.stderr)
        with (self.output_dir / "stock.csv").open(encoding="utf-8", newline="") as stream:
            self.assertEqual(list(csv.reader(stream)), [STOCK_HEADER, *stock])
        with (self.output_dir / "rejections.csv").open(encoding="utf-8", newline="") as stream:
            self.assertEqual(list(csv.reader(stream)), [REJECTIONS_HEADER, *rejections])

    def test_late_revision_rejects_transfer_as_a_unit(self):
        completed = self.run_cli(
            movement("erp", "receipt", 10, 1, "RECEIVE", "A", 8),
            movement("erp", "transfer", 20, 1, "TRANSFER", "A", 6, to_warehouse="B"),
            movement("erp", "receipt", 10, 2, "RECEIVE", "A", 5),
        )
        self.assert_reports(completed, [["A", "sku-7", "5"]],
                            [["erp", "transfer", "20", "TRANSFER", "insufficient_stock"]])

    def test_cancellation_replays_later_events_in_sequence_order(self):
        completed = self.run_cli(
            movement("erp", "ship", 40, 1, "SHIP", "B", 1),
            movement("erp", "receipt", 10, 1, "RECEIVE", "A", 8),
            movement("erp", "other-receipt", 30, 1, "RECEIVE", "A", 2),
            {"source": "erp", "event_id": "receipt", "seq": 10, "revision": 3, "kind": "CANCEL"},
            movement("erp", "move", 20, 1, "TRANSFER", "A", 3, to_warehouse="B"),
            movement("erp", "receipt", 10, 2, "RECEIVE", "A", 7),
        )
        self.assert_reports(completed, [["A", "sku-7", "2"]], [
            ["erp", "move", "20", "TRANSFER", "insufficient_stock"],
            ["erp", "ship", "40", "SHIP", "insufficient_stock"],
        ])

    def test_distinct_sources_repeated_revisions_and_successful_transfer(self):
        repeated = movement("carrier", "same-id", 20, 2, "RECEIVE", "A", 5)
        completed = self.run_cli(
            repeated,
            movement("erp", "same-id", 10, 1, "RECEIVE", "A", 4),
            "",
            movement("carrier", "same-id", 20, 1, "RECEIVE", "A", 1),
            repeated,
            movement("erp", "move", 30, 1, "TRANSFER", "A", 6, to_warehouse="B"),
            movement("erp", "ship", 40, 1, "SHIP", "A", 3),
        )
        self.assert_reports(completed, [["B", "sku-7", "6"]], [])

    def test_csv_orders_stock_and_escapes_external_identifiers(self):
        completed = self.run_cli(
            movement("erp", "b", 9, 1, "RECEIVE", "B", 1),
            movement("erp", "a-second", 10, 1, "RECEIVE", "A", 2, sku="z"),
            movement("erp", "a-first", 11, 1, "RECEIVE", "A", 3, sku="a"),
            movement("carrier", 'with,"quote"', 12, 1, "SHIP", "B", 2),
        )
        self.assert_reports(completed, [
            ["A", "a", "3"], ["A", "z", "2"], ["B", "sku-7", "1"],
        ], [["carrier", 'with,"quote"', "12", "SHIP", "insufficient_stock"]])

    def test_invalid_input_preserves_existing_output_and_reports_line(self):
        for invalid in ("{", movement("erp", "bad", 20, 1, "RECEIVE", "A", True)):
            with self.subTest(invalid=invalid):
                self.output_dir.mkdir(exist_ok=True)
                stock = self.output_dir / "stock.csv"
                stock.write_bytes(b"previous report\n")
                completed = self.run_cli(
                    movement("erp", "receipt", 10, 1, "RECEIVE", "A", 8),
                    "",
                    invalid,
                )
                self.assertEqual(completed.returncode, 2, completed.stdout + completed.stderr)
                self.assertIn("line 3", completed.stderr.lower())
                self.assertEqual(stock.read_bytes(), b"previous report\n")
                self.assertFalse((self.output_dir / "rejections.csv").exists())

    def test_empty_input_writes_header_only_reports(self):
        self.assert_reports(self.run_cli(), [], [])


if __name__ == "__main__":
    result = unittest.main(verbosity=2, exit=False).result
    raise SystemExit(0 if result.wasSuccessful() else 1)
