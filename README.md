# JadeCode II

JadeCode II 是面向长程 Coding 任务的 Java Agent Harness 学习项目。首个实现目标是验证单个 Session 的文件写入和崩溃恢复。

## 项目入口

- [项目指令](AGENTS.md)说明开发、文档维护、JavaDoc 和交付规则。

## 构建与测试

使用 JDK 21 和 Maven。当前工程包含 Harness 共享类型、模块接口和固定验收样例。

```sh
mvn test
```

测试覆盖固定模型输入、工具批次断点及 Workspace 争用样例。

## Java 格式化

使用 [VS Code 工作区](JadeCodeII.code-workspace)打开项目。编辑器和命令行共用根目录的 [Eclipse Formatter 配置](java-formatter.xml)。命令行使用本机已安装的 VS Code Java 扩展，`JADECODEII_JAVA_EXTENSION` 可指定扩展目录。

```sh
python3 scripts/format-java.py scripts/JavaFormatter.java
python3 scripts/format-java.py --check scripts/JavaFormatter.java
```

传入本次修改的 Java 文件路径。第一条命令写回格式化结果，第二条命令只检查。
