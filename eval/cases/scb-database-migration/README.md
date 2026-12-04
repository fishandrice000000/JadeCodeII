# SQLite 迁移工具长程对照

当前题目由[准备入口](prepare_case.py)与[阶段规则](rules.json)接入[公共评测包](../../README.md)。准备输入后运行 `python3 -m eval.suites.slopcodebench.reference --case <case.json> --output <新目录>`。下文的 pilot、探针与对照命令为历史实验记录。

固定 [SlopCodeBench 上游版本](https://github.com/gabeorlanski/scb-problems/tree/9cd9ca3a51c3d3e2a99d2488a25baf73a2204451/database_migration)。每场共用一个工作区，在五个 Session 中各完成四条公开需求。每段末尾保存交付补丁并运行该阶段独立的官方测试。

| Session | Run | 交付内容 | 官测数 |
|---|---|---|---:|
| 1 | 1–4 | SQLite CLI、基本表结构迁移与记录 | 39 |
| 2 | 5–8 | 数据迁移、列数据转换与回填 | 23 |
| 3 | 9–12 | 外键、索引和约束 | 25 |
| 4 | 13–16 | 迁移回滚 | 30 |
| 5 | 17–20 | 依赖校验、排序和批量迁移 | 20 |

[消息清单](runs.json)逐条标记公开规格行号。[准备脚本](prepare_case.py)检查正文覆盖、命令占位符和代码块，生成独立起始树，登记每个 Run 的用户目标。参考程序、测试和种子数据库留在判分侧。[判分自检](../../experiments/history/scb_database_migration_check.py)通过与正式候选相同的补丁重放和隔离容器，逐阶段验证参考程序，并将第四阶段程序送入最终官测作为负对照。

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

## Task 记忆短目录与按需召回

历史 J1（`47dacf3`，SQLite v7）提供原始证据和代码，原短目录试次使用 SQLite v8。当前固定模型在独立的 v9 数据库验收定向召回与逐条草稿，长场报告可只读复算历史版本。运行短场前，从项目根目录准备 Java 编译产物、评测 classpath 和已固定的本地 Worker 镜像。

```sh
mvn -o -q -DskipTests test-compile dependency:build-classpath -Dmdep.outputFile=target/benchmark-classpath.txt
suite=eval/cases/scb-database-migration
history=eval/results/18-scb-database-migration-pilot-1201
case_file=eval/local/database-migration-pilot-1201/case/case.json
profile="$history/profile-384k.json"
batch=$(mktemp -d eval/local/task-memory-check-XXXXXXXX)

python3 -B "$suite/recall_probe.py" --history "$history" --case "$case_file" \
  --profile "$profile" --output "$batch/recall"
python3 -B "$suite/curation_probe.py" --source "$history/J1/trace.sqlite" \
  --profile "$profile" --output "$batch/curation"
python3 -B "$suite/check_grader.py" --case "$case_file" --output "$batch/grader"
python3 -B "$suite/pilot.py" jade-only --scripted --historical "$history" \
  --case "$case_file" --preflight "$batch/grader" --batch "$batch/long"
```

- **E1，Executor 召回。** [短场入口](recall_probe.py)从 J1 V38 取 16 个真实主题，用[归档摘录规则](memory_fixture.py)压短 3 条背景正文，保留每条原始证据。目标回滚决定的 838 个码点与证据 `#2223` 保留原文。新 Task 发布后开启新 Session，核对实际工具定义、短目录、按主题精读及回执。候选代码从 J1 R16 补丁生成，在多版本回滚中加入一次提前提交。用户消息只描述故障。回执逐项核对模型调用、工具结果及下一次实际输入；[独立判分](recall_grader.py)用隔离容器运行 CLI，核对失败退出、输出、库结构、外键、数据和迁移账本，并检验正常批量回滚。起始故障和原 R16 补丁各有一份对照回执。交付通过但未见目标正文时，报告单列该结果。
- **C1，Extractor 与 Curator 整理。** [短场入口](curation_probe.py)复用旧夹具从 J1 V36 选出的 98 个主题，按原句压短 10 条背景正文，保留四个受测主题原文。R18 的证据区间为 `(2963, 3122]`，包含原验收报告。原始 v7 条目用中性模板补齐读取提示。生产 Extractor 重新读取这个区间，报告保存实际发送的提炼输入、模型新生成的事实、Curator 首轮目录、并列精读回执、逐条编辑修订及发布前后两份记忆。夹具预先登记含短编辑提示的首轮输入摘要。旧双编辑示例归档按当时的摘要核对。报告按 SQLite 中的冻结轮次上限校验各次实际请求的末尾提示、原目录和历史前缀。历史试次沿用原登记摘要。派生清单记录超长条目原文和摘录的长度、摘要、句序及原证据。复核覆盖 validate 主待办、其他条目的待办指令、读取提示与仍有效的共享约束。正式场还要人工审阅改名、改写或迁移的同义内容。`--incomplete-script` 可单独生成只关主待办的固定反例。
- **J2，完整长场。** [Jade-only 入口](pilot.py)沿用 J1 的五个 Session、20 条原始 `/goal`、384K 配置、起始代码与五阶段官测。R20 的交付终态和后台 Task 维护各有一份观测。驱动记录五个 Session 的证据覆盖点、待审材料、失败原因和尾段用量。默认只为 R20 后的后台观察设置 300 秒窗口，可用 `--drain-seconds` 调整。完整试次的执行时间不限。

两个短场默认使用固定模型；正式短场须显式加 `--allow-real-model`。长场必须在 `--scripted` 与 `--allow-real-model` 中指定一种。真实模式使用 J1 的模型路由及环境变量 `OPENCODE_GO_API_KEY`，每次使用新输出目录。

长场的 `J2/task-maintenance.json` 给出 R20 终态、后台最终状态及两者之间的已知 token。`memory-comparison.json` 按实际 Executor 逻辑输入统计自动注入的 Unicode 码点，以及搜索和精读回执在后续输入中重复出现的码点。它另列各角色的供应商用量、缓存命中率、Session 和 Run 首轮、五阶段逐例得失及 J1 的同边界用量。J1 缺少单独的后台排空回执。正式场满足完成、用量、官测和收尾证据条件后，才判断其总量是否落在旧 `file_backup` 成本区间。固定模型回执只供验收设施使用。

每次 Verifier 受理的候选均可从 Trace 定位。汇总逐份标记候选补丁是否成功采集并核对摘要，短暂存在的候选可能只留下验收记录。五份官测阶段补丁另行保存。批次遇到回执错配时将对应原因写入 `memory-comparison.json` 并返回非零退出码。

下面的命令从已归档结果复算长场对照。

```sh
python3 -B "$suite/memory_report.py" --trial "$batch/long/J2" --baseline "$history/J1" \
  --output "$batch/comparison-replay.json"
```

## Spec 12 的 Curator 配对短场

[配对入口](paired_curation.py)给两个独立检出的正式服务使用同一份 98 条记忆、12 条已归档的真实提取材料和旧试次的模型配置。v8 固定为 `81bdf8e`，v9 固定为 `ad0506d`。分别在两个检出中运行上面的 Maven 编译命令。在当前评测仓库运行下列命令，设置 `old_runtime`、`new_runtime` 为对应检出路径，`batch` 为新的归档位置。

```sh
python3 -B "$suite/paired_curation.py" --runtime-root "$old_runtime" --output "$batch/C-old-1" --allow-real-model
python3 -B "$suite/paired_curation.py" --runtime-root "$new_runtime" --output "$batch/C-new-1" --allow-real-model
python3 -B "$suite/curator_pair_report.py" --old "$batch/C-old-1" --new "$batch/C-new-1" --output "$batch/pair-1.json"
```

省略 `--allow-real-model` 可运行固定模型演练，对应报告使用 `--scripted`。第二对使用独立归档。真实试次逐场检查完整发布记忆中的旧待办、仍有效的约束及原始证据。报告按 SQLite 模型尝试计量，保留缺失用量和退回情况。Executor 复用 E1 的召回入口并使用新版服务检出。

### Curator 的 30 Turn 对照

同一入口支持检出 `4873d5c`，服务默认额度为 30 Turn。每个独立试次使用新的输出目录。归档复核会从 SQLite 检查实际冻结的额度，并与同模式历史对照核对其余设置。[截面报告](curator_budget_report.py)按同一条执行轨迹分别归集前 20 Turn 和后续 Turn 的模型用量、工具调用和耗时，重建两个时点的私有草稿，核对最终受理的工具调用与实际发布内容。提前结束时，首段截至最后一轮。

```sh
python3 -B "$suite/paired_curation.py" --runtime-root "$runtime_30" --output "$batch/C30-1" --allow-real-model
python3 -B "$suite/curator_budget_report.py" --trial "$batch/C30-1" --output "$batch/C30-1-budget.json"
```

### 跨条目清理与长期规则

[桌面发行交接夹具](curator_release_fixture.py)提供独立于 SQLite 迁移题的第三个配对。从当前 SQLite 结构新建任务，写入 15 条原始用户消息、含 10 个主题的 V36 基线，以及 #13–15 的 3 条冻结事实。基线同时含共享与 Workspace 规则、4 处已经失效的动作和 6 个背景主题。每场独占 Workspace 和 SQLite。固定模型读材料、同轮编辑 4 项，下一轮提交修订 4。真实模型通过相同的服务入口自主整理。

三对试验采用两个迁移配对和一个桌面发行配对。每对两组的短编辑提示、工具、额度和冻结内容一致，仅替换搜索指引。先封存判分口径，用历史六场校准，再对匿名发布正文和读取提示评分。解盲后检查搜索命中的条目是否得到精读、修改，以及工具错误与 token。采用条件见本地 Spec 12 第 9 节。

## J3 与历史 J2 的直接对照

[长场入口](pilot.py)在 `jade-only` 下用 `--baseline-j2 <历史批次>/long/J2` 指定已归档的 v8 直接对照，登记新试次为 J3。其余输入仍包括 `--case`、`--preflight`、`--batch` 和显式运行模式。原有 `--historical` 入口用于 J1→J2。两种基线选项互斥。

[比较报告](memory_report.py)核对服务版本、题面、配置和判分证据，并单列 R20 终态、R20 后 300 秒以及此后的后台收尾用量。维护状态显示实际采样时刻，缺失的用量保留标记。需要观察更长的后台尾段时，可用 `--drain-seconds` 指定超过 300 秒的窗口。
