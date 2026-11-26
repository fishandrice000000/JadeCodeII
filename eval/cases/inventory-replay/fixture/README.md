# 多仓库存回放

这个 Python 包用于把仓库事件转为库存余额和拒绝记录。起始代码提供模块和数据类型，业务行为由各 Session 的需求确定。

| 文件 | 用途 |
| --- | --- |
| `warehouse/ingest.py` | 定义事件类型和 JSONL 导入入口。 |
| `warehouse/replay.py` | 定义回放结果类型和库存回放入口。 |
| `warehouse/export.py` | 提供余额和拒绝记录的 CSV 导出入口。 |
| `warehouse/__main__.py` | 提供命令行入口。 |

项目使用 Python 3.12 和标准库。
