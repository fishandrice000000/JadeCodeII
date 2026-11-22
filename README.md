# JadeCode II

JadeCode II 是面向长程 Coding 任务的 Java Agent Harness 学习项目。当前已实现 SPEC 01–08：SQLite 与 History、模型适配器、Sandbox 与工具、Agent Runtime、上下文压缩、Verifier、Task Maintainer，以及本地 HTTP/SSE 与 Web 工作台。SPEC 09 的统一接线和真实服务故障注入仍待完成。

## 项目入口

- [项目指令](AGENTS.md)说明开发、文档维护、JavaDoc 和交付规则。
- 本地设计、SPEC 和验收记录位于 Git 忽略的 `docs/` 目录。

## 构建与测试

使用 JDK 21 和 Maven。

```sh
mvn -B clean verify
```

测试覆盖持久化事务、模型协议转换、工具断点、Runtime 恢复、上下文压缩、Verifier、Task 记忆，以及 HTTP、SSE 和 Web 数据服务。测试包含需要本机 Docker 的 Sandbox 用例。

## Web 工作台

08 提供一个固定数据的测试服务，不接真实模型和 Docker：

```sh
scripts/run-web-fixture.sh
```

服务启动后打开 `http://127.0.0.1:34567`。终止服务使用 `Ctrl+C`。正式 `LocalService` 装配和真实执行链在 SPEC 09 完成。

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
