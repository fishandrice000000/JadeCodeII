<p align="center">
  <img src="src/main/resources/web/favicon.svg" width="64" height="64" alt="">
</p>

<h1 align="center">JadeCode II</h1>

<p align="center"><strong>面向长程编码任务的 Java Agent Harness</strong></p>

<p align="center">
  <a href="#快速开始">快速开始</a> ·
  <a href="#运行原理">运行原理</a> ·
  <a href="#评测与对照">评测与对照</a> ·
  <a href="#配置参考">配置参考</a> ·
  <a href="#开发与测试">开发与测试</a>
</p>

JadeCode II 在本地管理编码 Agent 的执行过程。你可以在浏览器里选定工作区、提出交付目标、审批命令，再从时间线查看工具回执和验收报告。同一任务下的新会话可以查阅之前的决策和证据。服务意外退出后，重启会从保存的断点继续。

项目采用单 Maven 模块。Java 21 负责执行调度、权限和持久化，Go Worker 在 Docker 容器中运行工具，SQLite 记录执行过程。独立的 Python 评测框架负责场景编排、归档和判分。

| 能力 | 工作方式 |
| --- | --- |
| **中断续跑** | 保存模型输入、完整回复和工具回执。重启后根据工具的副作用决定重试、核对文件或报告结果未知。 |
| **工具隔离** | 主工作区按会话复用容器。外部目录经批准后只读挂载。容器默认断网，网络授权限定到单次调用和指定目标。 |
| **跨会话记忆** | 同一 Task 下的会话共享版本化记忆。模型先看到主题目录，需要细节时再检索正文和来源。 |
| **独立验收** | 用 `/goal` 指定交付条件。Verifier 在独立副本里检查候选，未通过时由 Executor 在原 Run 中返修并再次送验。 |
| **对照评测** | 固定代码起点和题面，逐阶段封存补丁。可以在干净代码树上复判，也可以从同一检查点派生多个分支。 |

## 快速开始

以下命令从仓库根目录运行。先准备 **JDK 21** 和 **Maven**。

### 预览工作台

只想浏览界面、试用审批和查看会话历史时，运行固定数据服务即可。它不调用模型，也不需要 Docker。

```bash
scripts/run-web-fixture.sh
```

