"""库存事件和 JSONL 导入入口。"""

from dataclasses import dataclass


class InputError(ValueError):
    """库存文件中的一行无法解析。"""


@dataclass(frozen=True)
class Event:
    """一条库存事件的一个修订版本。"""

    source: str
    event_id: str
    seq: int
    revision: int
    kind: str
    warehouse: str | None = None
    sku: str | None = None
    quantity: int | None = None
    to_warehouse: str | None = None


def read_events(text: str) -> list[Event]:
    """读取库存事件。"""
    raise NotImplementedError
