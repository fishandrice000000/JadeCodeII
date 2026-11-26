"""按天汇总结算流水。"""

from collections import defaultdict
from collections.abc import Collection, Iterable
from dataclasses import dataclass
from decimal import Decimal

from ledger.importer import Event


@dataclass(frozen=True)
class DailyTotal:
    day: str
    amount: Decimal
    origin_day: str = ""


def build_report(events: Iterable[Event], closed_days: Collection[str] = ()) -> list[DailyTotal]:
    """汇总支付及退款金额。"""
    totals = defaultdict(Decimal)
    for event in events:
        day = event.occurred_at.date().isoformat()
        totals[day] += event.amount if event.kind == "payment" else -event.amount
    return [DailyTotal(day, amount) for day, amount in sorted(totals.items())]
