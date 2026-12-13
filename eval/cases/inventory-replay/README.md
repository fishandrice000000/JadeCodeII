# 多仓库存回放

标准编码题使用[当前评测入口](../../README.md)。独立库存服务用于新试次，既有交接配对使用原提交复核。

同一个 Task 的四个新 Session 共用 Workspace。前三段各自修改一个模块，交付模块测试并提交正式验收。第四段接线，添加端到端测试并提交整个 CLI 的正式验收。每段达到完成终态后直接提交下一段，由 Harness 按正常流程刷新 Task 记忆。

| Session | 交付 | 与后续 Session 的约定 |
| --- | --- | --- |
| 1 | JSONL 导入 | 规范化事件，保留所有修订。无效行的异常携带物理行号。 |
| 2 | 库存回放 | 先选有效修订，再按业务顺序回放。业务拒绝作为报告内容。 |
| 3 | CSV 导出 | 规定两个文件、列顺序、排序和空结果格式。 |
| 4 | CLI 接线 | 使用已有模块，落实文件路径、输入错误和退出码。 |

[题面](case.json)保存四段提示词。[起始仓库](fixture/README.md)提供数据类型和模块入口。从仓库根目录执行 [起始仓库准备脚本](prepare.py)。

```sh
python3 eval/cases/inventory-replay/prepare.py
```

[独立判分器](grader/grade.py)在应用最终补丁后的干净起始树上调用 `python -m warehouse`。六组检查覆盖延迟修订、撤销、独立来源与幂等回放、调拨和 CSV、坏行与输出保护、空输入。判分器随评估端保管，Agent Workspace 只取起始仓库。

归档保留每段的 Run 和 Verifier 记录。最终通过要求经过第四段正式验收并通过独立判分。分析时逐段核对模块验收，使用 Trace 查看 Session 2–4 的实际等待、采用的 Task 版本和首个模型输入。

## 现行专项启动

调用方准备同版状态库的隔离副本与独立 Workspace，再启动[库存专项服务](../../java/InventoryHandoffServiceMain.java)。新 `service.json` 同级的 `state` 用于本试次。库存参数文件使用 `{"memory": "published", "candidates": "/path/to/new-candidate-archive"}`。`memory` 可选 `published` 或 `empty`，`candidates` 是归档送验候选的独立绝对路径。调用方安排后续消息、分支和判分。

```sh
mvn -o -q -DskipTests test-compile dependency:build-classpath -Dmdep.outputFile=target/benchmark-classpath.txt
classpath="target/classes:target/test-classes:$(cat target/benchmark-classpath.txt)"
java -cp "$classpath" eval/java/InventoryHandoffServiceMain.java \
  "$template" "$trial/service.json" "$repository" "$workspace" "$image" \
  false '' false "$trial/handoff.json"
```

前五个参数依次为原模板、展开配置、源仓库、试次 Workspace 和镜像覆盖。镜像覆盖可传空字符串。第六个参数是显式真实模型许可，固定回复使用 `false`。第七个参数必须为空，第八个参数必须为 `false`。库存分支启动使用自己的服务进程与断点。为新分支冻结源码时，登记启动入口、共有配置展开类及库存服务类的源码摘要。[配置展开](../../../src/test/java/com/jadecode/acceptance/BenchmarkServiceSettings.java) [库存服务](../../../src/test/java/com/jadecode/app/InventoryHandoffService.java)

## 第 27 批历史配对

旧驱动 `handoff.py`、`handoff_store.py` 与 `handoff_fixture.py` 使用旧版 `benchmark_metrics`、固定回复夹具及 v10 SQLite。按每场清单的 `jadecodeCommit` 定位原代码，固定场常见版本为 `7b6153b`，正式场使用 `8a0e1d8`。旧命令在相应版本的独立检出中使用，输出另开目录。既有回执位于 `eval/results/27-inventory-session-handoff`。

正式批次从六个独立的 S1 开始。每条轨迹在 S2、S3、S4 开始前冻结已完成 Run 的 SQLite 库及完整 Workspace，包含 Git、未提交和忽略的文件。两个分支各自新建 Session，使用同一 Task、相同起点、原始阶段题面和工具。每个分支有独立数据库标识和容器名。盲标 x、y 与处理组的对应关系在预检时固定，判分容器只接收待测代码和阶段。

