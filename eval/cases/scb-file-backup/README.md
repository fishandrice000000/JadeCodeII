# SlopCodeBench 备份调度长程题

当前题目的交付、参考判分通过[公共评测包](../../README.md)运行。[阶段规则](rules.json)和[题面切分](runs.json)随题维护。准备输入后运行 `python3 -m eval.suites.slopcodebench.reference --case <case.json> --output <新目录>`。下文保存此前实验条件与命令记录。

本题使用 SlopCodeBench `file_backup` 的四份规格以及对应的官方 pytest。一个试次使用同一 Task、同一 Workspace 和 20 个 Executor Run。题面由准备脚本从[固定上游版本](https://github.com/gabeorlanski/scb-problems/tree/9cd9ca3a51c3d3e2a99d2488a25baf73a2204451/file_backup)生成。上游题目和许可文本保存在本机评测目录。

| Session | Run | 上游章节与交付 |
| --- | --- | --- |
| S1 | R1–R5 | CLI 与 YAML，调度窗口，排除和路径，事件与排序。R5 保存第一阶段补丁。 |
| S2 | R6–R11 | 缺省策略、完整备份、校验、分包容量、确定性 tar、兼容与验收。R11 保存第二阶段补丁。 |
| S3 | R12–R15 | 目的地、已有备份、按内容增量、分包例外。R15 保存第三阶段补丁。 |
| S4 | R16–R20 | 已有归档及验收、包内未变文件、整包未变、更新容量约束和完整回归。R20 保存最终补丁。 |

[消息清单](runs.json)给出每条用户消息和所引用的上游规格行号，行号为从 1 开始的闭区间。Workspace 的起始内容只有入口说明和第一阶段公开样例使用的 `files/`。新生成的 case 将 20 个 Run 的各自题面登记为该 Run 的 `/goal`，按顺序逐条发给服务，测试、参考程序和题库历史留在独立的评测环境。

## 准备与独立验收

需要 Docker、Python 3.12、本机 Python 的 pytest 和 PyYAML，以及 [Python Worker 镜像](../../images/README.md)。从仓库根目录执行。

```sh
docker build -f eval/images/Dockerfile.scb-file-backup -t jadecodeii-scb-file-backup:local .
python3 eval/cases/scb-file-backup/prepare.py
python3 eval/cases/scb-file-backup/check_grader.py --case eval/local/scb-file-backup/case.json
```

[准备脚本](prepare.py)支持指定 `--upstream` 使用已有的本地题库和 `--output` 选择新的输入目录。它导出固定提交，核对镜像依赖并记录起始提交、题面和官方测试摘要、执行及判分镜像 ID。资料一致时可重复使用同一输出目录。

[官测入口](../../suites/slopcodebench/grader.py)在评测侧运行各阶段的原始 pytest 文件。每次测试的候选 CLI 在独立断网容器内运行，可读取只读应用树和公开资源，可写当前用例的临时目录。[判分验收入口](../../experiments/history/scb_file_backup_check.py)使用固定上游参考程序核对 32、18、18、21 个用例，并检查第三阶段版本交给第四阶段时的 14 项通过和 7 项失败。可用 `--output` 保留参考补丁、JUnit XML、pytest 日志和用例明细。

## 复判

使用和试次一致的准备清单，在新目录独立判分。`--checkpoint` 接受 `5`、`11`、`15` 或 `final`。复判校验固定输入及阶段补丁摘要，且只接受已交付阶段。

```sh
python3 eval/benchmark.py regrade --case eval/local/scb-file-backup/case.json \
  --trial "$trial" --checkpoint 11 --output "$regrade_output"
```

手头只有补丁时，可用 `--patch "$patch"` 指定补丁文件，并提供对应阶段和同一份准备清单。

阶段判分的 `summary.json` 保存用例 ID、收集和执行结果、退出码和补丁摘要。`pytest.log` 与 `junit.xml` 保存原始输出。判分器、镜像或收集流程出错时，查看对应 `checkpoints/<run>.log` 或 `grader.log`，以及判分细节目录中的日志。

## 固定模型与恢复验收

[固定模型验收](../../experiments/history/check_scb_file_backup.py)通过正式服务和本机 Docker 核对 1 个 Task、4 个 Session、20 个 Executor Run、请求幂等和四个阶段补丁。固定模型仅在 R5、R11、R15、R16、R20 开启验收，其中 R16 用于覆盖验收期间恢复。脚本还覆盖断点命中、未命中、无匹配回执的意外退出及服务中止，模型回复由本机脚本提供。

```sh
python3 eval/test_scb_file_backup.py --case eval/local/scb-file-backup/case.json
```

实测 B 使用 `--restart-at-r16`。R16 发出前登记断点，等到 Verifier 工具尝试已登记、Worker 尚未调用时触发一次退出。父驱动核对退出码、PID、原 Run 和验收 ID，保存 `recovery/` 里的回执、SQLite 快照、Workspace 补丁和验收副本。重启的第二份日志是 `service-restart.log`。服务继续观察原 Run，R16 结束时核对旧容器停止、原工具结果、已提交记录以及额度。该断点覆盖已登记且没有结果的工具调用。R16 无匹配回执时，归档会记录未命中或意外退出。

## 实测入口

A1、A2 和 B 使用同一份已准备的题目和[服务模板](../../profiles/opencode-go-file-backup-high.json)，各自创建空状态目录和 Workspace。服务从本机配置或 `OPENCODE_GO_API_KEY` 读取凭据，使用 OpenCode Go 的 DeepSeek V4.1 Flash high 档，执行和记忆额度由服务默认配置展开。环境准备、上游对照和固定模型验收完成后，启动 A1。

```sh
python3 eval/benchmark.py run --offline --allow-real-model --wait-for-terminal \
  --service eval/profiles/opencode-go-file-backup-high.json \
  --case eval/local/scb-file-backup/case.json --batch scb-file-backup-stability --profile A1
```

核对 A1 的归档和用量后，依次以 `--profile A2` 和 `--profile B --restart-at-r16` 使用同一入口。2–4 小时用于预算估算。Run 到 30 分钟时记录一次诊断，服务继续执行到终态。Run 窗口从首条消息受理计至最后一个实际 Run 终态。准备、清理和判分分别计时。

## 试次报告

试次目录包含 `long-report.md` 和 `long-report.json`。报告汇集 Run 进展和 P90、Task 正文及模型输入证据、服务资源、断点恢复和四阶段官测结果。P90 取已完成 Run 的受理至终态时长，按线性插值计算。中止和未终结样本单列。Task 正文的文字命中供复核，模型采用的具体信息来源记为未知。用量按模型和用途统计，订阅模式使用实际 token 与墙钟时长。

```sh
python3 eval/benchmark.py report "$trial"
```

离线报告入口从该试次的 SQLite、清单、判分产物和资源采样重算。`result.json` 记录未覆盖的阶段、异常和保留现场的位置。
