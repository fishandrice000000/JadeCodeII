# 专项实验

[固定补丁 Verifier 回放](verifier_replay.py)接收题目、补丁、预期 SHA256、用户目标与 Jade 服务配置。实验从固定代码起点还原候选，受理一条消息，等待该 Run 的第一份 Verifier 报告及副本清理，记录原生回执与 Trace，并核对前后补丁摘要。

```sh
python3 -m eval.experiments.verifier_replay --offline --service /path/to/scripted-service.json \
  --case /path/to/case.json --patch /path/to/candidate.diff --sha256 <补丁摘要> \
  --prompt '验收当前候选' --output /path/to/new-replay
```

服务配置应使 Executor 提交已有候选。若它改动候选，实验显示 `INCOMPLETE`。新增同类样本可更换输入与服务配置。需要新的停止条件或干预时，可在本目录编写 Python 脚本组合 [Jade 适配器](../agents/jade/__init__.py)、[工作区](../engine/workspace.py)与[独立判分](../grading/__init__.py)。常规编码对照直接调用[标准试次](../engine/trial.py)。

[外部容器池配对实验](sandbox_pool/README.md)使用脚本模型和真实 Docker 对比逐调用删除、Session 内复用和 Task 内复用，归档整场任务、工具派发与容器回收的原始证据。

[库存接手服务](../cases/inventory-replay/README.md#现行专项启动)在隔离分支中选择已发布或空记忆视图，并在 Verifier 首次请求前封存候选。第 27 批配对流程用原提交复核。

## 压缩证据采集

专项驱动可导入下列函数，基于一个 Executor Run 核对压缩生成、发布和后续模型输入。在专用状态库初始化后、受理首个 Run 前调用 `install_capture`。服务停止并封存 Trace 后，用 `collect` 只读复核。两处路径均为绝对 `Path`。

```python
from eval.experiments.compaction import collect, install_capture

install_capture(trial_database)
# 发送指定用户消息，等待 Run 结束并封存 Trace。
evidence = collect(trace_database)
```

证据包含各次压缩尝试、摘要正文、文件清单和覆盖端点，并区分摘要首次进入准备输入、首次实际发送和首次收到回复。新专项的源码清单登记 `eval/experiments/compaction.py` 与 `eval/agents/jade/metrics.py` 的路径和 SHA-256。标准试次的 Python 驱动摘要按标准包的文件计算，压缩采集表和触发器由专项显式安装。[压缩采集器](compaction.py)

## 历史定位

[历史实验](history/README.md)收录旧研究设计、冻结脚本和既有数据的来源。
