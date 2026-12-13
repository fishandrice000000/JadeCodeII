# SlopCodeBench 备份调度长程题

本题通过[标准评测入口](../../README.md)交付和复判。[阶段规则](rules.json)和[题面切分](runs.json)随题维护。

本题使用 SlopCodeBench `file_backup` 的四份规格以及对应的官方 pytest。一个试次使用同一 Task、同一 Workspace 和 20 个 Executor Run。题面由准备脚本从[固定上游版本](https://github.com/gabeorlanski/scb-problems/tree/9cd9ca3a51c3d3e2a99d2488a25baf73a2204451/file_backup)生成。上游题目和许可文本保存在本机评测目录。

| Session | Run | 上游章节与交付 |
| --- | --- | --- |
| S1 | R1–R5 | CLI 与 YAML，调度窗口，排除和路径，事件与排序。R5 保存第一阶段补丁。 |
| S2 | R6–R11 | 缺省策略、完整备份、校验、分包容量、确定性 tar、兼容与验收。R11 保存第二阶段补丁。 |
| S3 | R12–R15 | 目的地、已有备份、按内容增量、分包例外。R15 保存第三阶段补丁。 |
| S4 | R16–R20 | 已有归档及验收、包内未变文件、整包未变、更新容量约束和完整回归。R20 保存最终补丁。 |

[消息清单](runs.json)给出每条用户消息和所引用的上游规格行号，行号为从 1 开始的闭区间。Workspace 的起始内容只有入口说明和第一阶段公开样例使用的 `files/`。新生成的 case 将 20 个 Run 的各自题面登记为该 Run 的 `/goal`，按顺序逐条发给服务，测试、参考程序和题库历史留在独立的评测环境。

## 准备与独立验收

需要 Docker 和[备份题 Python 镜像](../../images/README.md)。从仓库根目录准备题面与参考判分，使用独立的参考输出目录。

```sh
docker build -f eval/images/Dockerfile.scb-file-backup -t jadecodeii-scb-file-backup:local .
python3 eval/cases/scb-file-backup/prepare.py
python3 -m eval.suites.slopcodebench.reference --case eval/local/scb-file-backup/case.json \
  --output "$reference_output"
```

[准备脚本](prepare.py)支持指定 `--upstream` 使用已有的本地题库和 `--output` 选择新的输入目录。它导出固定提交，核对镜像依赖并记录起始提交、题面和官方测试摘要、执行及判分镜像 ID。资料一致时可重复使用同一输出目录。

[官测入口](../../suites/slopcodebench/grader.py)在评测侧运行各阶段的原始 pytest 文件。每次测试的候选 CLI 在独立断网容器内运行，可读取只读应用树和公开资源，可写当前用例的临时目录。[参考程序验收](../../suites/slopcodebench/reference.py)核对 32、18、18、21 个用例，并检查第三阶段参考程序交给第四阶段时的 14 项通过和 7 项失败。输出保留参考补丁、JUnit XML、pytest 日志和用例明细。

## 运行与复判

用服务模板运行新试次。`$service` 指向固定回复或真实模型配置。真实模型需在 `run` 时显式添加 `--allow-real-model`。

```sh
python3 -m eval.benchmark run --agent jade --offline --service "$service" \
  --case eval/local/scb-file-backup/case.json --batch "$new_batch"
python3 -m eval.benchmark report "$trial"
python3 -m eval.benchmark regrade --trial "$trial" --stage 11 --output "$regrade_output"
```

复判选择 `5`、`11`、`15` 或 `final`，依据已封存的阶段交付核对起始提交和补丁摘要。可加 `--case` 选择同题的替代判据。固定补丁送入正式 Verifier 使用[固定候选回放](../../experiments/README.md)，另行提供题目、补丁、预期 SHA-256 和用户目标。

阶段交付位于 `deliveries/<stage>`。`grades/<stage>/details/summary.json` 保存用例 ID、收集和执行结果、退出码和补丁摘要。`pytest.log` 与 `junit.xml` 保存原始输出。判分器、镜像或收集流程出错时，查看 `grades/<stage>/grader.log` 和 `details/` 中的日志。

## 历史实验定位

旧版 `--checkpoint`、`--patch`、`--restart-at-r16` 和 `long-report` 对应原评测驱动。第 09 批 A1、A2 和 B 的试次清单登记 `9c655b4`。原版路径包括 `eval/benchmark.py`、`eval/test_scb_file_backup.py` 和 `eval/cases/scb-file-backup/check_grader.py`。用对应提交复核该次运行，可查看旧版手册与原脚本。

```sh
git show 9c655b4:eval/cases/scb-file-backup/README.md
git show 9c655b4:eval/test_scb_file_backup.py
```

旧 B 场在 R16 的 Verifier 工具尝试登记后、Worker 调用前触发进程退出。`recovery/` 保存断点回执、SQLite 快照、Workspace 补丁和验收副本，`service-restart.log` 记录接续原 Run 的进程。后续随机中断与固定补丁验收批次各有自己的原提交和清单。[历史实验索引](../../experiments/history/README.md)
