"""解析结算流水。"""

import csv
from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from io import StringIO


@dataclass(frozen=True)
class Event:
    event_id: str
    kind: str
    order_id: str
    occurred_at: datetime
    amount: Decimal


def read_events(text: str) -> list[Event]:
    """按 CSV 顺序返回解析后的流水。"""
    return [Event(row["event_id"], row["kind"], row["order_id"],
                  datetime.fromisoformat(row["occurred_at"]), Decimal(row["amount"]))
            for row in csv.DictReader(StringIO(text))]
