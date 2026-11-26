# SWE-bench Verified

- [pytest 链式异常序列化](pytest-dev__pytest-5787.json)
- [Django count 查询的 annotations](django__django-16263.json)

从 SWE-bench Verified 的 test split 取题目配置指定 revision 的两条完整记录，将 JSON 数组保存为 `eval/local/verified.json`。准备包含各自 `base_commit` 的仓库 `eval/local/pytest` 和 `eval/local/django`，并把 `swebench==4.1.0` 安装到 `eval/local/swebench-venv`。

Agent 在从起始提交导出的独立 Workspace 中执行。用 [Worker 镜像构建说明](../../images/README.md) 准备依赖。官方判分器在原始 SWE-bench 判分镜像中对最终补丁判分。
