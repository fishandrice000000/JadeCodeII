# JadeCode II

JadeCode II 是面向长程 Coding 任务的 Java Agent Harness 学习项目。当前已实现 SPEC 01–09：SQLite 与 History、模型适配器、Sandbox 与工具、Agent Runtime、上下文压缩、Verifier、Task Maintainer、本地 HTTP/SSE 与 Web 工作台，以及正式服务装配、确定性故障基线和真实模型评估入口。

## 项目入口

- [项目指令](AGENTS.md)说明开发、文档维护、JavaDoc 和交付规则。
- 本地设计、SPEC 和验收记录位于 Git 忽略的 `docs/` 目录。

## 构建与测试

使用 JDK 21 和 Maven。

```sh
mvn -B clean verify
```

测试覆盖持久化事务、模型协议转换、工具断点、Runtime 恢复、上下文压缩、Verifier、Task 记忆、HTTP/SSE、正式服务装配和进程故障注入。测试包含需要本机 Docker 的 Sandbox 与故障验收用例。真实模型评估只在显式入口同时提供开关、服务 JSON 和对应凭据时执行。

## 正式本地服务

先构建 Sandbox 镜像：

```sh
scripts/build-sandbox-image.sh
```

复制 [local-service.example.json](local-service.example.json) 并填写实际配置。OpenCode Go 读取 `OPENCODE_GO_API_KEY`，DeepSeek 官方读取 `DEEPSEEK_API_KEY`。启动：

```sh
mvn -q -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/test-classpath.txt
java -cp "target/classes:$(cat target/test-classpath.txt)" com.jadecode.app.LocalServiceMain local-service.json
```

服务会打印实际回环地址。`stateDirectory` 下固定保存 `jadecodeii.db` 和 `verification-copies/`；重启使用同一目录。关闭使用 `Ctrl+C`，未结束的 run 保留断点供下次启动恢复。

**执行配置**

| `execution` 下的键 | 默认值 | 作用 |
| --- | --- | --- |
| `executorReplyLimit` | 40 | 新 run 的 Executor 完整回复数上限 |
| `verifierReplyMinimum` | 10 | 单次验收的 Verifier 完整回复数下限 |
| `verifierReplyRatio` | 0.5 | 单次验收按 Executor 额度乘以比例后向下取整，再和 Verifier 下限取较大值。结果与 Executor 额度相同时调整一个单位 |
| `modelAttempts` | 3 | 单个逻辑模型请求的尝试次数上限，含首次。Executor、Verifier、交付判定、上下文摘要、Task 提炼和 Curator 共用该上限 |
| `inputWindowTokens` | 1000000 | 请求配置的输入 token 上限，实际窗口还受模型额度约束 |
| `outputReservePercent` | 5 | 模型总窗口为输出预留的最低整数百分比，取值 0 至 99 |
| `estimationMarginPercent` | 3 | 模型总窗口为输入估算误差预留的整数百分比，取值 0 至 99，与输出预留比例合计须小于 100 |
| `compactionThresholdPercent` | 90 | 缺省压缩门限占模型总窗口的整数百分比，取值 1 至 100 |
| `compactionThresholdTokens` | 由 `compactionThresholdPercent` 计算 | 显式填写时覆盖比例门限，实际值至多等于该角色的有效输入窗口 |
| `maxOutputTokens` | 各键 32768 | 按 `executor`、`verifier` 和 `delivery` 设置单请求输出 token 上限 |
| `summaryOutputTokens` | 32768 | 每次上下文摘要请求的输出 token 上限 |
| `toolResultExcerptChars` | 4000 | 工具结果正文片段和按需回读的回执字符额度，回执页头也占用额度 |
| `retainedCompleteTurns` | 2 | 压缩时保留在摘要之外的最近完整 turn 数，0 表示允许压缩全部符合条件的完整 turn |
| `toolTimeoutSeconds` | 120 | 未显式指定时的单工具等待时限，单位秒 |
| `maxShellTimeoutSeconds` | 3600 | Shell 可显式指定的单工具时限上限，单位秒 |
| `stopAttemptTimeoutSeconds` | 5 | 单次 Sandbox 停止确认限时，单位秒 |
| `stopRetryDelaysSeconds` | `[5, 10, 20, 40, 80]` | Sandbox 停止确认失败后按顺序重试的等待时间，单位秒 |

**Task 维护配置**

