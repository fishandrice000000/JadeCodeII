# 专项实验

[固定补丁 Verifier 回放](verifier_replay.py)接收题目、补丁、预期 SHA256、用户目标与 Jade 服务配置。实验从固定代码起点还原候选，受理一条消息，等待该 Run 的第一份 Verifier 报告及副本清理，记录原生回执与 Trace，并核对前后补丁摘要。

```sh
python3 -m eval.experiments.verifier_replay --offline --service /path/to/scripted-service.json \
  --case /path/to/case.json --patch /path/to/candidate.diff --sha256 <补丁摘要> \
  --prompt '验收当前候选' --output /path/to/new-replay
```

服务配置应使 Executor 提交已有候选。若它改动候选，实验显示 `INCOMPLETE`。新增同类样本可更换输入与服务配置。需要新的停止条件或干预时，可在本目录编写 Python 脚本组合 [Jade 适配器](../agents/jade/__init__.py)、[工作区](../engine/workspace.py)与[独立判分](../grading/__init__.py)。常规编码对照直接调用[标准试次](../engine/trial.py)。

[外部容器池配对实验](sandbox_pool/README.md)使用脚本模型和真实 Docker 对比逐调用删除、Session 内复用和 Task 内复用，归档整场任务、工具派发与容器回收的原始证据。

## 压缩证据采集

专项驱动可导入下列函数，按触发压缩的 Executor Run 分组核对压缩生成、发布和后续模型输入。在专用状态库初始化后、受理首个 Run 前调用 `install_capture`。服务停止并封存 Trace 后，用 `collect` 只读复核。两处路径均为绝对 `Path`。

```python
from eval.experiments.compaction import collect, install_capture

install_capture(trial_database)
# 发送指定用户消息，等待 Run 结束并封存 Trace。
evidence = collect(trace_database)
```

返回的 `runs` 逐项列出工作及验收。覆盖端点可在同一 Session 的早期 Run，摘要首次进入模型请求也可在后续 Run。证据包含各次压缩尝试、摘要正文、文件清单和覆盖端点，并区分摘要首次进入准备输入、首次实际发送和首次收到回复。新专项的源码清单登记 `eval/experiments/compaction.py` 与 `eval/agents/jade/metrics.py` 的路径和 SHA-256。标准试次的 Python 驱动摘要按标准包的文件计算，压缩采集表和触发器由专项显式安装。[压缩采集器](compaction.py)

## 随机中断与原 Run 续跑

[中断专项](recovery.py)使用固定模型回复、正式服务、SQLite 与真实 Docker Worker。先准备 JDK 21、Maven 离线缓存和默认的 `jadecodeii-sandbox:dev`，再从仓库根目录指定新目录运行。

```sh
python3 -m eval.experiments.recovery --seed 16 --count 2 --interval 0.25 1.0 \
  --output /path/to/new-recovery
```

全程只提交一条用户消息。在同一个 Run 中，Worker 每轮执行一条预授权的离线 Shell，写入本轮标记后等待。脚本在标记出现并核对活跃尝试后才开始计时。每次延迟从指定秒数区间独立抽取，种子决定抽样序列。编译、服务重启和 Worker 启动均不计入。脚本只向自己创建的 Java 子进程发送 SIGKILL，检查退出码，再用原服务配置和状态目录重启。

`result.json` 记录消息回执、每次抽样、实际等待时间、进程退出码和前后进展。每次重启都必须找到原 Task、Session、消息和 Run，确认中断调用产生一条结果未知的回执、没有重做，且后续模型回复已经提交。最后还要核对 Run 完成和每个标记恰好写入一次。每代服务分别留存日志，完成后生成 `trace.sqlite`。这个场景仅覆盖离线 Shell 在途时的恢复，不能据此估计真实模型长程任务的恢复率。

判定只统计与原 Run 的 Executor 回复关联的工具调用。服务重启时也会补扫 Task 记忆。固定脚本按编号依次尝试读取材料和提交空改动，先前版本的材料和基线会被 Curator 拒绝。全库工具回执可能因此包含失败记录。此专项不验收后台记忆发布。

返回[评测说明](../README.md)。
