# 多仓库存回放

标准编码题使用[当前评测入口](../../README.md)。

同一个 Task 的四个新 Session 共用 Workspace。前三段各自修改一个模块，交付模块测试并提交正式验收。第四段接线，添加端到端测试并提交整个 CLI 的正式验收。每段达到完成终态后直接提交下一段，由 Harness 按正常流程刷新 Task 记忆。

| Session | 交付 | 与后续 Session 的约定 |
| --- | --- | --- |
| 1 | JSONL 导入 | 规范化事件，保留所有修订。无效行的异常携带物理行号。 |
| 2 | 库存回放 | 先选有效修订，再按业务顺序回放。业务拒绝作为报告内容。 |
| 3 | CSV 导出 | 规定两个文件、列顺序、排序和空结果格式。 |
| 4 | CLI 接线 | 使用已有模块，落实文件路径、输入错误和退出码。 |

[题面](case.json)保存四段提示词。[起始仓库](fixture/README.md)提供数据类型和模块入口。从仓库根目录执行 [起始仓库准备脚本](prepare.py)。

```sh
python3 -B eval/cases/inventory-replay/prepare.py
python3 -m eval.benchmark run --agent jade --offline --service "$service" \
  --case eval/cases/inventory-replay/case.json --batch "$new_batch"
```

[独立判分器](grader/grade.py)在应用最终补丁后的干净起始树上调用 `python -m warehouse`。六组检查覆盖延迟修订、撤销、独立来源与幂等回放、调拨和 CSV、坏行与输出保护、空输入。判分器随评估端保管，Agent Workspace 只取起始仓库。

归档保留每段的 Run 和 Verifier 记录。最终通过要求经过第四段正式验收并通过独立判分。分析时逐段核对模块验收，使用 Trace 查看 Session 2–4 的实际等待、采用的 Task 版本和首个模型输入。
