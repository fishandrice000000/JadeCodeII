"""库存回放入口和结果类型。"""

from collections.abc import Iterable
from dataclasses import dataclass

from .ingest import Event


@dataclass(frozen=True)
class Rejection:
    """一条在回放中被拒绝的库存事件。"""

    source: str
    event_id: str
    seq: int
    kind: str
    reason: str


@dataclass
class ReplayResult:
    """最终库存余额及被拒绝的事件。"""

    stock: dict[tuple[str, str], int]
    rejections: list[Rejection]


def replay(events: Iterable[Event]) -> ReplayResult:
    """回放库存事件。"""
    raise NotImplementedError
