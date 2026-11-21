# 沙箱 Worker

按次运行的工具执行进程，在 Docker 沙箱容器内由 Java 服务经 `docker exec` 启动。

- 输入：标准输入上的 JSON 包络 `{"toolCallId","name","arguments"}`。
- 输出：标准输出上的单行 JSON 回执 `{"status","payload"}`，取值 `SUCCESS`、`CONFLICT`、`INVALID_ARGUMENTS`、`FAILURE`，与 `Sandbox.WorkerStatus` 对应。
- 工具：`read_file`、`search_files`、`write_file`、`shell`，参数契约与 `CodingTools.parseArguments` 一致。
- 文件路径以容器工作目录（挂载的宿主 Workspace）为根按相对路径解析，目标及父目录禁止经过符号链接；`write_file` 无前置条件时创建，声明 `expectedContent` 或 `expectedSha256` 时按条件覆盖，不符返回冲突并保留原内容。

# 运行模式

- 无参数：按次执行工具调用（默认模式）。
- `-proxy -allow 目标 ...`：常驻白名单转发代理，只面向 HTTPS 仓库目标。只放行 CONNECT 隧道；「主机:端口」登记精确匹配，裸主机登记默认放行 443；明文 HTTP 一律拒绝；TLS 证书由客户端正常校验，代理只转发原始字节。
- `-tlsserve 正文 证书路径 私钥路径`：常驻受控 TLS 测试目标，加载指定证书私钥监听 443，对任意请求返回固定正文，仅供联网范围验收使用。

构建镜像：

```bash
scripts/build-sandbox-image.sh
```

产物标识 `jadecodeii-sandbox:dev`（项目选定的执行镜像）与 `jadecodeii-gatekeeper:dev`（Harness 固定的可信代理镜像，只含 Worker 二进制），供模块 03 的 Docker 验收与统一接线使用。