打开 [http://127.0.0.1:34567](http://127.0.0.1:34567)，结束预览时按 `Ctrl+C`。预览中的操作不会在你的项目中执行。

### 启动本地编码服务

下例使用 Linux、Bash、Git、Docker Engine 和 ripgrep（`rg`）。Docker 需支持只读镜像挂载和隔离的内部网桥，项目已在 Linux Docker Engine 29.10.1 上验证。构建镜像时会编译 Go Worker，宿主机无需另装 Go。

**1. 构建镜像和 Java 服务**

```bash
scripts/build-sandbox-image.sh
mvn -q -DskipTests package dependency:build-classpath \
  -Dmdep.outputFile=target/service-classpath.txt
```

构建脚本生成执行镜像 `jadecodeii-sandbox:dev` 和可信代理镜像 `jadecodeii-gatekeeper:dev`。默认执行镜像只带基础工具。需要特定编译器或依赖时，可为工作区指定自己的镜像。

**2. 准备配置和工作区**

```bash
mkdir -p tmp
test -e tmp/local-service.json || cp local-service.example.json tmp/local-service.json
workspace=$(mktemp -d)
printf 'pear\napple\npear\n' > "$workspace/fruit.txt"
echo "$workspace"
```

记下最后一行输出的工作区绝对路径。首次运行建议使用这个临时目录，主工作区内的写入会直接反映到宿主机。服务状态目录应放在工作区之外。

**3. 选择模型并启动**

[示例配置](local-service.example.json)使用 OpenCode Go。下面的命令从终端读取密钥，输入时不回显。真实模型调用可能产生费用。使用 DeepSeek 官方服务时，请按[模型来源](#模型来源)修改配置中的 `model.provider` 和下面两处环境变量名。

```bash
read -rsp 'OpenCode Go API key: ' OPENCODE_GO_API_KEY
echo
export OPENCODE_GO_API_KEY

java -cp "target/classes:$(cat target/service-classpath.txt)" \
  com.jadecode.app.LocalServiceMain tmp/local-service.json
```

打开终端中 `JADECODEII_SERVICE_URL=` 后的本机地址。示例将 `port` 设为 `0`，由系统分配端口。

**4. 完成第一个任务**

在工作台点击 **新建 Session**，填入刚才的工作区路径，选择 **新建 Task**，把共享目标填为“维护一组文本处理脚本”。创建后发送下面的消息。

```text
/goal 编写 POSIX Shell 脚本 unique.sh，接受一个文件路径，按字典序输出去重后的行。
运行 sh unique.sh fruit.txt 应依次输出 apple 和 pear，每项独占一行。保留原文件。
```

按提示审阅 Shell 命令。Executor 提交候选后，在时间线中查看验收报告和可能的返修过程。任务完成后，可以在另一个终端进入同一工作区，运行 `sh unique.sh fruit.txt` 核对结果。

> [!TIP]
> 普通消息也能启动任务。`/goal` 为当前 Run 增加独立验收条件。新建另一个 Session 并选择已有 Task，就能在新会话里沿用已发布的项目记忆。

## 运行原理

**Task** 保存多个会话共享的目标、约束和记忆。**Session** 绑定一个 Task 和一个工作区，保留自己的交互历史。一次 **Run** 从受理请求开始，到完成或中止结束，期间可经历多轮模型调用、工具执行和验收。

```mermaid
flowchart LR
    Web["工作台"] <-->|HTTP / SSE| Runtime["执行调度"]
    Runtime --> Loop["Executor<br/>Verifier"]
    Runtime --> Memory["Task 记忆维护"]
    Loop --> Tools["工具授权与执行"]
    Loop --> Model["模型适配器"]
    Memory --> Model
    Loop <--> Store[("SQLite")]
    Memory <--> Store
    Tools --> Worker["Go Worker<br/>Docker 沙箱"]
```

### 中断以后如何继续

Harness 在发送模型请求前保存输入快照，收到完整回复后将回复和工具调用一起提交。服务重启时先安排待处理的记忆维护和未结束 Run 的恢复，再开放 HTTP。重试已保存的请求时复用原输入。

如果工具已经启动，最终回执却没有落库，Harness 先确认旧执行环境已经停止，再根据[恢复策略](src/main/java/com/jadecode/coding/tool/StandardCodingTools.java)处理。

| 中断时的调用 | 恢复方式 |
| --- | --- |
| `read_file`、`grep`、允许安全重试的离线 Shell | 在重试范围内重新执行 |
| `write_file`、`edit_file` | 核对文件内容和已保存的预期变更，判断写入是否已经生效 |
| 联网 Shell 或无法安全重试的命令 | 保留 `OUTCOME_UNKNOWN` 回执，交给后续模型判断，避免重复执行 |

用 `Ctrl+C` 关闭本地服务。重启时复用原配置、状态目录和工作区，无需重发消息。上例在 `tmp/data/` 下保存 `jadecodeii.db` 与 `verification-copies/`。同一状态目录只允许一个服务进程使用。

> [!IMPORTANT]
> 当前 SQLite 结构为 **v12**，支持同版本重开。服务拒绝直接打开旧版非空数据库。试用新版本时请另选状态目录，保留原数据。

### 独立验收与返修

```mermaid
sequenceDiagram
    participant U as 用户
    participant E as Executor
    participant H as Harness
    participant V as Verifier
    U->>H: 发送 /goal 和交付条件
    H->>E: 在主工作区执行
    E->>H: 提交候选
    H->>V: 提供目标和独立验收副本
    V-->>H: 返回报告
    opt 需要返修
        H->>E: 交回报告，继续原 Run
        E->>H: 提交修复后的候选
        H->>V: 用新副本再次验收
        V-->>H: 返回新报告
    end
    H-->>U: 当前目标验收通过，完成 Run
```

Verifier 使用独立的交互历史、回复额度和可写副本。它可以运行检查，副本中的修改不会写回主工作区。再次发送 `/goal` 会完整替换当前目标。如果验收期间目标发生变化，旧目标的报告只归档，Executor 在原 Run 中处理新目标。

<details>
<summary><strong>容器复用、外部目录与网络授权</strong></summary>

- **主工作区**。首次使用工具时创建 Session 容器。送验时停机，返修或后续 Run 重新取得工作区写入资格后可以复用容器可写层。Verifier 从基础镜像独立启动。
- **外部工作区**。`shell`、`read_file` 和 `grep` 可通过 `workdir` 指定宿主机绝对路径。工作台默认只授权本次读取请求目录，也可批准整个 Git 工作树或让同一 Task 下的 Session 共享授权。在 Task 面板可查看和撤销授权。
- **只读容器池**。基础镜像、可信 Worker、挂载根和目录身份匹配时，同一 Task 可复用已停放的外部容器。每次调用结束后停止整代进程并清空 `/tmp`。容器使用服务用户的 UID 和主 GID，执行镜像不能声明额外数据卷。外部 Shell 支持 Linux amd64 和 arm64，仅开放 IP 套接字。依赖 Unix 套接字或 `socketpair` 的工具可在主环境运行。
- **联网**。Shell 通过 `networkTargets` 申请访问。批准后，临时代理只转发指定的 CONNECT 目标。调用结束后撤权，下一次普通调用前确认容器已离线。Session 的 YOLO 模式只自动批准离线 Shell，外部目录和网络仍需相应授权。
- **回收**。已完成 Run 的可写层默认保留 1 小时，单个服务的闲置可写层共用 2 GiB。JVM 参数 `-Djadecode.sandbox.idleSeconds` 和 `-Djadecode.sandbox.retainedBytes` 可调整限制。回收器在启动时及随后每 30 秒检查。`DELETE /sessions/{id}/sandbox` 可重置空闲环境，成功返回 204，忙时返回 409。工作区和显式挂载的文件保留。

</details>

<details>
<summary><strong>跨会话记忆与上下文压缩</strong></summary>

Executor 在 Run 开始、重新装入上下文和成功压缩后刷新 Task 目录。目录列出目标、硬约束、共享主题、当前工作区的主题及读取提示。已有交互记录随 Session 保留。压缩时，Harness 一起提交摘要和覆盖端点，保留最近的完整轮次。

1. **Extractor** 从冻结的历史区间提炼可复用的事实，并关联原始证据。
2. **Curator** 用 `list_materials` 和 `read_material` 审阅材料，通过 `edit_task_memory` 修订私有草稿。编辑和回执在同一事务中保存，中断后沿原修订继续。调用 `submit_task_memory` 时，Harness 复核来源并一次发布新版本。各作用域合计最多 100 条，每条正文最多 1,500 个 Unicode 码点。草稿可以暂时超额。
3. **Executor** 用 `read_task_memory(version, scope, topic)` 读取正文与证据，也可以用 `search_task_memory(query, scope?, version?)` 按 `rg` 默认正则搜索主题、读取提示和正文。默认沿用发起调用时可见的版本和目录范围，支持指定历史版本或用 `scope=all` 查找其他工作区的主题。

运行历史会记录实际等待记忆维护的时长、结束原因和使用的版本。保存请求后的重试仍使用原快照。

</details>

## 评测与对照

[评测框架](eval/README.md)通过统一的试次接口接入 Jade 和 Pi。每道题固定起始提交、会话划分和用户消息。在指定的交付点，框架保存相对起始树的累计补丁，再在干净代码树上应用补丁并独立判分。可以[从成绩追溯到交付补丁和原生执行回执](eval/README.md#从分数追回证据)，再从 Jade 的 SQLite 记录核对实际模型输入和工具结果。

| 想回答的问题 | 入口 |
| --- | --- |
| 代码在哪个阶段满足了要求？ | [标准评测与复判](eval/README.md#运行与复判)按阶段关联原生回执、补丁和判据。复判写入新目录，保留原成绩。 |
| 给定相同的执行历史，改变记忆可见性会怎样？ | [同一检查点分叉](eval/fork/README.md)让同版 Jade 在两条外部消息之间封存现场。共同前缀只运行一次，后续分支串行独占工作路径，各自使用独立数据库和容器身份。 |
| Verifier 能否识别给定候选中的缺陷？ | [固定补丁回放](eval/experiments/README.md)还原候选，读取首份验收报告，核对验收前后的补丁摘要。 |
| 进程被杀后，原 Run 是否继续推进？ | [随机中断续跑](eval/experiments/README.md#随机中断与原-run-续跑)用固定回复和真实 Worker 核对每次重启后的模型回复、工具回执和副作用。 |
| 复用外部容器节省了多少开销？ | [容器池对照](eval/experiments/sandbox_pool/README.md)比较逐调用删除、Session 内复用和 Task 内复用。 |

<details>
<summary><strong>运行评测与复判命令</strong></summary>

准备 Python 3.12。先按[题目说明](eval/cases/README.md)准备起始仓库和镜像。下例使用配置合并题，真实模型调用需显式提供 `--allow-real-model`。每次运行和复判都要选择新的输出目录。

```bash
python3 -B eval/cases/context-wait/prepare.py
python3 -m eval.benchmark run --agent jade \
  --service tmp/local-service.json --allow-real-model \
  --case eval/cases/context-wait/config/case.json --batch tmp/config-batch
python3 -m eval.benchmark report --batch tmp/config-batch
```

在批次报告中找到目标试次目录后，复判最终交付。

```bash
python3 -m eval.benchmark regrade --trial path/to/trial \
  --stage final --output tmp/config-regrade
```

`--offline` 只限制 Maven 联网解析依赖。要在不调用真实模型的情况下验证评测流程，请使用[固定回复冒烟测试](eval/README.md#验证)。

</details>

## 配置参考

服务读取第一个命令行参数指定的 JSON 文件，未传参数时使用 `JADECODEII_CONFIG`。`stateDirectory` 和 `model.scriptFile` 的相对路径按配置文件所在目录解析。

`defaultSandboxImage` 指定默认执行镜像。可以在 `workspaces` 下按工作区路径覆盖 `image`、声明依赖缓存挂载 `cacheMounts`，或用 `preapprovedShellCommands` 预授权完整的离线命令。工作区相对路径以配置文件所在目录为基准，缓存的相对源路径以对应工作区为基准。

### 模型来源

每个服务实例绑定一个模型来源。真实模型可设置 `model.reasoningEffort` 为 `low`、`high` 或 `max`。若填写 `model.apiKey`，它优先于环境变量。请勿提交密钥或包含敏感信息的运行记录。

| 来源 | `model.type` | `model.provider` | 凭据或脚本 |
| --- | --- | --- | --- |
| OpenCode Go | `deepseek` | `opencode-go` | `OPENCODE_GO_API_KEY` |
| DeepSeek 官方 | `deepseek` | `deepseek-official` | `DEEPSEEK_API_KEY` |
| 固定回复 | `scripted` | 省略 | `model.scriptFile` 指向[测试脚本](web-tests/fixtures/real-service-script.json)，仅响应预设请求 |

### 执行与记忆

[示例文件](local-service.example.json)有两项设置与省略字段时的默认值不同。

| 配置项 | 代码默认值 | 示例配置 |
| --- | ---: | ---: |
| `execution.toolResultExcerptChars` | 10,485 字符 | 4,000 字符 |
| `taskMaintenance.contextWaitSeconds` | 0 秒 | 60 秒 |

<details>
<summary><strong>执行、模型预算与工具时限 · execution</strong></summary>

| 字段 | 默认值 | 作用 |
| --- | --- | --- |
| `executorReplyLimit` | 160 | 新 Run 的 Executor 完整回复数上限 |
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
| `retainedCompleteTurns` | 2 | 压缩时保留在摘要之外的最近完整轮次，0 表示允许压缩全部符合条件的完整轮次 |
| `toolTimeoutSeconds` | 120 | 未显式指定时的单工具等待时限，单位秒 |
| `maxShellTimeoutSeconds` | 3600 | Shell 可显式指定的单工具时限上限，单位秒 |
| `stopAttemptTimeoutSeconds` | 5 | 单次 Sandbox 停止确认限时，单位秒 |
| `stopRetryDelaysSeconds` | `[5, 10, 20, 40, 80]` | Sandbox 停止确认失败后按顺序重试的等待时间，单位秒 |

`maxOutputTokens` 只接受 `executor` 和 `verifier` 两个键。计算有效输入窗口时，从模型总窗口中扣除输出预留和估算余量。输出预留取按比例算出的 token 数与该类请求输出上限中的较大值。两项预留均向上取整。

例如，总窗口和配置输入上限均为 1,048,576 token 时，按默认比例，输出上限从 32,768 调到 52,429 不会改变有效输入上限 964,689。输出上限提高到 131,072 后，有效输入上限和默认压缩门限均为 886,046。具体计算见 [ModelBudgets](src/main/java/com/jadecode/app/ModelBudgets.java)。

</details>

<details>
<summary><strong>记忆提炼与整理 · taskMaintenance</strong></summary>

| 字段 | 默认值 | 作用 |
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

</details>

## 开发与测试

### 源码导航

建议从 [LocalServiceMain](src/main/java/com/jadecode/app/LocalServiceMain.java) 进入，沿 [StandardLocalService](src/main/java/com/jadecode/app/StandardLocalService.java) 找到负责装配的 [HarnessService](src/main/java/com/jadecode/app/HarnessService.java)。从这里可以看到运行时如何连接存储、模型、工具和 Web 服务。

| 阅读主题 | 入口 |
| --- | --- |
| Run 调度与模型循环 | [StandardAgentRuntime](src/main/java/com/jadecode/harness/runtime/StandardAgentRuntime.java) · [StandardAgentLoop](src/main/java/com/jadecode/harness/runtime/StandardAgentLoop.java) |
| SQLite 事务与断点 | [表结构](src/main/resources/sqlite-schema.sql) · [持久化实现](src/main/java/com/jadecode/harness/storage/) · [进程故障测试](src/test/java/com/jadecode/acceptance/FirstReleaseFaultBaselineTest.java) |
| 工具执行与授权 | [Coding 工具](src/main/java/com/jadecode/coding/tool/) · [SandboxToolExecutor](src/main/java/com/jadecode/harness/runtime/SandboxToolExecutor.java) · [Go Worker](worker/README.md) |
| 上下文与长期记忆 | [上下文组装和压缩](src/main/java/com/jadecode/harness/context/) · [Task 记忆维护](src/main/java/com/jadecode/harness/task/) |
| 候选验收与返修 | [验收协调器](src/main/java/com/jadecode/harness/verifier/StandardVerificationCoordinator.java) · [验收流程测试](src/test/java/com/jadecode/harness/verifier/VerificationFlowTest.java) |
| 本地工作台 | [HTTP 与 SSE](src/main/java/com/jadecode/app/web/) · [前端资源](src/main/resources/web/) · [浏览器测试](web-tests/) |

### 运行测试

Java 测试使用固定模型回复。完整回归包含真实 Docker 容器和进程故障测试，请先构建沙箱镜像。

```bash
mvn -B clean verify
```

<details>
<summary><strong>Worker 和评测框架</strong></summary>

Worker 单元测试使用 Go 1.25，评测单元测试使用 Python 3.12。

```bash
(cd worker && go test ./...)
python3 -B -m unittest discover -s eval/tests -v
```

</details>

<details>
<summary><strong>Web 工作台与正式服务</strong></summary>

需要 Node.js、npm 和 Chromium。Playwright 默认启动固定数据服务，覆盖会话创建、审批与取消、断线重连、记忆编辑和实时预览。运行前先关闭手动启动的预览服务，释放端口 34567 和 34568。

```bash
cd web-tests
npm ci
npx playwright install chromium
npx playwright test
npm run test:real
npm run test:cleanup-probe
```

`test:real` 使用固定模型脚本、真实 Java 服务和 Docker，分别创建两份临时状态目录和工作区。浏览器测试和 Docker 清理都成功后才删除临时目录。失败时保留数据库、日志和证据路径。`test:cleanup-probe` 单独验证清理失败的处理。

</details>

<details>
<summary><strong>Java 格式化与提交约定</strong></summary>

[VS Code 工作区](JadeCodeII.code-workspace)和命令行共用 [Eclipse Formatter 配置](java-formatter.xml)。命令行使用本机 VS Code Java 扩展内置的 JDT Formatter，可通过 `JADECODEII_JAVA_EXTENSION` 指定扩展目录。

```bash
python3 scripts/format-java.py --check src/main/java/com/jadecode/app/LocalServiceMain.java
```

去掉 `--check` 会写回文件。提交前的格式化时机、JavaDoc 和验证要求见[项目维护说明](AGENTS.md)。

</details>