| `taskMaintenance` 下的键 | 默认值 | 作用 |
| --- | --- | --- |
| `contextWaitSeconds` | 60 | Executor 重组上下文时等待 Task 新版本的最长秒数，0 表示立即读取已发布版本，后台仍会维护 |
| `extractionInputWindowTokens` | 继承 `execution.inputWindowTokens` | 提炼输入 token 上限，按提炼输出预算计算有效窗口，约束历史分组和请求发送 |
| `extractionOutputTokens` | 32768 | rollout 提炼请求的输出 token 上限 |
| `extractionToolResultExcerptChars` | 16000 | 提炼输入中每条工具结果的正文片段字符数 |
| `extractionExistingTopicBudgetTokens` | 8000 | 提炼输入为已有记忆主题预留的估算 token 数 |
| `extractionMaxSummaryItems` | 50 | 每份 rollout 摘要最多保留的事实条数 |
| `curationInputWindowTokens` | 继承 `execution.inputWindowTokens` | Curator 输入 token 上限，显式配置可独立取值，并按其输出预算计算有效窗口 |
| `curationOutputTokens` | 32768 | Curator 单请求的输出 token 上限 |
| `curationTurnLimit` | 12 | Curator 每轮可处理的完整模型回复数，单个 turn 的重试沿用 `execution.modelAttempts` |
| `curationToolCallLimit` | 0 | 每轮整理的工具调用数上限，提交调用也计入，0 表示无额外上限 |
| `curationReadChars` | 0 | 单次成功读取回执的字符上限，含续读提示，0 表示无额外上限 |
| `curationMaxEdits` | 0 | 单次整理提交的最大记忆改动条数，0 表示无额外上限 |

`execution.maxOutputTokens` 是按请求用途填写的 JSON 对象，省略的键各自使用默认值。计算有效输入窗口时，从模型总窗口中扣除输出预留和估算余量。输出预留取 `outputReservePercent` 算出的 token 数与该类请求输出上限两者中较大的值。估算余量按 `estimationMarginPercent` 计算，两项预留均向上取整。服务重启后，新组装的请求使用当前配置，重试已保存的请求时沿用原输入快照。

例如使用默认比例，模型总窗口和配置输入上限均为 `1,000,000` token 时，输出上限从 `32,768` 调到 `50,000`，有效输入上限仍为 `920,000`。输出上限超过 `50,000` 后，每增加 1 token，输入空间减少 1 token。若输出上限设为 `131,072`，有效输入上限为 `838,928`，默认压缩门限也随之降至 `838,928`。

运行历史显示 Executor 实际等待 Task 的时长、结束原因和采用的版本，也显示验收受理和验收结果。Verifier 内部 turn 仍按对应验收保留。

真实服务浏览器验收：

```sh
cd web-tests && npm run test:real
```

该入口创建两份独立临时状态目录和 Workspace，启动端口为 `0` 的真实服务，并从 `JADECODEII_SERVICE_URL` 读取实际地址。浏览器用例和按 SQLite 登记执行的 Docker 清理都成功时才删除临时目录；任一失败会保留 SQLite、日志和证据路径并返回非零。

清理失败路径可单独验证：

```sh
cd web-tests && npm run test:cleanup-probe
```

真实模型评估必须显式指定服务 JSON，并由其中的 `model.provider` 选择凭据变量：

```sh
scripts/evaluate-real-model.sh local-service.json
```

OpenCode Go 读取 `OPENCODE_GO_API_KEY`，DeepSeek 官方读取 `DEEPSEEK_API_KEY`。普通 `mvn clean verify` 即使继承了这些变量也会跳过在线评估；只有入口传入的专用开关和配置路径才会执行。评估运行两个独立任务，输出到本地 `docs/specs/implementations/09-real-model-*.md`。

## Benchmark

[Benchmark 入口](scripts/benchmark.py)使用正式本地服务。它从指定的 Git 提交准备独立 Workspace，按题面创建 Session，结束后在独立起始树上应用补丁并判分。同次试验的多个提示词分别进入同一 Task 下的新 Session。环境需要 Python 3.12、Git、JDK 21、Maven 和项目 Sandbox 镜像。

```sh
python3 scripts/benchmark.py run \
  --service local-service.json --case path/to/case.json \
  --batch tuning-baseline --profile wide --repeat 3 --allow-real-model
```

