# SDK 字段适配

[外部容器池实验](../../experiments/sandbox_pool/README.md)用两个本地 Git 仓库分别提供请求字段和 SDK 字段。三个 Session 轮流访问两个仓库并向同一主工作区交付适配器。场次中所有容器策略获得相同的工具调用和代码修改。

| 文件 | 用途 |
| --- | --- |
| [starter.py](starter.py) | 作为主工作区初始的 `adapter.py`，直接返回请求字段。 |
| [reference.py](reference.py) | 最后一条脚本化写工具调用提交的适配器，将请求值映射至 SDK 字段。 |
| [grade.py](grade.py) | 从候选工作区加载交付文件，用四种输入值验证输出字段及内容，退出码 0 表示通过。 |

返回[题目索引](../README.md)。
