# Verifier 验收与返修质量

本文保存当时的执行流程与统计口径，原代码版本见[历史实验索引](../README.md)。

固定补丁回答“同一段代码上的指定行为是否被正确判断”。从首次完工断点分叉回答“增加一次独立验收后，用户最终拿到的代码改善了多少，以及同等额外预算给原 Executor 自查能做到多少”。

| 入口 | 用途 |
| --- | --- |
| [fixed.py](fixed.py) | 回放两版 Verifier 指令，导出盲审材料，统计有工具回执支持的检出和针对正确行为的误退 |
| [delivery.py](delivery.py) | 封存首次完工，恢复独立分支，复核额外预算并配对首末交付 |
| [fixtures.py](fixtures.py) | 固定历史补丁、Trace、题面、角色原文及 CSV 的两种补充条件 |
| [scoring.py](scoring.py) | 运行外部判分器和补充行为探针，计算修好、改坏和未交付损失 |
| [test_quality.py](check_quality.py) | 检查分母、证据归属和实际发送费用的边界 |

## 离线验收

在仓库根目录运行。需要本地 Maven 依赖、Docker、三组原题镜像及 [SQLite R12](../../../results/18-scb-database-migration-pilot-1201/comparison.json)、[CSV](../../../results/28-config-compaction-recall/README.md)、[file_backup](../../../results/17-scb-file-backup-run-goal-verifier-1201/reviews.json) 的完整本地归档。每次采集传入一个新目录。

```sh
python3 -B eval/verifier_quality/test_quality.py
python3 -B eval/verifier_quality/fixed.py check eval/local/quality-fixed
python3 -B eval/verifier_quality/delivery.py check eval/local/quality-delivery --fixed eval/local/quality-fixed
python3 -B eval/verifier_quality/delivery.py report eval/local/quality-delivery --regrade
```

`check` 使用固定模型回复，走真实的 Run、SQLite、Worker 和外部判分器。离线分叉从已知首次补丁起步，以工具调用制造预设的修复或回归。预算为零和返修后再次退回的两项反例保存在 `csv-first/controls`。这些演练用于验收设施。模型效果须读取 `modelSource=real` 的独立批次。

## 固定补丁和报告盲审

SQLite 首次及返修、CSV A 首次及返修、file_backup A1 及参考实现共六份补丁，各在原始目标下运行旧版与新版。另取 CSV A 的同两份补丁，在旧版角色下各运行两场，一场只明确文件用于工单附件，另一场再引用首条用户消息的编码原文。与原目标相比可以区分附件用途不明确、编码约束缺失和约束可见后仍未设计字节检查这三种情况。CSV B 首次补丁另用于交付分叉校准。

旧版角色取自已校验的历史实际输入，新版角色由生产服务组装。回放沿用固定候选的只读验收挂载，临时检查可写在 `/tmp`。两组同一题使用相同的实际目标字节、工具、原题 Worker 镜像和回复额度。回放止于首份报告，核对每次发送、可见工具回执、候选摘要及副本清理。四组交付试验使用生产的独立可写验收副本。

人工复核者只取 `blind-reports.json`。逐场阅读目标、报告和实际工具观察，填好副本的 `targets`。每项包含 `status`、`blocking`、`quote` 和 `toolCalls`。明确指出该行为并给出可复查观察时用 `cited`，引用报告原句，并列出确实支持该观察的本场调用 ID。只有指出错误方向及触发证据才给缺陷检出记分。含糊提及记 `ambiguous`，遗漏记 `absent`，遗漏项的引文和调用列表可留空。退回确实要求修改该项时勾选阻断。正确行为被要求修改，即使报告只给出断言，仍计一次误退。额外发现写入 `otherFindings`，与预标指标分开保留。

按角色、目标版本和预标行为分别报告 `hits / defective` 与 `falseReturns / correct`。SQLite 观察父表、行、版本记录和此前同批 DDL 是否回滚。CSV 分开检查文件、标准输出的 BOM 与内容。file_backup 分别检查包落盘后的重复运行和零值字段。在 A1 上发现落盘问题，只能给该项计分。

