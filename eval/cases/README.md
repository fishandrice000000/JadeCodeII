# Benchmark 题目

- [SWE-bench Verified](swe-bench-verified/README.md)使用公开问题、固定起始提交与官方判分。
- [结算日报续接](settlement-continuation/README.md)在同一个 Task 下评估三次 Session 的规则续接与交付。
- [多仓库存回放](inventory-replay/README.md)在同一个 Task 下交付三个模块，再接线验收完整应用。跨 Session 对照可从同一交接点成对运行，逐次封存、独立复判候选。
- [Task 上下文等待对照题](context-wait/README.md)使用配置、日报和备份场景比较 90 秒、180 秒与零等待。
- [SlopCodeBench 备份调度长程题](scb-file-backup/README.md)使用一个 Task、四个 Session 和四次官方判分。
- [SlopCodeBench SQLite 迁移工具](scb-database-migration/README.md)包含五个 Session 的 JadeCode II 与 Pi 对照、Executor 召回和 Curator 整理短场，以及复用同题 J1 的 Task 记忆长程对照。
- [两校区器材流转设计讨论](campus-transfer/README.md)用两次独立的长对话测量 36 个设计细节在多次压缩后的交接情况，比较全程开启和关闭 Task 记忆的效果。
- [SDK 字段适配](sandbox-sdk/README.md)提供外部容器池实验使用的初始适配器、固定交付及独立契约判分。
