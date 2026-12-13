# Task 上下文场景

三道题分别使用独立的 Python 起始仓库。每道题的 Session 共享一个 Task 和 Workspace。同一 Session 内，上一 Run 进入终态后再发送下一条需求。

| 题目 | Session 内消息数 | 中间判分 Run | 规则与交付 |
| --- | --- | --- | --- |
| [配置合并](config/case.json) | 5 | 2、4 | 生产配置改用列表替换，保留开发环境、命令行覆盖和解释能力。 |
| [电表用量日报](energy/case.json) | 4、4、4 | 4、8 | 接线时合并前序 Session 确认的修订身份和当地业务日。 |
| [备份保留策略迁移](backup/case.json) | 8、8、8、8、8 | 8、32、33、37 | 先交付旧版，再按发布评审确认试点条件。继续保护手工保留项和增量快照依赖。 |

固定的用户需求随 Run 逐条提供。每个交付点保存补丁并独立判分。判分入口让被评程序在断网容器内读取独立数据和只读补丁应用树，隐藏断言在容器外执行，结果按交付点保存具名检查项。[判分入口](grade.py) · [配置检查](config_checks.py) · [日报检查](energy_checks.py) · [备份检查](backup_checks.py)

题型借鉴 SlopCodeBench 的 [分层配置](https://raw.githubusercontent.com/gabeorlanski/scb-problems/main/layered_config_synthesizer/checkpoint_1.md)、[ETL](https://raw.githubusercontent.com/gabeorlanski/scb-problems/main/etl_pipeline/checkpoint_1.md)与[备份](https://raw.githubusercontent.com/gabeorlanski/scb-problems/main/file_backup/checkpoint_1.md)，记忆续接参考 [LongMemEval](https://proceedings.iclr.cc/paper_files/paper/2025/file/d813d324dbf0598bbdc9c8e79740ed01-Paper-Conference.pdf) 的跨会话合并与知识更新。

从仓库根目录准备本机 Worker 镜像和三个 Git 起始仓库。准备脚本核对三个固定提交，已有仓库直接使用其中的固定起点。标准运行可选择表中的任一题目。[镜像准备](../../images/README.md#task-上下文场景) · [准备脚本](prepare.py)

```sh
python3 -B eval/cases/context-wait/prepare.py
python3 -m eval.benchmark run --agent jade --offline --service "$service" \
  --case eval/cases/context-wait/config/case.json --batch "$new_batch"
```

Jade 与 Pi 的固定回复冒烟使用配置合并题的五条消息，在第 2 条、第 4 条和最终交付点核对补丁。[固定回复验收](../../README.md#验证)
