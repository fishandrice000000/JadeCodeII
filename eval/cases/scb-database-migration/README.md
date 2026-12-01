# SQLite 迁移工具长程对照

固定 [SlopCodeBench 上游版本](https://github.com/gabeorlanski/scb-problems/tree/9cd9ca3a51c3d3e2a99d2488a25baf73a2204451/database_migration)。每场共用一个工作区，在五个 Session 中各完成四条公开需求。每段末尾保存交付补丁并运行该阶段独立的官方测试。

| Session | Run | 交付内容 | 官测数 |
|---|---|---|---:|
| 1 | 1–4 | SQLite CLI、基本表结构迁移与记录 | 39 |
| 2 | 5–8 | 数据迁移、列数据转换与回填 | 23 |
| 3 | 9–12 | 外键、索引和约束 | 25 |
| 4 | 13–16 | 迁移回滚 | 30 |
| 5 | 17–20 | 依赖校验、排序和批量迁移 | 20 |

[消息清单](runs.json)逐条标记公开规格行号。[准备脚本](prepare_case.py)检查正文覆盖、命令占位符和代码块，生成独立起始树，登记每个 Run 的用户目标。参考程序、测试和种子数据库留在判分侧。[判分自检](check_grader.py)通过与正式候选相同的补丁重放和隔离容器，逐阶段验证参考程序，并将第四阶段程序送入最终官测作为负对照。

[试次入口](pilot.py)从已完成的 Pi 对照归档读取固定模型配置、Pi 镜像和三场 JadeCode II 的已知用量。真实请求到达指定时刻后才开始。JadeCode II 使用当前源码、生产级 Run 目标和真实 Executor、Verifier。Pi 使用相同用户正文。两场保留各自原生工具、历史和记忆。JadeCode II 的[候选采集器](candidates.py)在验收期间复制工作区，使用 Harness 的内容摘要核对原候选，再归档交付补丁与完工回复 ID。

```sh
python3 -B eval/cases/scb-database-migration/prepare_case.py \
  --output eval/local/database-migration-inputs --upstream /path/to/scb-problems \
  --worker-image <worker-image-id> --grading-image <grader-image-id>
python3 -B eval/cases/scb-database-migration/check_grader.py \
  --case eval/local/database-migration-inputs/case.json --output eval/local/database-migration-check
python3 -B eval/cases/scb-database-migration/pilot.py run --allow-real-model \
  --case eval/local/database-migration-inputs/case.json --preflight eval/local/database-migration-check \
  --historical eval/results/15-scb-file-backup-pi-comparison-1130 --credentials-service eval/local/service.json \
  --not-before 2026-12-01T18:00:01+08:00 --batch eval/results/18-scb-database-migration-pilot-1201
python3 -B eval/cases/scb-database-migration/pilot.py report eval/results/18-scb-database-migration-pilot-1201
```

用量合计普通输入、缓存读、缓存写和输出，保留用量缺失次数。比较区间取历史三场 JadeCode II 自然场已知 token 总数中位数的 80% 至 120%。未完成的试次保留已发生的消耗和已交付阶段。
