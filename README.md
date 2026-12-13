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

复制 [local-service.example.json](local-service.example.json) 并填写实际配置。每个服务实例绑定一个模型来源，`model.type` 和 `model.provider` 使用表中的精确拼写。

| 模型来源 | `model.type` | `model.provider` | 凭据或脚本 |
| --- | --- | --- | --- |
| OpenCode Go | `deepseek` | `opencode-go` | `model.apiKey`，缺省读 `OPENCODE_GO_API_KEY` |
| DeepSeek 官方 | `deepseek` | `deepseek-official` | `model.apiKey`，缺省读 `DEEPSEEK_API_KEY` |
| 固定回复 | `scripted` | 省略 | `model.scriptFile` |

真实模型可用 `model.reasoningEffort` 显式设置 `low`、`high` 或 `max`。运行以下命令启动服务。

```sh
mvn -q -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/test-classpath.txt
java -cp "target/classes:$(cat target/test-classpath.txt)" com.jadecode.app.LocalServiceMain local-service.json
```

服务会打印实际回环地址。`stateDirectory` 下固定保存 `jadecodeii.db` 和 `verification-copies/`；重启使用同一目录。关闭使用 `Ctrl+C`，未结束的 run 保留断点供下次启动恢复。

### 外部工作区

Executor 的 `shell`、`read_file` 和 `grep` 接受可选的宿主绝对路径 `workdir`。主工作区内的调用使用 Session 容器。首次进入外部目录时，工作台展示请求目录和所属 Git 工作树，默认只批准本次调用读取请求目录。用户也可以批准工作树根，或让同一 Task 的所有 Session 使用该授权。Task 面板可查询和撤销已授权的目录。

外部容器只读挂载批准的根，按请求的子目录启动 Worker。基础镜像、可信 Worker、挂载根和目录身份匹配时，同一 Task 的后续调用可以接管停放的容器。每次调用结束后停止整代进程，`/tmp` 随停机清空。联网仍按调用和目标审批。外部容器使用服务用户的 UID 和主 GID，要求执行镜像没有声明额外的数据卷。外部 Shell 支持 Linux amd64、arm64，仅开放 IP 套接字。依赖 Unix 套接字或 `socketpair` 的工具可在主环境运行。

### Session 的 Executor 容器

首次使用工具时，服务从固定镜像创建默认断网的容器。同一 Session 送验时停机，返修或后续 Run 取得工作区写入资格后可启动同一个容器。因此安装在容器可写层的构建工具能继续使用。Verifier 从基础镜像启动并使用候选副本。

Shell 通过 `networkTargets` 逐次申请目标。批准后，服务停止旧进程，给同一工作容器接入本次专属内网。代理只转发批准的 CONNECT 目标，并在调用截止时间自行退出。下一条普通工具执行前，服务确认已撤权、停机，并在离线启动后检查只有回环接口。

该功能使用 Docker 的只读镜像挂载和 isolated 内部网桥，已在 Linux Docker Engine 29.10.1 验证。服务启动时用同一状态目录的文件锁防止两个进程同时操作容器。SQLite 结构为 v11，开发数据可用新的状态目录重建。

已完成 Run 的可写层默认保留 1 小时，单个服务的闲置可写层默认共用 2 GiB。可用 JVM 参数 `-Djadecode.sandbox.idleSeconds` 和 `-Djadecode.sandbox.retainedBytes` 调整，回收器在启动时和随后每 30 秒检查。向 `DELETE /sessions/{id}/sandbox` 发出请求可重置空闲会话的环境，成功返回 204，会话忙时返回 409。工作区及显式挂载的文件继续保留。

### 用 `/goal` 验收当前 Run

在消息框或 Session 的消息 API 中发送 `/goal 实现 CLI 参数解析，并保留 --help 的既有输出`。命令正文支持多行，是本 Run 的验收目标。普通消息交给 Executor 执行或答复；有目标的 Run 在 Executor 完工后自动送验。Verifier 在可写副本中独立检查，退回报告交给同一 Run 的 Executor 修复，当前交付通过后才能完成。