`--case` 可重复传入，按轮依次运行。配置真实模型时需要显式加 `--allow-real-model`。`--offline` 让 Maven 使用本机缓存。`--run-timeout` 为每次 run 的观察上限，`--observe` 为续接题在最终 run 后观察前序材料发布的时间上限，单位为秒。服务模板提供模型、参数和默认镜像。模板中按源仓库路径登记的缓存和预授权会用于临时 Workspace，题目可用 `image` 覆盖镜像。依赖缓存由题目维护者预先准备。

`--profile` 是归档标签。宽额度基线需要在服务模板中填写 `execution.executorReplyLimit = 120`、`execution.verifierReplyRatio = 0.5`、`taskMaintenance.curationTurnLimit = 36` 和 `taskMaintenance.contextWaitSeconds = 180`。沿用默认 Verifier 下限时，单轮 Verifier 额度为 60。

### 自定义题目

```json
{
  "id": "settlement-continuation",
  "repository": "./settlement-fixture",
  "baseCommit": "main",
  "goal": "完成结算报表",
  "prompts": [
    "确认结算日使用账单日期，并记录这个共享约定。",
    "按上一 Session 确认的规则实现跨日结算报表，完成后提交验收。"
  ],
  "requireVerification": true,
  "grader": {"kind": "command", "command": ["python3", "{caseDir}/grade.py"]}
}
```

`repository` 相对题目 JSON，`baseCommit` 在开始时解析并记录为完整提交。评测时建议直接填写固定提交。使用一条提示词评估单次交付，使用多条提示词评估 Task 续接。独立判分命令在应用补丁后的干净起始树执行，命令中的 `{caseDir}` 替换为题目 JSON 所在目录。判分脚本以退出码 0 表示通过，1 表示测试失败，其他值表示判分出错。把评分脚本和独立测试放在 Agent Workspace 外。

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

准备固定版本的 SWE-bench 实例 JSON 数组，保留官方数据行的全部字段，并在本机准备对应起始提交、带 JadeCode Worker 的执行镜像和官方判分环境。脚本从实例行读取起始提交和题面，从输出补丁生成 predictions JSONL，并在单独的归档目录调用官方 grader。每次判分使用独立的 run ID。另一个候选题是 `django__django-16263`，可使用相同配置结构。正式实测前可用官方判分器核对空补丁和参考补丁的预期结果。

### 归档与核对

单段批次名称默认放在本地 `docs/parameters-tune/results/`。每次试跑有独立目录，`manifest.json` 保存实际配置和版本，`trace.sqlite` 保存执行事实，`result.json` 保存逐轮统计，`patch.diff`、`grader.log` 和 `service.log` 提供交付及诊断证据。SWE-bench 还保留该题的判分输入和官方报告。额度耗尽照常归档。若服务启动前失败，仍会留下清单、日志和错误。续接样本将前序证据是否发布单独记录为观察结果。

```sh
python3 scripts/benchmark.py collect path/to/trace.sqlite
python3 scripts/benchmark.py summarize docs/parameters-tune/results/tuning-baseline
python3 scripts/test_benchmark.py
```

`summary.csv` 可从归档重建。固定模型验收脚本使用本机 Sandbox，覆盖退回后交付、额度耗尽和跨 Session 发布。Benchmark 命令返回 0 表示采集批次正常收尾，任务质量见各试次状态。启动、采集、清理或判分器出错时返回 2，并保留诊断记录。

## Web 工作台

08 提供一个固定数据的测试服务，不接真实模型和 Docker：

```sh
scripts/run-web-fixture.sh
```

服务启动后打开 `http://127.0.0.1:34567`。终止服务使用 `Ctrl+C`。该固定数据服务用于模块 08 的页面回归；正式执行链使用上面的 `LocalServiceMain`。

浏览器验收使用独立的 Playwright 工程：

```sh
cd web-tests
npm ci
npx playwright test
```

Playwright 自动启动固定数据服务，覆盖状态展示、快照补发、断线重连、审批、取消、YOLO、Task 历史/编辑、Session 创建和实时预览。

## Java 格式化

使用 [VS Code 工作区](JadeCodeII.code-workspace)打开项目。编辑器和命令行共用根目录的 [Eclipse Formatter 配置](java-formatter.xml)。命令行使用本机已安装的 VS Code Java 扩展，`JADECODEII_JAVA_EXTENSION` 可指定扩展目录。

```sh
python3 scripts/format-java.py src/main/java/com/jadecode/Example.java
python3 scripts/format-java.py --check src/main/java/com/jadecode/Example.java
```

传入本次修改的 Java 文件路径。第一条命令写回格式化结果，第二条命令只检查。
