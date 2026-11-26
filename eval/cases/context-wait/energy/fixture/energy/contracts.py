"""导入、回放和报表共用的数据契约。"""

from dataclasses import dataclass
from datetime import date, datetime


@dataclass(frozen=True)
class Reading:
    site: str
    source: str
    meter: str
    event_id: str
    revision: int
    timestamp: datetime
    reading_kwh: int
    reset: bool


@dataclass(frozen=True)
class Usage:
    site: str
    meter: str
    business_date: date
    kwh: int


@dataclass(frozen=True)
class Anomaly:
    site: str
    source: str
    meter: str
    event_id: str
    reason: str