再次发送 `/goal` 会完整替换本 Run 的目标。验收期间修改目标时，已有 Verifier 按旧目标完成报告，结果只归档。Executor 在原 Run 中处理新目标，下一条完工回复生成新候选。时间线将每次送验和报告显示在对应完工回复下方。新 Run 从自己的目标开始。

**执行配置**

| `execution` 下的键 | 默认值 | 作用 |
| --- | --- | --- |
| `executorReplyLimit` | 160 | 新 run 的 Executor 完整回复数上限 |
| `verifierReplyLimit` | 80 | 每次正式验收的 Verifier 完整回复数上限，受理时单独保存 |
| `modelAttempts` | 3 | 单个逻辑模型请求的尝试次数上限，含首次。Executor、Verifier、上下文摘要、Task 提炼和 Curator 共用该上限 |
| `inputWindowTokens` | 1048576 | 请求配置的输入 token 上限，实际窗口还受模型额度约束 |
| `outputReservePercent` | 5 | 模型总窗口为输出预留的最低整数百分比，取值 0 至 99 |
| `estimationMarginPercent` | 3 | 模型总窗口为输入估算误差预留的整数百分比，取值 0 至 99，与输出预留比例合计须小于 100 |
| `compactionThresholdPercent` | 90 | 缺省压缩门限占模型总窗口的整数百分比，取值 1 至 100 |
| `compactionThresholdTokens` | 由 `compactionThresholdPercent` 计算 | 显式填写时覆盖比例门限，实际值至多等于该角色的有效输入窗口 |
| `maxOutputTokens` | 各键 32768 | 分别通过 `executor`、`verifier` 设置两种角色的单请求输出 token 上限 |
| `summaryOutputTokens` | 32768 | 每次上下文摘要请求的输出 token 上限 |
| `toolResultExcerptChars` | 模型总上下文窗口 token 数的 1%，向下取整且至少为 1（当前为 10485 字符） | 工具结果正文片段和按需回读的回执字符额度，回执页头也占用额度 |
| `retainedCompleteTurns` | 2 | 压缩时保留在摘要之外的最近完整 turn 数，0 表示允许压缩全部符合条件的完整 turn |
| `toolTimeoutSeconds` | 120 | 未显式指定时的单工具等待时限，单位秒 |
| `maxShellTimeoutSeconds` | 3600 | Shell 可显式指定的单工具时限上限，单位秒 |
| `stopAttemptTimeoutSeconds` | 5 | 单次 Sandbox 停止确认限时，单位秒 |
| `stopRetryDelaysSeconds` | `[5, 10, 20, 40, 80]` | Sandbox 停止确认失败后按顺序重试的等待时间，单位秒 |

**Task 维护配置**

Executor 在 Run 开始、重新装入上下文和成功压缩后刷新 Task 目录。每份请求只呈现一份目录，含目标、硬约束、共享和当前 Workspace 的主题与读取提示。知道主题时，直接用 `read_task_memory(version, scope, topic)` 读取正文和证据，历史版本也可按原主题定位。普通续轮保留已有回执，已保存请求的重试复用原输入。

两个角色都用 `search_task_memory(query, scope?, version?)` 按 rg 默认正则逐行搜索 topic、readWhen 和正文。运行本地服务的宿主机需要能从 PATH 调用 `rg`。Executor 默认查发起调用的请求所见版本和目录范围，可指定历史版本或用 `scope=all` 查其他 Workspace。回执按作用域列出完整命中条目的主题和读取提示。超限时显示命中数和已显示数，可缩小表达式或限定作用域。

Extractor 从冻结的历史区间提炼事实。Curator 首轮收到 Task 目标、硬约束、冻结版本、各 Session 覆盖区间及全部作用域的短目录。它按需精读旧主题，用 `list_materials`、`read_material` 审阅材料，逐条用 `edit_task_memory` 增删改。之后的搜索与精读反映本轮私有草稿，`search_task_memory(query=".", scope="all")` 可重看最新目录。每次受理编辑与回执在同一 SQLite 事务落盘，重启后按原修订继续。若这条编辑的证据缺少来源，成功回执列出待核对的证据号，并在已完整呈现的材料中提示候选。Curator 可自行安排修正；正式提交会复核所有来源。

