# 历史实验源码索引

这里保存已完成实验的研究代码，用于解释既有成绩与干预条件。历史批次保留在原归档目录。旧脚本使用其原提交中的框架、文件路径与字段。后续运行按[当前评测包](../../README.md)编写脚本。可在 Git 中用 `git show 52d34a5:eval/README.md` 阅读重构前的完整运行手册。

| 研究 | 原始实验流程 |
| --- | --- |
| 服务中断、恢复与资源采样 | [随机故障](benchmark_random_recovery.py)、[固定时序](benchmark_scripted_recovery.py)、[故障取证](benchmark_recovery.py)、[长报告](benchmark_long_report.py) |
| Jade 与 Pi 的固定波次对照 | [试次编排与统计](benchmark_pi_comparison.py) |
| 压缩窗口与 Task 发布等待 | [压缩实验](compaction_window.py)、[发布等待](context_wait.py) |
| Verifier 口径与返修质量 | [固定补丁分组](benchmark_verifier_replay.py)、[质量实验说明](verifier_quality/README.md) |
| 校园设计角色与人工判据 | [会话驱动](campus-transfer/run.py)、[题面和 rubric](../../cases/campus-transfer/README.md) |
| SQLite 迁移与库存交接 | [迁移记忆探针](../../cases/scb-database-migration/README.md)、[库存交接](../../cases/inventory-replay/README.md)。相关源码保留在题目目录，便于与共享的沙箱取证代码一起阅读。 |

本目录的 `check_*.py` 记录旧实验的验收方法。新版测试位于 [tests](../../tests/)。
