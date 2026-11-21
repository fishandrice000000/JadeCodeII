# 沙箱 Worker

按次运行的工具执行进程，在 Docker 沙箱容器内由 Java 服务经 `docker exec` 启动。

- 输入：标准输入上的 JSON 包络 `{"toolCallId","name","arguments"}`。
- 输出：标准输出上的单行 JSON 回执 `{"status","payload"}`，取值 `SUCCESS`、`CONFLICT`、`INVALID_ARGUMENTS`、`FAILURE`，与 `Sandbox.WorkerStatus` 对应。
- 工具：`read_file`、`search_files`、`write_file`、`shell`，参数契约与 `CodingTools.parseArguments` 一致。
- 文件路径以容器工作目录（挂载的宿主 Workspace）为根按相对路径解析，目标及父目录禁止经过符号链接；`write_file` 无前置条件时创建，声明 `expectedContent` 或 `expectedSha256` 时按条件覆盖，不符返回冲突并保留原内容。

构建镜像：

```bash
scripts/build-sandbox-image.sh
```

产物标识 `jadecodeii-sandbox:dev`，供模块 03 的 Docker 验收与统一接线使用。