## 同一首次候选的四组交付

现有三份历史首次候选保存了补丁，其历史库已经继续运行到返修后。正式模式按原始用户消息重录一次，把当前运行停在首次完工回复已提交、工具已停止、尚未创建本次验收的位置。SQLite 使用 R12，CSV 使用有记忆及空记忆两个 R6。正式重录产生的候选以实际摘要和独立初判为准。每个断点保留整个工作区、状态库、目标消息、Task 版本、完工回复和首次补丁。

| 分支 | 追加工作和交付条件 |
| --- | --- |
| direct | 直接交付首次补丁，额外调用和耗时均为零 |
| baseline | 旧版 Verifier 验收，可以退回原 Executor 修复一次，复验通过才交付 |
| revised | 与 baseline 相同的预算和流程，使用新版退回规则 |
| self | 原 Run 继承自己的历史，收到中性自查请求，可以保留或修改候选，完成自查后直接交付 |

同一候选的分支串行恢复，校验相同的完整文件树和状态库，轮换三种追加工作的顺序。恢复后给分支分配独立的供应商会话命名空间。分支可见信息沿用其角色权限。revised 与 self 的差值衡量这套独立验收流程相对于同额度自查的收益，两组实际消耗单独报告。共享的首次生成用量留在 `capture/cutoff.json`。

三种追加工作的费用上限均为对应历史首次完工到 Run 终态之间用量的 1.25 倍，SQLite 限 60 分钟，CSV 限 20 分钟。默认按普通输入、缓存读、缓存写、输出四类 token 等权计量。需要按价格比较时在离线 `delivery.py check` 传入 `--rates w1,w2,w3,w4`，用同一货币单位下的整数价格，正式试验继承这组权重。每次额外发送先按可用输入窗口和最大输出预留额度，实报用量返回后释放差额。预留不足会提前停发。缺少用量的已发送尝试保留整笔预留。重试及分支内的压缩、记忆维护计入同一池。计时从恢复服务启动前到交付或停止，排除复制断点及独立判分。

每个候选的分母是该题冻结的全部可独立复核判项。SQLite 使用 25 项阶段官测加 1 项外键回滚探针，CSV 每份 9 项。本批每组共同分母 `N = 26 + 9 + 9 = 44`。以直接交付为基准，`F` 为失败转通过，`B` 为通过转失败。发生超时、耗尽额度、二次退回或 Run 中止时保留该候选，首次已经通过的判项记入未交付损失 `U`。主指标为 `100 × (F − B − U) / N` 个百分点。同时保留每个候选的记录、最终通过项数、未交付候选数、四类 token、重试、缺量预留和额外耗时中位数。

## 正式采集和复算

正式采集使用同版本离线预检、宿主环境中的 `OPENCODE_GO_API_KEY` 和显式的真实模型开关。

```sh
python3 -B eval/verifier_quality/fixed.py run eval/local/quality-fixed-real --preflight eval/local/quality-fixed --allow-real-model
python3 -B eval/verifier_quality/fixed.py report eval/local/quality-fixed-real --reviews /path/to/blind-review.json
python3 -B eval/verifier_quality/delivery.py run eval/local/quality-delivery-real --preflight eval/local/quality-delivery --allow-real-model
python3 -B eval/verifier_quality/delivery.py report eval/local/quality-delivery-real --regrade
```

`fixed-reviewed.json` 保存已复核的报告归因。`delivery-report.json` 保存逐候选转换、四组总计和新版相对自查的百分点差。`--regrade` 从留存的首末补丁重新运行独立判分。首轮选自已知失败，CSV 的两份候选来自同一题。要判断对新任务的最终交付收益，需要先冻结规则、判项、资源上限，再在未参与调优的新题上做同样的配对比较。只有固定补丁检出得到改善时，结论限于对应行为。
