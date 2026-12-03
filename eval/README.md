# JadeCode II Benchmark

[Benchmark 入口](benchmark.py)使用正式本地服务。它从指定的 Git 提交准备独立 Workspace，按题面创建同一 Task 下的多个 Session。每个 Session 内按顺序发送消息，前一个 Run 结束后发送下一条。最终补丁在独立起始树上应用并判分。环境需要 Python 3.12、Git、JDK 21、Maven 和项目 Sandbox 镜像。

准备 [题目与本机数据](cases/README.md) 和 [评估镜像](images/README.md) 后运行。

长程稳定性实测使用 [SlopCodeBench 备份调度题](cases/scb-file-backup/README.md)。

[SQLite 迁移工具长程对照](cases/scb-database-migration/README.md)在新题上分别运行一场 JadeCode II 和 Pi，复核二十条需求、五次阶段官测、自然退回的候选补丁及整场 token 消耗。 同一目录的 E1 与 C1 固定模型入口验收按主题召回、跨条目清理和发布回执。

[Task 记忆短目录与按需召回评测](cases/scb-database-migration/README.md#task-记忆短目录与按需召回)复用同题历史 J1。两个短场分别观察 Executor 能否找回并使用早期决定、Curator 能否清理跨条目的过时指令。独立的 JadeCode II 长场记录二十个 Run 的交付、实际输入和最后一轮记忆整理开销。

```sh
python3 eval/benchmark.py run \
  --service local-service.json --case path/to/case.json \
  --batch tuning-baseline --profile wide --repeat 3 --allow-real-model
```

`--case` 可重复传入，默认按轮依次运行。`--parallel-cases` 指定同时运行的不同题目数，同题试次依次执行，并发批次中每个题目 ID 传入一次。配置真实模型时需要显式加 `--allow-real-model`。`--offline` 让 Maven 使用本机缓存。`--run-timeout` 为单个 Run 的观察上限，默认 1,800 秒。`--wait-for-terminal` 持续观察服务的终态，单个 Run 满 30 分钟时采集一次诊断。`--observe` 为续接题观察前序材料发布的时间上限，也用于显式配置的发布门槛，单位为秒。服务模板提供模型、参数和默认镜像。模板中按源仓库路径登记的缓存和预授权会用于临时 Workspace，题目可用 `image` 覆盖镜像。依赖缓存由题目维护者预先准备。

`--profile` 是归档标签。宽额度基线使用 `execution.executorReplyLimit = 120`、`execution.verifierReplyLimit = 60`、`taskMaintenance.curationTurnLimit = 36` 和 `taskMaintenance.contextWaitSeconds = 180`。 [服务模板](profiles/opencode-go-deepseek-flash-high-wide.json)

### 随机中断的长程真实模型对照

[四场批次入口](benchmark_random_recovery.py)串行执行同一份 `file_backup`。每场独立运行 1 Task、4 Session、20 Run，使用 384K 总窗口，并保留 R5、R11、R15 和最终官测。A1、A2 自然运行，B1 每次从 25–35 分钟抽取一个活跃间隔，B2 每次从 8–12 分钟抽取。时钟跨 Run 和 Session 延续，Run 之间、阶段判分和服务重启期间暂停。

```sh
python3 eval/cases/scb-file-backup/prepare.py --output eval/local/file-backup-run-goals
case=eval/local/file-backup-run-goals/case.json
python3 eval/benchmark_random_recovery.py check --case "$case" --output eval/local/random-recovery-preflight
python3 eval/benchmark_random_recovery.py run --offline --allow-real-model \
  --case "$case" --batch eval/results/file-backup-random-recovery
python3 eval/benchmark_random_recovery.py report eval/results/file-backup-random-recovery
```

准备脚本为 20 个 Run 逐轮登记用户目标。请先准备 [题目与固定镜像](cases/scb-file-backup/README.md)，为 `check` 和 `run` 显式传入同一份 case。凭据从 `OPENCODE_GO_API_KEY` 或 `--credentials-service` 读取。每批使用新目录。驱动在 Linux 上用 PID 文件描述符，仅向本试次服务发送 `SIGKILL`，保留原 SQLite 和 Workspace，重启后继续观察原 Run。

到期时遇到 SQLite 临时锁，驱动保留原到期时间，等锁释放后重新确认 Run 状态。试次回执记录种子、实际间隔、锁重试次数和触发延迟。每次退出归档进程、Workspace 差异、容器状态和 `before-restart.raw/` 中的 SQLite 原文件及配套日志。SQLite 在临时副本上完成回滚，产出可离线读取的 `before-restart.sqlite`。取证失败时仍尝试重启，并在试次结果保留取证错误。

`long-report.json` 分别记录退出到服务就绪和退出到可核实进展的时长。进展候选来自成功工具回执或原 Run 完成。报告分别保存首条实际模型尝试和首个可定位正文的输入快照，并附首个可查动作和原 Run 终态。若下一次中断先到、恢复未就绪，或刚好命中已经提交终态的边界，报告保留相应状态。是否发生返工及其对官测的影响需沿这些证据复盘。批次的 `comparison.json` 可离线复算四场完成度、中断覆盖、时间、用量和阶段成绩。

以下演练使用固定回复，验证活跃时钟、两次信号命中同一 Run、原请求受理次数、写事务中断后的恢复、重启失败和报告复算。

```sh
python3 eval/test_random_recovery.py --case "$case" \
  --output eval/local/random-recovery-smoke
```

### 无真实模型的长程恢复验收

[固定脚本入口](benchmark_scripted_recovery.py)使用已准备的 `file_backup` 题目和本地 Maven 缓存。执行前确认题目配置固定的 Worker 镜像与本轮源码对应。基线和故障场各独立运行 1 Task、4 Session、20 Run，阶段判据为固定脚本写入的交付文件及内容。

```sh
python3 eval/benchmark_scripted_recovery.py \
  --case eval/local/scb-file-backup/case.json \
  --output eval/results/scripted-recovery
```

`--mode` 默认 `both`。也可单独选择 `baseline` 或 `faults`。`smoke` 执行前五个 Run，只检查 R5 双重中断及入口接线。每次填写一个新的输出目录。

| 故障场中的位置 | 触发条件与判据 |
| --- | --- |
| R5 第一次退出 | 指定文件写入已成功，原工具结果尚未提交 |
| R5 第二次退出 | 新进程核对写入成功，回执事务仍未提交。再次重启后原 Tool Call 保持一次启动和一份成功核对回执 |
| R11 退出 | 结构化摘要的发布事务尚未提交。重开库只看到已提交状态，续跑请求必须收到摘要和写入文件清单 |
| R16 退出 | Verifier 已登记文件读取，Worker 尚未执行。原验收与副本在重启后继续使用 |

R11 核对实际请求中的摘要正文和独立写入清单。R20 核对上一 Turn 对指定文件的成功读取及与原调用一致的模型可见回执。断言失败时保留请求快照并阻止登记模型尝试，驱动从 SQLite 读取失败原因、写入 `input-failure.json`、中止原 Run 并返回失败。正常 Run 仍等到终态。

两场均通过时，对比 R5、R11、R15、R20 的交付补丁。每代进程的日志、故障回执、重启前的 SQLite 快照和工作区差异保存在试次目录，`acceptance.json` 汇总断言。R5 的两份断点补丁都必须含预期文件和内容。R16 用原 Run 终态的资源采样核对旧容器状态，并检查旧尝试在新尝试之前结束。断点、业务 ID、进程 PID 和退出码必须吻合。未命中或意外退出会令入口返回失败。

单故障验收可复用 `FirstReleaseFaultBaselineTest` 和 `FirstReleaseFileRecoveryTest`。HTTP 错误响应可用 `AnthropicStubServer`，调度与停止确认可复用 `StandardAgentRuntimeTest` 的确定性替身。长程入口的交接检查以持久 Workspace 和会话摘要为证据。Task 记忆发布与重启仍有独立的进程级测试用例。

### Pi 与 JadeCode II 自然运行对照

[批次入口](benchmark_pi_comparison.py)引用第 13 批的 A1、A2，自然补跑 A3、P1、P2、P3。第一波运行 A3 与 P1，第二波运行 P2 与 P3。每场使用同一份 `file_backup` 起始树，按 5、6、4、5 条消息划分四个 Session。R5、R11、R15、R20 的补丁交给同一个官方判分器。

```sh
case=eval/local/file-backup-random-inputs-1129/case.json
historical=eval/results/13-scb-file-backup-random-1129
preflight=eval/local/pi-comparison-preflight
batch=eval/results/file-backup-pi-comparison
python3 eval/benchmark_pi_comparison.py check \
  --case "$case" --historical "$historical" --output "$preflight"
python3 eval/benchmark_pi_comparison.py run \
  --case "$case" --historical "$historical" --preflight "$preflight" \
  --batch "$batch" --allow-real-model
python3 eval/benchmark_pi_comparison.py report "$batch"
```

`check` 使用本机 Pi 1.6.1 发布目录、Node 与已固定 Worker 构建隔离镜像。不同安装路径可用 `--pi-release` 和 `--node` 指定。检查包含固定版本 JadeCode II 的配置、参考程序官测，以及真实 Pi 进程接本地模拟供应商的演练。预检和正式批次各使用一个新目录。正式运行的凭据从宿主机 `OPENCODE_GO_API_KEY` 或 `--credentials-service` 提供。

[Pi 驱动](benchmark_pi.py)使用原生 RPC，在每条需求的 `agent_settled` 后推进。每个 Session 启动一个隔离容器，四个 Session 沿用同一 Workspace。Pi 的模型请求经 [宿主侧转发器](pi_model_broker.py)访问固定供应商。Pi 与其工具运行在无外部网络的容器内，只挂载当前 Workspace、当前 Session 状态和转发套接字。

`comparison.json` 和 `comparison.md` 可从归档重建。预检和汇总核对阶段编号、补丁文件、交付记录和官测回执的 SHA256，并从逐例结果复核通过数与通过结论。首阶段前中止的试次照常出现在对照表，未交付的阶段标为未到达。

预检固定实际判分脚本及其摘要计算依赖，正式启动时及每波前后均核对。波次结束时发现变更，批次保留该波的运行和交付记录，将该波判分标为证据无效。汇总保留其他有效成绩并以非零状态退出。

完整执行时长和提前结束的观察时长分别汇总。用量报告列出已知 token、缺结束记录的尝试数，以及缺最终输入或输出用量的尝试数。HTTP 错误可以有结束记录，同时缺最终用量。Pi 另保留会话、原生事件及模型请求归档，供跨 Session 复盘。A3 在隔离检出中使用与 A1、A2 相同的 JadeCode II 服务提交。

### Verifier 固定补丁对照

[Verifier 验收与返修质量评测](verifier_quality/README.md)比较两版退回规则，复核固定补丁上的缺陷检出和误退，并从同一个首次完工断点比较直接交付、两版独立验收和原 Executor 自查。

[回放入口](benchmark_verifier_replay.py)以固定补丁对照两种验收输入。A1 和 A3 各有三对试次，最终官测 21/21 的参考补丁有一对，合计 14 场。`user-goal` 走生产组装路径，Verifier 每轮收到同一份用户目标与自己的验收历史。`executor-criteria` 只在实验驱动中为同一份输入增加历史 Executor 的交付说明和条件。参考补丁使用固定的中性交付说明。配对试次串行相邻执行，交替轮换先后顺序。

```sh
case=eval/local/file-backup-random-inputs-1129/case.json
a1=eval/results/13-scb-file-backup-random-1129/A1
a3=eval/results/15-scb-file-backup-pi-comparison-1130/A3
control=eval/local/pi-final-accept-yu2cnTKp/verified/official/trial/patch.diff
preflight=eval/local/verifier-replay-preflight
batch=eval/results/file-backup-verifier-replay
python3 -B eval/benchmark_verifier_replay.py check \
  --case "$case" --a1 "$a1" --a3 "$a3" --control-patch "$control" --output "$preflight"
python3 -B eval/benchmark_verifier_replay.py report "$preflight" --offline
python3 -B eval/test_verifier_replay.py \
  --preflight "$preflight" --output eval/local/verifier-replay-evidence-check
python3 -B eval/benchmark_verifier_replay.py run \
  --preflight "$preflight" --batch "$batch" --allow-real-model
python3 -B eval/benchmark_verifier_replay.py report "$batch"
```

`check` 按候选身份核对历史 Trace 与补丁的固定 SHA256，再提取 R20 验收材料。预检复核固定 Worker 和起始树，重新判分确认 A1、A3、参考补丁分别为 4/21、13/21、21/21。必要时可从 [参考程序判分入口](cases/scb-file-backup/check_grader.py)生成参考补丁。预检使用固定回复走完 14 场，实际执行正式验收、Worker 命令和报告提交。每次预检、正式批次各使用一个新目录，Java 编译在临时目录中执行。正式凭据从 `OPENCODE_GO_API_KEY` 或 `--credentials-service` 读取。

每场从起始树加固定补丁重建 Workspace。驱动将用户原文通过 `/goal` 提交，固定 Executor 仅给出一次普通完工答复。可在 `check` 时用 `--goal-file <UTF-8 文件>` 提供包含完整规格的用户目标，默认使用历史 R20 用户原文。两个组和三份补丁使用完全相同的目标字节。请从用户规格编写目标，预设缺陷、官测材料和历史报告保留在模型可访问范围之外。试次到首份报告为止，通过和退回都可构成有效判定。Executor 额度固定为一次完工，各次 Verifier 的额度沿用历史配置。

Worker 的验收副本均以只读方式挂载，探针和 Python 编译缓存写入 `/tmp`。每场保存 `candidate.diff`、`after.diff`、`trace.sqlite`、服务日志和结果。预检与复算核对每次 Verifier 发送、重试的输入摘要、生产角色指令、工具、用户目标和对照消息，匹配已提交的独立验收历史及压缩摘要。工具输出单独从原始回执重建。报告保存核验轮数、尝试数与目标摘要，并从 Trace 复算用量。离线演练用 `report --offline` 汇总。

Verifier 提交报告后，驱动另等最多 15 秒确认原验收副本记录为 `CLEANED`，再关闭服务。清理超时或服务先退出时，试次保留已提交报告、等待结果和 SQLite 中的清理状态。即使归档前收到迟到的 `CLEANED`，汇总仍展示已超时的报告，批次以非零状态退出。

[证据反例检查](test_verifier_replay.py)使用通过预检的材料。它让真实 Worker 尝试修改验收副本，并复验历史 Trace 错配、首轮系统或目标内容被篡改、第二轮混入 Executor 条件、工具结果被篡改、同一 Verifier 请求重试时输入完全一致、固定回复批次混入正式汇总，以及清理延后和超时。

人工复核可复制批次的 `reviews-template.json`，对已知问题填 `DETECTED`、`AMBIGUOUS` 或 `MISSED`，并写上可回查的依据。额外发现填入 `otherFindings`，使用 `CONFIRMED`、`FALSE_POSITIVE` 或 `UNRESOLVED`，每条含 `status` 与 `evidence`。用 `report "$batch" --reviews <文件>` 生成每组缺陷检出、歧义、漏检、明确误报及未决项统计。判定检出时要能复现触发输入和预期与实际的差异。

### 自定义题目

```json
{
  "id": "settlement-continuation",
  "repository": "./settlement-fixture",
  "baseCommit": "main",
  "goal": "完成结算报表",
  "sessions": [
    ["确认结算日使用账单日期，并记录这个共享约定。", "实现日期解析。"],
    ["按上一 Session 确认的规则实现跨日结算报表，完成后提交验收。"]
  ],
  "gradeAfterRuns": [2],
  "goalRuns": [3],
  "requireVerification": true,
  "grader": {"kind": "command", "command": ["python3", "{caseDir}/grade.py"]}
}
```

`repository` 相对题目 JSON，`baseCommit` 在开始时解析并记录为完整提交。题面用 `sessions` 指定各 Session 的消息数组。`goal` 是 Task 的长期目标。可选的 `goalRuns` 按顺序列出设置 Run 目标的全局 Run 序号，从 1 开始计数。驱动将这些 Run 的原题面作为 `/goal` 正文发送。其他 Run 普通提交。`requireVerification` 在归档时检查末个 Run 通过正式验收。可选的 `publishAfterSession` 在指定 Session 完成后等待证据发布，等待耗时写入 `publicationGate`。见 [结算续接题](cases/settlement-continuation/README.md)。

使用命令判分时，可用 `gradeAfterRuns` 指定需要保存补丁的中间 Run 序号。采集器在该 Run 终态后保存补丁，试次结束后再重放判分。独立判分命令在应用补丁后的干净起始树执行，`{caseDir}` 替换为题目 JSON 所在目录。本轮判分位置在环境变量 `JADECODEII_BENCHMARK_CHECKPOINT` 中提供，值为 Run 序号或 `final`。判分脚本以退出码 0 表示通过，1 表示测试失败，其他值表示判分出错。把评分脚本和独立测试放在 Agent Workspace 外。

设置 `gradeFinalOnlyOnCompletion` 后，只有最终计划 Run 已完成并捕获交付点才执行 `final` 判分。提前收尾时仍归档部分补丁、实际 Run 和已交付的中间阶段。使用结构化判分的题可读取 `JADECODEII_BENCHMARK_GRADE_ARTIFACTS` 和 `JADECODEII_BENCHMARK_PATCH_SHA256` 来保存判分细节和已应用补丁的摘要。

### SWE-bench Verified

```json
{
  "id": "pytest-chained-exceptions",
  "repository": "./pytest",
  "goal": "修复 pytest 的链式异常序列化",
  "image": "jadecodeii-pytest-benchmark:dev",
  "grader": {
    "kind": "swebench",
    "datasetFile": "./verified.json",
    "instanceId": "pytest-dev__pytest-5787",
    "python": "/path/to/swebench-venv/bin/python"
  }
}
```

准备固定版本的 SWE-bench 实例 JSON 数组，保留官方数据行的全部字段，并在本机准备对应起始提交、带 JadeCode Worker 的执行镜像和官方判分环境。脚本从实例行读取起始提交和题面，从输出补丁生成 predictions JSONL，并在单独的归档目录调用官方 grader。每次判分使用独立的 run ID。本轮两题配置位于 [SWE-bench Verified 题目](cases/swe-bench-verified/README.md)。正式实测前用官方判分器核对对照补丁和参考补丁的预期结果。

### 归档与核对

单段批次名称默认放在本地 `eval/results/`。每次试跑有独立目录，`manifest.json` 保存实际配置和版本，`trace.sqlite` 保存执行事实，`progress.json` 随每个 Run 的受理和终态更新，`result.json` 保存逐轮统计。`patch.diff`、`grader.log` 和 `service.log` 提供交付及诊断证据，阶段补丁和判分日志在 `checkpoints/`。SWE-bench 还保留该题的判分输入和官方报告。额度耗尽照常归档。若服务启动前失败，仍会留下清单、日志和错误。续接样本将前序证据是否发布单独记录为观察结果。

发送消息前在 `progress.json` 保存请求键和正文摘要，收到回执后补记原 Session、消息和 Run ID。消息回执丢失时重发同一键和正文。Session 创建回执丢失时从独立试次数据库确认归属。长程模式每 60 秒及 Session 边界采集资源、已报告 token 和最近持久化活动，保存在 `resources.jsonl` 并更新实时进度。

补丁导出或判分出错时，`result.json` 的 `retainedWorkDirectory` 指向本次试次的临时目录，供离线检查和复判。

```sh
python3 eval/benchmark.py collect path/to/trace.sqlite
python3 eval/benchmark.py summarize eval/results/tuning-baseline
python3 eval/benchmark.py report path/to/long-trial
python3 eval/test_benchmark.py
```

`summary.csv` 可从归档重建。固定模型验收脚本使用本机 Sandbox，覆盖退回后交付、额度耗尽、跨 Session 发布和同一 Session 连续 Run。Benchmark 命令返回 0 表示采集批次正常收尾，任务质量见各试次状态。启动、采集、清理或判分器出错时返回 2，并保留诊断记录。

长程模式额外保存 `long-report.md` 和 `long-report.json`，可用 `report` 从同一试次的归档重算。备份调度题的报告包含原始规则、Task 版本正文、相关模型输入和对应官测的证据。[题目与报告说明](cases/scb-file-backup/README.md#试次报告)

试次的 `result.json` 在 `trace.tokenUsage` 中保存模型调用次数、用量和命中率。批次的 `token-usage.json` 按 Provider、模型、用途、首尝试或重试，以及 Executor 的 Session 首次请求、后续 Run 首请求和 Run 内续轮提供汇总。`collect` 从试次的 `trace.sqlite` 复算；`summarize` 从各份 `result.json` 重建批次结果。

SQLite 的 `model_attempts` 保存已登记的调用，`model_attempt_usage` 保存已结束的调用。使用 `model_replies.attempt_id` 可以查到哪次尝试的回复正式提交。四项 token 合计保留已报告的普通输入、缓存读取、缓存写入和输出，并列出各项覆盖次数。结束快照写失败或进程在落库前退出时，报表计为缺快照。HTTP 错误、断流等异常有结束快照，四项用量均为空。

命中率只使用正常结束且三项输入均可确定的调用，按缓存读取合计除以输入合计。合格样本数、分子和分母可直接核对。合计分母为零时，JSON 用 `null` 表示不可计算。[DeepSeek 官方 Messages API](https://api-docs.deepseek.com/zh-cn/guides/anthropic_api/) 的 Cache Write 恒为零，计算时可以按该契约补零。OpenCode Go 使用网关实际返回的字段。

## Django 摘要对照

复用 [Django Verified](cases/swe-bench-verified/django__django-16263.json) 的固定起始提交、题面和官方判分环境。每个试次有独立的 Workspace、Task 和 Session，只提交一次题面。Executor Run 等到终态，同一 Run 内的正式验收随试次归档。两组使用同一个 Worker 镜像 ID，采用 OpenCode Go DeepSeek V4.1 Flash `high`，沿用 Executor 160 条、Verifier 每轮 80 条和 Curator 每轮 20 个 Turn 的额度，Task 等待为 0 秒。保留最近 2 个完整 Turn，工具结果片段为 10,485 字符。

| 组 | 逻辑总窗口 | 有效输入上限 | 自动压缩门限 |
| --- | ---: | ---: | ---: |
| [A](profiles/compaction-window-1m.json) | 1,048,576 | 964,689 | 943,718 |
| [B](profiles/compaction-window-128k.json) | 131,072 | 94,371 | 94,371 |

`check` 使用服务的预算计算校验各用途的有效输入、32,768 输出上限和 Executor、Verifier 的压缩门限，并核对题目和官方 3 项目标、100 项回归测试。Task 提炼与整理继承对应组的输入上限。`check` 和本地夹具测试无需模型凭据、服务或容器。

```sh
python3 eval/compaction_window.py check --offline
python3 eval/test_compaction_window.py
```

正式执行时按 A1、B1、B2、A2、A3、B3 顺序运行。在环境中提供 `OPENCODE_GO_API_KEY`，也可传入 `--credentials-service` 指向填写了 `model.apiKey` 的本机服务配置。批次使用新目录，独立判分保留自己的时限。

```sh
python3 eval/compaction_window.py run --offline --allow-real-model --batch django-compaction
python3 eval/compaction_window.py report eval/results/django-compaction
```

`compaction-summary.csv` 每个计划试次一行，包含终态、耗时、各角色实报输入峰值、摘要生成尝试与发布次数、首次含摘要的模型请求、之后的 Executor Turn 数和官方成绩。`comparison.json` 保留按用途 token 用量、组内覆盖和通过数，以及每个试次的详情路径。部分补丁成绩带有交付完整性标记，空补丁、缺报告和未开始的试次均保留记录。

试次的 `compaction.json` 从当前 schema 试次的 `trace.sqlite` 重算，按 Executor 与独立 Verifier 历史保存生成尝试、触发来源、发布正文、文件清单和覆盖端点。成功的 `compact_context` 回执位于紧邻完整批次时标为主动触发，其余已登记的生成调用标为自动触发。采集器比较已发布版本的完整渲染消息与输入快照。匹配的快照登记模型调用后，计入摘要参与。发布后取得完整回复或继续发起后续模型请求时，计入摘要续做。已有旧试次可直接查看其归档 `compaction.json`。

复盘时从覆盖端点和压缩前的 Turn 找到已有 SQL 断言，对照摘要正文、首个实际使用它的请求和之后的改动。检查实现能否裁掉 count 查询中未使用的 annotation，同时保留过滤、其他 annotation 或排序所依赖的引用，最后核对官方报告的失败项。原文、工作树和工具回读能提供相同证据时，可在归因时直接追溯对应记录。

## 宽额度基线

服务模板使用 [OpenCode Go 宽额度配置](profiles/opencode-go-deepseek-flash-high-wide.json)。
可将服务模板复制到 `eval/local/service.json`，在本机文件中填写 `model.apiKey`，或由环境提供 `OPENCODE_GO_API_KEY`。
归档配置只保存供应商、思考档位与运行参数。凭据、本机依赖和批次结果由 Git 忽略。

从仓库根目录依序运行两个命令。第一条命令对两道 SWE-bench 题各执行五次，第二条对续接题执行三次。

```sh
python3 eval/benchmark.py run --offline --allow-real-model \
  --service eval/local/service.json --batch tuning-baseline --profile wide --repeat 5 \
  --case eval/cases/swe-bench-verified/pytest-dev__pytest-5787.json \
  --case eval/cases/swe-bench-verified/django__django-16263.json
python3 eval/benchmark.py run --offline --allow-real-model \
  --service eval/local/service.json --batch tuning-baseline --profile wide --repeat 3 \
  --case eval/cases/settlement-continuation/case.json
```

## 90 分钟扩展采集

准备三道 [SWE-bench Verified 题](cases/swe-bench-verified/README.md#90-分钟扩展采集)、[多仓库存回放题](cases/inventory-replay/README.md)及相应 [镜像](images/README.md#90-分钟扩展采集)。将 [本轮服务模板](profiles/opencode-go-deepseek-flash-high-wide-90min.json)复制为 `eval/local/service-90min.json`。凭据可使用本机配置中的 `model.apiKey` 或环境中的 `OPENCODE_GO_API_KEY`。执行时给每个 Run 显式传入 `--run-timeout 5400`，服务模板设置 Executor 360 条回复、Verifier 每轮 180 条回复、Curator 每轮 36 个 turn 和 Task 上下文等待 180 秒。

先让三道 SWE 各完成 5 个试次，同时最多运行两道题。15 个试次全部归档后，依次执行库存题 3 个试次。库存题的四个 Session 各有独立 Run 观察上限。

```sh
python3 eval/benchmark.py run --offline --allow-real-model \
  --service eval/local/service-90min.json --batch tuning-90min --profile wide-90min \
  --run-timeout 5400 --repeat 5 --parallel-cases 2 \
  --case eval/cases/swe-bench-verified/scikit-learn__scikit-learn-13142.json \
  --case eval/cases/swe-bench-verified/sphinx-doc__sphinx-10673.json \
  --case eval/cases/swe-bench-verified/sympy__sympy-17630.json
python3 eval/benchmark.py run --offline --allow-real-model \
  --service eval/local/service-90min.json --batch tuning-90min --profile wide-90min \
  --run-timeout 5400 --repeat 3 \
  --case eval/cases/inventory-replay/case.json
```

## Task 上下文等待对照

[三档题目](cases/context-wait/README.md)按 5、12、40 次用户 Run 设计。每档、每组各 3 个试次，共 27 个 Task。使用 [对照镜像](images/README.md#task-上下文等待对照)和同一 OpenCode Go DeepSeek Flash `high` 配置。启动器从本机服务文件或环境读取凭据，为三组只调整 `contextWaitSeconds`。依次启动同一轮的三个参数组合，`--parallel-blocks` 控制独立轮次并发数。

```sh
python3 eval/context_wait.py prepare
python3 eval/context_wait.py run --allow-real-model \
  --batch eval/results/context-wait-90-180-0 \
  --credentials-service eval/local/service-90min.json --parallel-blocks 4
python3 eval/context_wait.py status eval/results/context-wait-90-180-0
```

批次保存 `plan.json`、试次进度和归档。收尾生成 `comparison.json`，包含逐题逐组结果、相对 90 秒组的配对时间差、实际等待和隐藏检查结果。每个完整 Task 的时间从首个 Run 受理算到最后一个 Run 终态，阶段判分在该区间之外。