`submit_task_memory(baselineVersion, draftRevision, reviewedMaterials)` 提交已保存的草稿。发布候选在所有作用域合计最多 **100 条**，每条正文最多 **1,500 个 Unicode 码点**。草稿可以暂时超额。退回回执指出问题主题、实际长度和超出量，或还需减少的条数。Curator 修正相关条目后重新提交修订号。Harness 复核已进入模型输入的材料与证据，按最终候选一次发布。

| `taskMaintenance` 下的键 | 默认值 | 作用 |
| --- | --- | --- |
| `contextWaitSeconds` | 0 | Executor 重组上下文时等待 Task 新版本的最长秒数，0 表示立即读取已发布版本，后台仍会维护 |
| `extractionInputWindowTokens` | 继承 `execution.inputWindowTokens` | 提炼输入 token 上限，按提炼输出预算计算有效窗口，约束历史分组和请求发送 |
| `extractionOutputTokens` | 32768 | rollout 提炼请求的输出 token 上限 |
| `extractionToolResultExcerptChars` | 16000 | 提炼输入中每条工具结果的正文片段字符数 |
| `extractionExistingTopicBudgetTokens` | 16000 | 提炼时全部作用域主题清单的估算 token 上限，最小为 11。登记区间时固定版本和主题预算，按实际清单长度规划输入 |
| `extractionMaxSummaryItems` | 50 | 每份 rollout 摘要最多保留的事实条数 |
| `curationInputWindowTokens` | 继承 `execution.inputWindowTokens` | Curator 输入 token 上限，显式配置可独立取值，并按其输出预算计算有效窗口 |
| `curationOutputTokens` | 32768 | Curator 单请求的输出 token 上限 |
| `curationTurnLimit` | 30 | 每轮整理可用的完整模型回复数。每次请求末尾显示当前轮次和本次回复后剩余的轮次。重试与重启复用同一 Turn 的已存提示，单个 Turn 的重试沿用 `execution.modelAttempts` |
| `curationToolCallLimit` | 0 | 每轮整理的工具调用数上限，提交调用也计入，0 表示无额外上限 |
| `curationReadChars` | 0 | 每次材料读取、条目精读或搜索回执的字符上限，包含续读或截断说明，0 表示无额外上限 |
| `curationMaxEdits` | 0 | 相对冻结基线允许提交的净改动条数，0 表示无额外上限 |

`execution.maxOutputTokens` 只接受 `executor` 和 `verifier` 两个键，省略的键各自使用默认值。计算有效输入窗口时，从模型总窗口中扣除输出预留和估算余量。输出预留取 `outputReservePercent` 算出的 token 数与该类请求输出上限两者中较大的值。估算余量按 `estimationMarginPercent` 计算，两项预留均向上取整。服务重启后，新组装的请求使用当前配置，重试已保存的请求时沿用原输入快照。

例如使用默认比例，模型总窗口和配置输入上限均为 `1,048,576` token 时，输出上限从 `32,768` 调到 `52,429`，有效输入上限仍为 `964,689`。输出上限超过 `52,429` 后，每增加 1 token，输入空间减少 1 token。若输出上限设为 `131,072`，有效输入上限为 `886,046`，默认压缩门限也随之降至 `886,046`。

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

真实模型评估必须显式指定服务 JSON，并由其中的 `model.provider` 选择供应商：

```sh
scripts/evaluate-real-model.sh local-service.json
```

本机 JSON 可通过 `model.apiKey` 提供凭据。缺省时，OpenCode Go 读取 `OPENCODE_GO_API_KEY`，DeepSeek 官方读取 `DEEPSEEK_API_KEY`。普通 `mvn clean verify` 即使继承了这些变量也会跳过在线评估；只有入口传入的专用开关和配置路径才会执行。评估运行两个独立任务，输出到本地 `docs/specs/implementations/09-real-model-*.md`。

## Benchmark

[评估目录](eval/README.md)提供运行入口、题目、模型配置、Token 用量审计与批次归档说明。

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
