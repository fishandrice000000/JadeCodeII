# 外部只读工作区容器池实验

本实验用本地脚本模型经正式 HTTP 入口交替驱动同一 Task 的多个 Session。Java 服务、SQLite、Docker 和 Go Worker 都实际运行。执行方式沿用 [Jade 适配器](../../agents/jade/__init__.py)，原始记录按批次、场景、配对序号和策略归档。

## 运行

在项目根目录运行。宿主需要 JDK 21、Python、Git、Docker、可离线使用的 Maven 依赖，以及本地执行镜像和构建可信 Worker 所用的镜像（见 [Worker Dockerfile](../../../worker/Dockerfile.proxy)）。每次运行指定新的输出目录。

```sh
python3 -m eval.experiments.sandbox_pool run --smoke --output eval/results/pool-smoke
python3 -m eval.experiments.sandbox_pool run --output eval/results/pool-full
python3 -m eval.experiments.sandbox_pool report eval/results/pool-full
```

可重复传入 `--scenario` 只选择部分场景，`--pairs 1` 可按正式工作量进行一轮验收，`--image` 选择本机已有的执行镜像。默认完整计划共 474 场独立服务试次，按配对串行运行。三策略轮换六种排列，两策略交替先后。每场独立创建服务、状态库、工作区和目录授权。镜像已在本地，宿主页缓存沿用操作系统的实际状态。所有场次通过相同的本地审批驱动取得权限。请求、审批及其状态变化均可从归档 Trace 追溯。

| 场景 | 工作负载 | 默认对数与策略 |
| --- | --- | --- |
| `sdk` | 两个固定接口仓库，三个 Session 按 A、B、C 顺序各执行两次 Run，共 30 次外部调用，最后修改主工作区的 SDK 适配器。宿主独立执行契约检查。 | 18 组三策略配对 |
| `read_file`、`grep`、`shell` | 读取固定契约正文、在仓库定位指定文件和行号、对固定文件集计算校验和。每场先让第一个 Session 取得授权并完成一次预热，测第二个 Session 的一次相同访问。 | 每种工具 60 对，逐次删除与 Task 复用 |
| `concentrated`、`mixed`、`unique` | 30 次只读访问，依次覆盖 2 个常用根、2 个常用根加 6 个一次性根、30 个不同根。按每 5 次调用一个 Run 交替使用两个 Session。 | 每种分布 10 对，逐次删除与 Task 复用 |

`--smoke` 覆盖全部策略和配对类型。SDK 缩到 12 次调用，目录分布缩到 10 次，每个场景一组。报告会记录该标记。

## 计量与正确性

- SDK 整场计时从首次提交前开始，到宿主契约检查通过为止。分布试验计时到最后一次 Run 完成，首次访问新根的自动审批也在窗口内。每场核对所有工具回执、所属 Session、批准根和每次接管的代次。
- 单次工具记录服务登记、可信 Worker 在目录核验后进入工具分派、分派返回、结果提交和容器停放五个时间点。Worker 与 Java 在同一台 Linux 主机上使用毫秒墙钟，发生顺序异常时试次失败。报告给出登记到 Worker 分派、Worker 分派到结果入库、第二个请求提交到容器停放三个窗口。后一个窗口截止于停放登记，逐次删除策略紧随其后的物理删除计入该场的 Run 总耗时。
- Docker 事件按物理 ID 核对完整的创建、启动、停止和销毁序列。停机峰值按 `die` 到下一次 `start` 或 `destroy` 之间的外部容器数量统计。结束时用 `docker inspect --size` 检查实际挂载根、只读属性、停止状态及可写层字节数。探针在每条外部调用中也检查实际只读挂载。预热调用在单次命中的计数和延迟外，其物理事件留在归档。
- 前台计时结束后，使用[生产 GC 入口](../../java/SandboxPoolGc.java)在本场独占数据库上以零闲置期限回收。GC 耗时只覆盖回收循环。目录分布场只使用外部容器，SDK 场的 GC 还可能回收已完成 Run 的主容器。失败回执保留，服务退出时仍按 SQLite 登记执行定向清理。

## 文件与归档

| 组件 | 职责 |
| --- | --- |
| [入口](__main__.py)与[独立构建](build.py) | 固定批次计划和顺序，用当前源码及已编译服务类构建独立测量版本。 |
| [逐次删除](per-call.patch)、[Session 隔离](session.patch) | 两个可审阅的对照差异。逐次删除只处理本次外部容器，Session 组给外部归属键增加 Session ID。Task 组沿用当前实现。所有策略使用同一套目录授权、停机及物理身份检查。 |
| [可信镜像选择](probe-image.patch)与[Worker 计时](worker.patch) | 三组使用同一份按镜像 ID 固定的探针，时间戳和只读核对结果进入本次调用的结构化工具结果正文。源码补丁只应用于独立构建目录，构建探针镜像不替换服务镜像标签。 |
| [工作负载](workload.py)、[服务试次](trial.py)、[证据核验](evidence.py) | 生成固定回复，提交消息及目录授权，关联原生 Run 和工具回执，核对工作区、时钟及 Docker 事件。 |
| [配对报告](../../reports/sandbox_pool.py)与[离线测试](../../tests/test_sandbox_pool.py) | 核对证据摘要、配对编号及工作负载，再计算组别中位数、配对差值中位数与更快场数。 |
| [包入口说明](__init__.py) | 标识本专项实验包。 |

批次根目录的 `plan.json` 保存预定的每个场次，`build.json` 保存版本、源码与补丁摘要和镜像 ID。场次的 `model.json`、`workload.json`、逐条消息和 `trace.sqlite` 记录输入、授权与服务执行。SDK 场另存通过宿主检查的 `adapter.py` 和 `grader.log`，使用[版本化的 SDK 题目](../../cases/sandbox-sdk/README.md)。从 `calls.json` 可回查每次调用的 Docker ID、代次和时刻。用 `events.json` 对应物理生命周期，再看 `result.json` 的单场指标。离线 `report` 重新生成 `summary.json`，未完成的批次标记为 `INCOMPLETE`，缺少一侧的配对不进入相应比较。

返回[专项实验索引](../README.md)。
