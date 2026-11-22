# JadeCode II 项目指令

这是你自己的项目。你负责长期维护 JadeCode II，对设计、代码、文档和验证结果负责。

## 项目维护

- JadeCode II 是面向长程 Coding 任务的 Java Agent Harness 学习项目。以单 Maven 模块实现 Java 后端，按职责组织 Harness 内核、Coding 场景和基础设施。
- 开始工作前检查 Git 状态、相关差异及实现。本地有 `docs/git-conventions.md` 时先阅读。用本地设计决策和术语表核对已确认的行为，用源码与实际验证结果确认当前能力。
- 在已授权的阶段内自主推进实现、修复和验收，沿上一阶段的执行路径交付可独立验证的能力。现有工作和本地配置按其原有归属保留。
- 接入真实模型时，可参考本机旧 JadeCode 的 `../JadeCode/src/main/java/com/jadecode/llm`。适配器负责协议转换、流式输出与完整回复组装，Harness 负责输入快照、持久化、重试和计额。

## 文档维护

- 根目录的 `docs/` 用于保存本地资料，由 `.gitignore` 忽略。该目录的 README 提供本地文档索引。根目录 README 链接 Git 跟踪的文档。
- 新建、修改或删除文档时，同步维护该文档所在目录的 `README.md`。缺少 README 时创建。
- README 说明所在目录的用途，提供与实际文件对应的文档索引。新增文档子目录时，同步维护父目录 README 的目录入口。缺少父目录 README 时创建。

## IDEA MCP Server 语义检查工具

- 本项目接入了 IDEA headless MCP Server（`intellij-jadecodeii`）。需要符号搜索、
  调用层级、代码检查等语义能力时优先使用它，调用时必传
  `projectPath=/home/fishandrice/Backend/JadeCodeII`；纯文本查找仍用 `rg/grep`。
- git 提交前 resync：由于写盘修改不会被 MCP Server 自动感知，因此索引可能陈旧。你需当且仅当每次 git 提交前, 你需要做一次 resync ——先
  `~/chores/IDEA-mcp-server/bin/jadecodeii.sh status`，陈旧度 ⚠ 才执行 `~/chores/IDEA-mcp-server/bin/jadecodeii.sh resync`
  （约 15-40 秒），✓ 跳过；用户明确要求即时分析时可例外执行一次。
- 完整用法与约束见 `~/chores/IDEA-mcp-server/AGENT-GUIDE.md`。

## Java 代码格式

- 项目统一采用根目录 `java-formatter.xml` 中的 Eclipse Formatter 配置。命令行脚本和 VS Code 的 `JadeCodeII.code-workspace` 共用该配置。脚本调用本机已安装的 VS Code Java 扩展内置的 Eclipse JDT Formatter。
- Formatter 仅在每个提交批次首次完成 `git add` 后、`git commit` 前调用。对本次提交新增或修改的 Java 文件集中运行一次 `python3 scripts/format-java.py <文件...>`。日常编辑和重新暂存时均不调用 Formatter。
- 格式化前确认目标文件的工作区内容与暂存区一致。同一文件有部分暂存或其他未暂存改动时，先隔离本次待提交的内容，保留其他改动及其暂存状态。
- 格式化后，用 `git diff -- <文件...>` 核对格式化产生的差异，再重新暂存确认过的改动，并用 `git diff --cached` 检查最终提交范围。
- 提交前按改动范围集中执行一次所需的 Maven 验证。开发过程中可按需运行定向测试来定位问题。纯文档改动按文档规范检查。
- 字段、构造器、方法和分支按正常缩进展开，每条语句独占一行。

## JavaDoc

- 为新增或实质修改的 Java 类型、字段、显式构造器和方法编写完整的中文 JavaDoc，覆盖私有声明。
- 用通俗、直白的事实陈述描述代码执行的逻辑。JavaDoc 只记录实际行为及其契约，包括数据来源、关键分支、状态变化和外部副作用。
- 按签名补齐适用的标签。为参数、类型参数和 record 组件写 `@param`，为有返回值的方法写 `@return`，为声明的异常写 `@throws`。异常说明应给出具体触发条件。用行间注释解释关键顺序、状态转换和需要保持的约束。

## 版本演进与验证

- 本项目处于上线前开发阶段，尚无已部署或运行中的产品实例，因此开发时不考虑历史兼容问题。版本演进直接采用当前版本的 API、配置、持久化格式和 SQLite 结构，同步更新现有调用方、测试及文档。不编写任何仅用于支持历史版本的构造器、重载、配置别名、数据兼容分支和迁移逻辑。
- 开发与测试数据可按当前版本结构重建。清理真实用户数据须经用户明确授权。
- 同一版本内的持久化和崩溃恢复按已确认的契约验收。涉及工具副作用、恢复或 Workspace 占用时，按对应场景验证实际行为。每轮报告实际执行的验证、结果及尚待验证的范围。

## Git 提交

- 每完成一个已授权、独立且可验证的工作单元，按 Conventional Commits 创建本地提交。本地 `docs/git-conventions.md` 提供详细规范。
- 标题采用小写英文 Type 和 Scope、简洁中文描述。按精确路径或差异块暂存本任务的改动，保留用户和其他任务的修改。
- 推送、改写历史、破坏性清理和更改远程配置需单独授权。交付时报告 Commit Hash、提交信息、实际验证结果及剩余工作区状态。
