# 同一检查点分叉对照

把同版 Jade 试次停在两条外部消息之间。共同前缀只跑一次，后续各分支都从这份检查点恢复。在同一 Session 继续，或在同一 Task 下按原题新建下一 Session。保持题面、消息序号、工作目录绝对路径、Git 基线和判据。分支串行独占运行，分别取得数据库、请求和容器身份。Pi 仍使用[标准评测](../README.md)。

## 本地固定回复验收

使用 Python 3.12、Git、JDK 21、Maven 本地缓存、Docker 以及本机的 `jadecodeii-sandbox:dev` 和 `jadecodeii-gatekeeper:dev`。先按[题目说明](../cases/README.md)准备配置合并和库存题的起始仓库。固定回复只创建少量标记文件，使用专门的标记文件判据。验收覆盖正式入口与实验入口、同 Session 及跨 Session 恢复、只在容器内存在的状态、记忆、额度和跨 Run 压缩。运行前为输出选择不存在的目录。

```sh
python3 -B -m unittest discover -s eval/tests
python3 -B -m eval.testing.fork_smoke --output tmp/fork-smoke
python3 -B -m eval.fork inspect tmp/fork-smoke/config/prefix
python3 -B -m eval.fork report tmp/fork-smoke/config/experiment
```

## 封存与实验

以下命令复用验收生成的配置合并题和固定回复脚本。模板中的模型脚本相对于模板所在目录解析。替换为自己的题目或模型时，需要同时准备相应的镜像、服务模板、判据和模型输入。Java 评测入口在临时目录编译，`--offline` 禁止 Maven 联网解析依赖。调用真实模型还需逐次明确传入 `--allow-real-model`。模板或环境提供凭据，实验声明不接收凭据。

```sh
python3 -B -m eval.fork capture --offline --case tmp/fork-smoke/config/case.json \
  --service tmp/fork-smoke/config/template.json --after-message 3 --output tmp/config-r3
python3 -B -m eval.fork inspect tmp/config-r3
```

将以下声明保存为 `tmp/memory.json`。路径相对于声明文件解析。两支都固定在封存版本，直接比较 Executor 能否使用已有记忆。每轮都从共同原件恢复，偶数轮反向执行。

```json
{
  "id": "memory",
  "question": "固定检查点版本时，提供已发布记忆是否影响后续交付？",
  "checkpoint": "config-r3",
  "repeat": 2,
  "order": "alternating",
  "continuation": {"throughMessage": 5},
  "branches": [
    {"id":"on","interventions":{"taskMemory":{"visibility":"VISIBLE","version":"FIXED"}}},
    {"id":"off","interventions":{"taskMemory":{"visibility":"HIDDEN","version":"FIXED"}}}
  ]
}
```

```sh
python3 -B -m eval.fork check --offline --experiment tmp/memory.json --service tmp/fork-smoke/config/template.json
python3 -B -m eval.fork run --offline --experiment tmp/memory.json --service tmp/fork-smoke/config/template.json \
  --output tmp/config-memory
python3 -B -m eval.fork report tmp/config-memory
```

`check` 不受理消息，逐支展开配置、差异与预算，检查基础版本、原件、镜像及干预前提。每次 run 使用新目录。检查点、同级专用隐藏目录和模板、脚本、起始仓库应留在原路径。保留的占用标记表示环境未确认清理完成，先根据日志和资源登记检查现场。不要直接删除标记后复用工作目录。

- `repeat` 默认 1，`order` 可选 alternating 或 fixed。默认执行到原题末尾，`throughMessage` 是包含在内的全局序号。每个实验至少两个不同 id 的分支，空条件用于 A/A。
- `settings` 支持[服务设置白名单](../java/fork/ForkServicePlan.java)中的整数点路径，例如 `{"execution.executorReplyLimit":1}`。预检另列 Executor、Verifier、Rollout、Curator、Compaction 的有效预算。
- `components` 可选 `{"contextCompactor":"standard"}` 或 `{"contextCompactor":"retain-none"}`。后者使用保留零个完整 Turn 的压缩器，不能同时覆盖 `execution.retainedCompleteTurns`。没有触发压缩时，报告明确列出未调用。
- `interventions.taskMemory` 同时指定可见性 VISIBLE 或 HIDDEN 以及版本 FIXED 或 LATEST。FIXED 限定版本上界，LATEST 跟随后续发布。隐藏模式保留任务身份、共享目标、约束与工具定义，限制新目录、提醒、搜索与精读。既有用户输入、工具结果、模型回复与摘要仍可能提及相关信息。两支都继续执行后台维护。显式记忆对照要求检查点中存在可见条目。
- 新数值变量需要校验实际配置和生效位置。新增组件或联合干预还要在[评测装配](../java/fork/ForkServiceMain.java)、[声明](plan.py)、[观测](observations.py)和[报告](report.py)中定义作用范围与生效证据。扩展源码和基础构建分别留摘要，基础实现或依赖不一致须重新封存。一个实验内保持同一构建。

## 证据与结论

`checkpoint.json` 和 `checkpoint.sha256` 最后发布，串起完整工作树、停机 SQLite、发布覆盖、前缀交付与需要的容器文件系统。每个试次分别保存 `restore.json`、`effective.json`、`policy.json`、`trace.sqlite`、消息、交付、判分与清理回执。只有目标 Session 实际创建首个主容器时才有 `seed.json`。Verifier、其他 Session 使用自己的基础环境。外部授权、工具联网、额外卷和缓存挂载不在支持范围。避免向不受信任的来源开放归档，目录中可能有源码、模型输入、工作树和容器内文件。摘要用于检查完整性，不能替代来源认证。

`report` 只读重算，不依赖在线服务。实验目录中的 `experiment.json` 是展开的声明，`run.json` 记录实际顺序、试次、构建与原件摘要。`report.json` 的 `prefix` 单列前缀与排空成本，`trials` 只计新增调用，`validRounds` 仅包含全部分支证据有效的轮次，`byBranch` 汇总同批有效轮，`pairs` 列出每两支共同有效的轮次。VALID 表示证据满足对照要求，INVALID 表示发现矛盾，UNCONFIRMED 表示证据不足或尚未执行。业务失败、回复额度耗尽、正式验收与判分错误分别查执行终态和阶段回执。重复同一前缀的结果只适用于该现场。

前缀的 `drain.json` 须达到 COMPLETE，允许主动追赶未覆盖的证据。分支关停只等已经触发的维护轮和合并轮退出，回执为 SETTLED，仍有未发布材料时在 `shutdown.pendingTasks` 列出。分支 `usage` 包含关停等待期间的实际调用，`shutdown.includedUsage` 是其中的子集，不重复相加。不要把未发布的材料视为下一次可用的记忆。

消息 2 的交付属于本例前缀，消息 4 与 final 在各支独立封存，全都相对于同一题目起始树。已有阶段可通过[标准复判命令](../README.md#运行与复判)另行判分，保留原归档。固定补丁 Verifier 回放和崩溃后的原 Run 续跑见[专项评测](../experiments/README.md)。
