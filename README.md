# JadeCode II

JadeCode II 是面向长程 Coding 任务的 Java Agent Harness 学习项目。当前已实现 SPEC 01–09：SQLite 与 History、模型适配器、Sandbox 与工具、Agent Runtime、上下文压缩、Verifier、Task Maintainer、本地 HTTP/SSE 与 Web 工作台，以及正式服务装配、确定性故障基线和真实模型评估入口。

## 项目入口

- [项目指令](AGENTS.md)说明开发、文档维护、JavaDoc 和交付规则。
- 本地设计、SPEC 和验收记录位于 Git 忽略的 `docs/` 目录。

## 构建与测试

使用 JDK 21 和 Maven。

```sh
mvn -B clean verify
```

测试覆盖持久化事务、模型协议转换、工具断点、Runtime 恢复、上下文压缩、Verifier、Task 记忆、HTTP/SSE、正式服务装配和进程故障注入。测试包含需要本机 Docker 的 Sandbox 与故障验收用例。真实模型评估只在显式入口同时提供开关、服务 JSON 和对应凭据时执行。

## 正式本地服务

先构建 Sandbox 镜像：

```sh
scripts/build-sandbox-image.sh
```

复制 [local-service.example.json](local-service.example.json) 并填写实际配置。OpenCode Go 读取 `OPENCODE_GO_API_KEY`，DeepSeek 官方读取 `DEEPSEEK_API_KEY`。启动：

```sh
mvn -q -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/test-classpath.txt
java -cp "target/classes:$(cat target/test-classpath.txt)" com.jadecode.app.LocalServiceMain local-service.json
```

服务会打印实际回环地址。`stateDirectory` 下固定保存 `jadecodeii.db` 和 `verification-copies/`；重启使用同一目录。关闭使用 `Ctrl+C`，未结束的 run 保留断点供下次启动恢复。

| 可选配置 | 默认值 | 作用 |
| --- | --- | --- |
| `execution.maxOutputTokens` | 8192 | Executor、Verifier 和交付判定的单请求输出 token 上限 |
| `execution.summaryOutputTokens` | 2048 | 每次上下文摘要请求的输出 token 上限 |
| `execution.toolResultExcerptChars` | 4000 | 工具结果正文片段和按需回读的回执字符额度，回执页头也占用额度 |
| `execution.retainedCompleteTurns` | 2 | 压缩时保留在摘要之外的最近完整 turn 数，0 表示允许压缩全部符合条件的完整 turn |
| `taskMaintenance.contextWaitSeconds` | 60 | Executor 重组上下文时等待 Task 新版本的最长秒数，0 表示立即读取已发布版本，后台仍会维护 |
| `taskMaintenance.curationModelCallLimit` | 12 | Curator 每轮可发起的模型尝试总数，包含重试 |
| `taskMaintenance.extractionOutputTokens` | 2048 | rollout 提炼请求的输出 token 上限 |
| `taskMaintenance.curationOutputTokens` | 4096 | Curator 单请求的输出 token 上限 |

各输出上限独立生效。服务重启后，新组装的请求使用当前配置，重试已保存的请求时沿用原输入快照。

运行历史显示 Executor 实际等待 Task 的时长、结束原因和采用的版本，也显示验收受理和验收结果。Verifier 内部 turn 仍按对应验收保留。

真实服务浏览器验收：

```sh
cd web-tests && npm run test:real
```

该入口创建两份独立临时状态目录和 Workspace，启动端口为 `0` 的真实服务，并从 `JADECODEII_SERVICE_URL` 读取实际地址。浏览器用例和按 SQLite 登记执行的 Docker 清理都成功时才删除临时目录；任一失败会保留 SQLite、日志和证据路径并返回非零。

清理失败路径可单独验证：

```sh
cd web-tests && npm run test:cleanup-probe
```

真实模型评估必须显式指定服务 JSON，并由其中的 `model.provider` 选择凭据变量：

```sh
scripts/evaluate-real-model.sh local-service.json
```

OpenCode Go 读取 `OPENCODE_GO_API_KEY`，DeepSeek 官方读取 `DEEPSEEK_API_KEY`。普通 `mvn clean verify` 即使继承了这些变量也会跳过在线评估；只有入口传入的专用开关和配置路径才会执行。评估运行两个独立任务，输出到本地 `docs/specs/implementations/09-real-model-*.md`。

## Web 工作台

08 提供一个固定数据的测试服务，不接真实模型和 Docker：

```sh
scripts/run-web-fixture.sh
```

服务启动后打开 `http://127.0.0.1:34567`。终止服务使用 `Ctrl+C`。该固定数据服务用于模块 08 的页面回归；正式执行链使用上面的 `LocalServiceMain`。

浏览器验收使用独立的 Playwright 工程：

```sh
cd web-tests
npm ci
npx playwright test
```

Playwright 自动启动固定数据服务，覆盖状态展示、快照补发、断线重连、审批、取消、YOLO、Task 历史/编辑、Session 创建和实时预览。

## Java 格式化

使用 [VS Code 工作区](JadeCodeII.code-workspace)打开项目。编辑器和命令行共用根目录的 [Eclipse Formatter 配置](java-formatter.xml)。命令行使用本机已安装的 VS Code Java 扩展，`JADECODEII_JAVA_EXTENSION` 可指定扩展目录。

```sh
python3 scripts/format-java.py src/main/java/com/jadecode/Example.java
python3 scripts/format-java.py --check src/main/java/com/jadecode/Example.java
```

传入本次修改的 Java 文件路径。第一条命令写回格式化结果，第二条命令只检查。