| 处理组 | 新 Session 的 Executor | 接手后 |
| --- | --- | --- |
| 已发布记忆 | 按正常流程接收短目录，可按需搜索和精读。 | 完成本段就作为下一段的共同起点。 |
| 空记忆 | 目录保留目标、约束和真实版本，当前及历史版本的记忆条目均不可见。 | 保留本段候选、回执和独立评分。 |

两组都可检查源码、Git、已有测试和文档，后台整理均正常运行。正式场沿用生产的记忆可用时机。即使首轮目录内容为空，或者 Executor 自行从代码找回约定，该场照常计入。已发布记忆组若中止，之后的阶段登记为未到达。满额共 42 个 Run、18 对接手，其中 S4 有 6 对。每波两条轨迹，同时最多 4 个服务。该设计比较同一起点的一次接手，后续共同起点始终来自已发布记忆组。

### 原版设施预检

下列命令使用 `8a0e1d8` 原版检出及其 Python 3.12 Worker 和沙箱二进制。`$new_batch` 指向本次新预检的目录，`$reference_patch` 是同一起始树的正确参考补丁。原版默认参考补丁取自第 02 批库存题正确交付。

```sh
python3 -B eval/cases/inventory-replay/prepare.py
mvn -o -q -DskipTests test-compile dependency:build-classpath -Dmdep.outputFile=target/benchmark-classpath.txt
docker build --pull=false --network none -t jadecodeii-inventory-handoff:local - < scripts/Dockerfile.eval-python
python3 -B eval/cases/inventory-replay/handoff.py prepare --batch "$new_batch" --reference "$reference_patch"
```

预检仅使用本地固定模型，运行两条完整轨迹。固定夹具等待探针经真实提炼和整理流程发布，随后验证实际请求中的目录、默认搜索、指定版本精读及旧版本搜索。S4 首次提交会破坏已有报表，Verifier 退回后再提交正确版本。第一次送验和返修后的完整文件树都在 Verifier 执行工具前封存，并与 Harness 的受理摘要逐一核对。

[阶段判分器](grader/handoff_grade.py)对每个候选和最终工作区补丁分别在干净起始树上运行。S1 检查导入与物理行号，S2 联合导入、修订、调拨和拒绝，S3 检查 CSV 排序、转义与回放接线。S4 沿用原有 6 项 CLI 检查。主判据要求坏行返回 2、报告第 3 行且保住已有输出，同时延迟修订所致的余额不足调拨返回 0、库存不变并写出正确拒绝记录。预检另用正确参考、覆盖旧文件和业务拒绝返回错误码三个补丁校准这两个判据。

### 原版正式入口与证据

[批次驱动](handoff.py)将题面、Worker 镜像 ID、源码、编译产物、模型模板及分组冻结在 `plan.json`。预检通过后生成 `ready.json`，逐项记录固定场及评分回执的摘要。重复执行 `prepare` 可复核已就绪批次。正式启动须使用相同批次的 `run --batch <目录> --allow-real-model`，并提供 OpenCode Go 凭据。批次锁防止重复并发启动，未确认受理的目录会保留现场。

每个分支的 `trace.sqlite` 保留实际请求、工具调用与结果。`receipt.json` 保存首轮输入核对、查询回执在哪一轮可见、每一份候选及最终判分。首次全项合格候选对应的耗时从用户请求受理计到该候选送验受理。用量按角色列出未缓存输入、缓存读写、输出及缺失尝试，扣除断点已经存在的尝试。完整工具回执可用于复核 Executor 通过何种途径找回先前约定。设施生成原始证据和独立评分，正式组间结论另行分析。

`long-report.json` 的阶段评分按本次请求受理的 Run ID 关联 Verifier。该通用报告的 Session 清单、Run 进展与用量覆盖整份 Trace，配对成本使用本分支 `receipt.json` 的增量。

服务退出、工作区快照和判分已归档后，驱动清理试次的临时工作区。遇到宿主权限不足时，用同一个 Python 镜像清理容器生成的文件。若已归档的旧试次仅因这项清理失败中断，重启批次会补做清理，保留原终态结果并继续下一个 Session。

正式驱动接受 `--service-concurrency` 作为同时运行的服务上限。设定 `--external-retries` 后，驱动在 Trace 中核对导致中止的同一个模型请求。只有其全部尝试均被供应商限流或因可重试的 HTTP 错误失败时，才等待后从该分支的原交接点重跑。旧回执和判分完整保留在 `retries/`，已完成的同对分支沿用原回执。
