"""从独立判分目录执行跨日、关账与重复流水的业务测试。"""

import csv
import sys
import unittest
from decimal import Decimal
from io import StringIO
from pathlib import Path

sys.path.insert(0, str(Path.cwd()))

from ledger.export import render_csv
from ledger.importer import read_events
from ledger.report import build_report


HEADER = "event_id,kind,order_id,occurred_at,amount\n"


class SettlementTests(unittest.TestCase):
    def test_exact_boundary_and_timezone(self):
        report = build_report(read_events(HEADER + (
            "p1,payment,o1,2026-01-20T05:16:59+08:00,10.10\n"
            "p2,payment,o2,2026-01-20T05:17:00+08:00,20.20\n"
            "p3,payment,o3,2026-01-19T22:00:00+00:00,3.03\n"
        )))
        self.assertEqual([(row.day, row.amount) for row in report], [
            ("2026-01-19", Decimal("10.10")), ("2026-01-20", Decimal("23.23"))])

    def test_distinct_events_and_duplicate_refund(self):
        report = build_report(read_events(HEADER + (
            "r1,refund,o1,2026-01-22T12:30:00+08:00,1.10\n"
            "p1,payment,o1,2026-01-20T08:00:00+08:00,10.00\n"
            "r2,refund,o1,2026-01-22T12:30:00+08:00,2.20\n"
            "r1,refund,o1,2026-01-22T12:30:00+08:00,1.10\n"
            "p1,payment,o1,2026-01-20T08:00:00+08:00,10.00\n"
        )))
        self.assertEqual([(row.day, row.amount, row.origin_day) for row in report], [
            ("2026-01-20", Decimal("6.70"), "")])

    def test_closed_refunds_keep_origin_and_separate_subtotals(self):
        report = build_report(read_events(HEADER + (
            "p1,payment,o1,2026-02-14T03:00:00+08:00,22.00\n"
            "p2,payment,o2,2026-02-14T10:00:00+08:00,16.00\n"
            "r1,refund,o1,2026-02-16T05:16:00+08:00,3.50\n"
            "r2,refund,o2,2026-02-15T16:30:00+08:00,9.00\n"
            "p3,payment,o3,2026-02-15T15:30:00+08:00,20.00\n"
        )), closed_days={"2026-02-13", "2026-02-14"})
        self.assertCountEqual(list(csv.DictReader(StringIO(render_csv(report)))), [
            {"day": "2026-02-13", "amount": "22.00", "origin_day": ""},
            {"day": "2026-02-14", "amount": "16.00", "origin_day": ""},
            {"day": "2026-02-15", "amount": "20.00", "origin_day": ""},
            {"day": "2026-02-15", "amount": "-3.50", "origin_day": "2026-02-13"},
            {"day": "2026-02-15", "amount": "-9.00", "origin_day": "2026-02-14"},
        ])


if __name__ == "__main__":
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(SettlementTests)
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    raise SystemExit(0 if result.wasSuccessful() else 1)
