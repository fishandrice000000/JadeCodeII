# SWE-bench Verified

## 30 分钟基线

- [pytest 链式异常序列化](pytest-dev__pytest-5787.json)
- [Django count 查询的 annotations](django__django-16263.json)

从 SWE-bench Verified 的 test split 取题目配置指定 revision 的两条完整记录，将 JSON 数组保存为 `eval/local/verified.json`。准备包含各自 `base_commit` 的仓库 `eval/local/pytest` 和 `eval/local/django`，并把 `swebench==4.1.0` 安装到 `eval/local/swebench-venv`。

Agent 在从起始提交导出的独立 Workspace 中执行。用 [Worker 镜像构建说明](../../images/README.md) 准备依赖。官方判分器在原始 SWE-bench 判分镜像中对最终补丁判分。

## 90 分钟扩展采集

- [scikit-learn 多次初始化时的预测一致性](scikit-learn__scikit-learn-13142.json)有 2 项目标测试和 54 项回归测试。
- [Sphinx toctree 引用生成页](sphinx-doc__sphinx-10673.json)有 1 项目标测试和 9 项回归测试。
- [SymPy 含零块的矩阵连乘](sympy__sympy-17630.json)有 2 项目标测试和 19 项回归测试。

从仓库根目录准备固定数据和起始 Git 对象。

```sh
eval/local/swebench-venv/bin/python eval/cases/swe-bench-verified/prepare_90min.py
```

[准备脚本](prepare_90min.py)用官方数据集 test split 的固定修订版导出三个完整实例到 `eval/local/verified-90min.json`，核对固定摘要，获取对应的起始提交。使用 `swebench==4.1.0` 环境。准备镜像后，用各题的 JSON 作为标准入口的 `--case`。[官方判分镜像和 Worker 镜像](../../images/README.md#90-分钟扩展采集) · [标准运行](../../README.md#运行与复判)
