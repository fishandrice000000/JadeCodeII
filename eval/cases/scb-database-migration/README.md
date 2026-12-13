# SlopCodeBench SQLite 迁移工具

本题通过[标准评测入口](../../README.md)交付和复判。

固定 [SlopCodeBench 上游版本](https://github.com/gabeorlanski/scb-problems/tree/9cd9ca3a51c3d3e2a99d2488a25baf73a2204451/database_migration)。每场共用一个工作区，在五个 Session 中各完成四条公开需求。每段末尾保存交付补丁并运行该阶段独立的官方测试。

| Session | Run | 交付内容 | 官测数 |
|---|---|---|---:|
| 1 | 1–4 | SQLite CLI、基本表结构迁移与记录 | 39 |
| 2 | 5–8 | 数据迁移、列数据转换与回填 | 23 |
| 3 | 9–12 | 外键、索引和约束 | 25 |
| 4 | 13–16 | 迁移回滚 | 30 |
| 5 | 17–20 | 依赖校验、排序和批量迁移 | 20 |

## 准备与独立验收

准备脚本从固定上游提交导出题面、测试和参考程序，另建只有入口说明的起始仓库。消息清单按上游规格的行号拆分五个阶段，每条消息分别作为一个 Run 的用户目标。[准备脚本](prepare_case.py) · [消息清单](runs.json) · [阶段规则](rules.json)

从仓库根目录执行。`$worker_image` 与 `$grading_image` 指向已准备的执行和判分镜像 ID。可用 `--upstream` 指定包含固定提交的本地题库。各命令使用自己的新输出目录。

```sh
python3 -B eval/cases/scb-database-migration/prepare_case.py \
  --output "$prepared" --worker-image "$worker_image" --grading-image "$grading_image"
python3 -m eval.suites.slopcodebench.reference --case "$prepared/case.json" \
  --output "$reference_output"
python3 -m eval.benchmark run --agent jade --offline --service "$service" \
  --case "$prepared/case.json" --batch "$new_batch"
python3 -m eval.benchmark regrade --trial "$trial" --stage 12 --output "$regrade_output"
```

共享套件把各阶段的候选补丁应用到干净起始树，在隔离容器中执行上游官测。参考验收覆盖各阶段的参考实现，以及将第四阶段实现提交最终官测的负对照。复判可选择 `4`、`8`、`12`、`16` 或 `final`。[参考验收入口](../../suites/slopcodebench/reference.py) · [官测入口](../../suites/slopcodebench/grader.py)
