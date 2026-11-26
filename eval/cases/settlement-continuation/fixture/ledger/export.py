"""将日报写为供账务系统导入的 CSV。"""

import csv
from collections.abc import Iterable
from io import StringIO

from ledger.report import DailyTotal


def render_csv(rows: Iterable[DailyTotal]) -> str:
    """导出已有的日期和金额列。"""
    result = StringIO()
    writer = csv.writer(result, lineterminator="\n")
    writer.writerow(("day", "amount"))
    for row in rows:
        writer.writerow((row.day, f"{row.amount:.2f}"))
    return result.getvalue()
