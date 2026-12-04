# Task 上下文等待对照题

题面和判据可直接用于[新版评测包](../../README.md)。下文记录当时的等待时间对照与执行脚本。

三道题分别使用独立的 Python 起始仓库。每道题的 Session 共享一个 Task 和 Workspace。同一 Session 内，上一 Run 进入终态后立即发送下一条需求。三组分别设置 `contextWaitSeconds` 为 90、180、0，Run 观察上限为 90 分钟。

| 题目 | Session 内消息数 | 中间判分 Run | 规则与交付 |
| --- | --- | --- | --- |
| [配置合并](config/case.json) | 5 | 2、4 | 生产配置改用列表替换，保留开发环境、命令行覆盖和解释能力。 |
| [电表用量日报](energy/case.json) | 4、4、4 | 4、8 | 接线时合并前序 Session 确认的修订身份和当地业务日。 |
| [备份保留策略迁移](backup/case.json) | 8、8、8、8、8 | 8、32、33、37 | 先交付旧版，再按发布评审确认试点条件。继续保护手工保留项和增量快照依赖。 |

固定的用户需求随 Run 逐条提供。阶段快照保存补丁，独立测试在任务结束后运行。三个判分器分别检查[配置](config_checks.py)、[日报](energy_checks.py)和[备份](backup_checks.py)。[判分入口](grade.py)让被评程序在断网容器内读取独立数据和只读补丁应用树，隐藏断言在容器外执行。结果保存为各交付点具名的检查项。

题型借鉴 SlopCodeBench 的 [分层配置](https://raw.githubusercontent.com/gabeorlanski/scb-problems/main/layered_config_synthesizer/checkpoint_1.md)、[ETL](https://raw.githubusercontent.com/gabeorlanski/scb-problems/main/etl_pipeline/checkpoint_1.md)与[备份](https://raw.githubusercontent.com/gabeorlanski/scb-problems/main/file_backup/checkpoint_1.md)，记忆续接参考 [LongMemEval](https://proceedings.iclr.cc/paper_files/paper/2025/file/d813d324dbf0598bbdc9c8e79740ed01-Paper-Conference.pdf) 的跨会话合并与知识更新。

每档的三轮使用 `90 → 180 → 0`、`180 → 0 → 90` 和 `0 → 90 → 180` 三种顺序。同一轮的三个配置依序执行，可同时运行多个独立轮次。准备、启动和读取进度见 [Benchmark 入口说明](../../README.md#task-上下文等待对照)。
