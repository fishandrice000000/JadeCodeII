# 长程编码 Agent 评测

从仓库根目录使用 Python 3.12。一次编码试次固定起始提交和分组题面。执行器在每条用户消息得到终态回执后检查交付点，封存相对起始树的二进制 Git 补丁，再推进下一条消息。独立判分器逐阶段在新的起始树上应用补丁。

## 运行与复判

```sh
python3 -m eval.benchmark run --agent jade --offline --service local-service.json \
  --case path/to/case.json --batch path/to/new-batch
python3 -m eval.benchmark report path/to/trial
python3 -m eval.benchmark report --batch path/to/batch
python3 -m eval.benchmark regrade --trial path/to/trial --stage final \
  --case path/to/alternate-case.json --output path/to/new-grade
```

`--case` 可重复，`--repeat` 控制每题试次数，`--parallel-cases` 控制不同题目的并发。Jade 使用 JDK 21、Maven 和本机执行镜像。`--offline` 使用 Maven 缓存，真实模型另需 `--allow-real-model`。Pi 使用 `--agent pi --pi-image <镜像> --allow-real-model` 和环境变量 `OPENCODE_GO_API_KEY`。Pi 镜像需包含固定版本的 RPC 入口与本机代理，构建函数见 [Pi RPC](agents/pi/rpc.py)。使用固定供应商回复时，可通过 Python 向 `PiAgent` 传入请求函数。新批次和每次复判各使用单独输出目录。批次的 `summary.json` 按题目与 Agent 列出状态、阶段成绩、耗时及原始证据位置。

## 包与接入

| 模块 | 职责与入口 |
| --- | --- |
| [题目](cases/README.md)与[题目解析](engine/case.py) | 准备 starter、会话题面、交付消息序号、判分命令及隐藏资源。判分器依赖的额外文件在 `grader.files` 中声明。 |
| [试次](engine/trial.py)与[批次](engine/batch.py) | `run_trial(read_case(path), agent, archive)` 运行一场；执行器控制同一工作区中的消息顺序、交付与判分时机。 |
| [Jade](agents/jade/__init__.py)与[Pi](agents/pi/__init__.py) | 接入者提供 `name`、试次上下文 `start`、会话上下文 `session(number)` 和 `submit(prompt, receipt, persist)`。请求标识在发送前落盘，适配器登记原生执行、试次内的证据路径和终态；需要查验原生协议时在 [evidence](agents/evidence.py) 增加核验。 |
| [工作区](engine/workspace.py)与[归档](engine/archive.py) | 创建独立工作区、导出补丁、核对交付与消息。Jade 的同 Task 续接、/goal 以及发布门槛由 Jade 适配器执行。 |
| [判分](grading/__init__.py)与[报告](reports/trial.py) | `judge` 根据新归档复判，`judge_patch` 接收独立补丁、来源标识及预期 SHA256。判据版本包含命令、声明资源、题目来源和判分执行代码的摘要。命令退出码 0、1 分别对应通过与测试失败，其他退出码对应判分错误。 |
| [SlopCodeBench](suites/slopcodebench/grader.py) | 提供资源校验、候选容器隔离、上游 pytest/JUnit 逐例结果和[参考程序验收](suites/slopcodebench/reference.py)。每题的 `rules.json` 定义入口、阶段表、静态资源和参考程序文件。 |
| [检查点分叉](fork/README.md) | 同版 Jade 在外部消息间封存，串行派生独立试次，对比设置、组件或记忆可见性，复核同一现场的阶段交付和实际请求。 |
| [专项实验](experiments/README.md) | 固定补丁验收、外部容器对照、压缩证据采集与[随机中断续跑](experiments/README.md#随机中断与原-run-续跑)。 |
| [测试](tests/test_trial.py)与[固定回复](testing/fixtures.py) | 常规回归使用临时 Git 和 SQLite。正式服务及容器的固定回复验收见[集成入口](testing/native_smoke.py)。 |
| [镜像](images/README.md)、[服务模板](profiles/README.md)与[标准 Java 入口](java/BenchmarkServiceMain.java) | 标准 Java 入口接收服务模板、展开配置、源仓库、试次 Workspace、可选镜像覆盖、真实模型许可、可选故障目录和重启标记。 |

## 从分数追回证据

`grades/<stage>/grade.json` 给出判据摘要、交付 ID、补丁 SHA256 和日志；支持逐例判分的题目还提供 `details/summary.json`。`deliveries/<stage>/delivery.json` 给出起始提交、消息序号、请求标识和适配器的原生执行引用。同目录的 `patch.diff` 为实际交付物。

`messages/<序号>.json` 和 `manifest.json` 对应本次消息与固定题面。Jade 可由请求 ID 在 `trace.sqlite` 对上 Session、用户消息和原始 Run；Pi 可在会话的 `events.jsonl` 中对上 RPC 受理及结束行。Jade 的运行期 Verifier 报告归入 Trace。`report` 读取成绩时核对消息、原生证据、补丁及判分回执。

Jade 的 `jade.json` 保存展开后的脱敏配置、启动入口与配置展开代码的摘要。标准 Python 驱动摘要包含 `benchmark.py`、`engine`、`agents`、`grading` 和 `reports` 中的源码。[压缩采集器](experiments/compaction.py)由专项调用方单独登记文件摘要。

`result.json` 记录各阶段状态。尚未到达的交付点显示 `NOT_REACHED`，已到达但补丁采集失败显示 `CAPTURE_ERROR`，提前结束时可从 `partial.diff` 查看现场。使用已有交付复判可更换判据，同时保留原判分回执。重新运行 Agent 会获得一个新的试次 ID 和执行记录。模型输出、外部命令与环境均可能影响两次试次的结果。

## 验证

```sh
python3 -m unittest discover -s eval/tests -v
python3 -B eval/cases/context-wait/prepare.py
python3 -m eval.testing.native_smoke --case eval/cases/context-wait/config/case.json \
  --pi-image <本机固定镜像ID> --output path/to/new-smoke
python3 -m eval.suites.slopcodebench.reference --case path/to/prepared/case.json \
  --output path/to/new-reference-check
```

正式进程的固定回复验收需要本机 Worker 与 Pi 镜像、已编译的 Java 类和 `target/benchmark-classpath.txt`。可先调用 `python3 -c 'from eval.agents.jade.service import build_service; build_service(True)'`。这项验收使用配置合并题的五条原题面，换用检查交付时刻的测试，再用一份新补丁回放 Verifier。[镜像准备](images/README.md#task-上下文场景)
