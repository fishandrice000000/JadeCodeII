"""库存余额和拒绝记录的 CSV 导出入口。"""

from .replay import ReplayResult


def render_stock(result: ReplayResult) -> str:
    """生成库存余额 CSV。"""
    raise NotImplementedError


def render_rejections(result: ReplayResult) -> str:
    """生成拒绝记录 CSV。"""
    raise NotImplementedError
