# 历史实验源码索引

这里保存已完成实验的研究代码，用于解释既有成绩与干预条件。历史批次保留在原归档目录。旧脚本使用其原提交中的框架、文件路径与字段。后续运行按[当前评测包](../../README.md)编写脚本。可在 Git 中用 `git show 52d34a5:eval/README.md` 阅读重构前的完整运行手册。

| 研究 | 原始实验流程 |
| --- | --- |
| 服务中断、恢复与资源采样 | [随机故障](benchmark_random_recovery.py)、[固定时序](benchmark_scripted_recovery.py)、[故障取证](benchmark_recovery.py)、[长报告](benchmark_long_report.py) |
| Jade 与 Pi 的固定波次对照 | [试次编排与统计](benchmark_pi_comparison.py) |
| 压缩窗口与 Task 发布等待 | [压缩实验](compaction_window.py)、[发布等待](context_wait.py)。Django 窗口实验的驱动首次归档于 `38aee93`，路径为 `eval/compaction_window.py` 和 `eval/benchmark_compaction.py`。原始运行的服务版本和文件摘要以该场清单为准。 |
| Verifier 口径与返修质量 | [固定补丁分组](benchmark_verifier_replay.py)、[质量实验说明](verifier_quality/README.md) |
| 校园设计角色与人工判据 | [会话驱动](campus-transfer/run.py)、[题面和 rubric](../../cases/campus-transfer/README.md) |
| SQLite 迁移与库存交接 | [迁移记忆探针](../../cases/scb-database-migration/README.md)、[库存交接](../../cases/inventory-replay/README.md#第-27-批历史配对)。库存固定场常见服务版本为 `7b6153b`，正式场为 `8a0e1d8`。旧配对驱动、状态库工具与固定回复夹具位于原检出的 `eval/cases/inventory-replay/`。 |

归档计划仍按照旧路径识别文件。第 29 批配置压缩回忆计划登记在 `8a0e1d8`，其 `eval/benchmark_compaction.py` 摘要对应原提交。SQLite 迁移的长场 `pilot.py` 也使用旧采集模块，可从 `35cc9f4` 查看 J3 对照入口与配套代码。新采集器见[压缩专项](../README.md#压缩证据采集)。

本目录的 `check_*.py` 记录旧实验的验收方法。新版测试位于 [tests](../../tests/)。
