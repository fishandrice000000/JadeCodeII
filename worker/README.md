# 沙箱 Worker

按次运行的工具执行进程，在 Docker 沙箱容器内由 Java 服务经 `docker exec` 启动。

- 标准输入是 JSON 包络，包含 `toolCallId`、`name`、`arguments` 以及由 Harness 提供的 `excerptChars`。提交编辑时附带已保存的 `edit` 计划。
- 标准输出是单行 JSON 回执，包含 `status` 和 `payload`。Shell 完成时另外提供整数 `exitCode`，编辑准备成功时提供 `edit` 摘要。
- `read_file` 按 1 起算的行号读取，默认每页 100 行，超长单行可按 UTF-16 偏移续读。`grep` 支持 Go 正则、字面文本、glob 过滤、上下文行和匹配数上限。两者在 Worker 内按字符额度生成回执，Harness 保存实际返回的正文。
- `write_file` 创建或整文件覆盖。`edit_file` 在同一原文上一次定位全部片段，检查唯一性和重叠，待 Harness 保存前后摘要后再次核对并原子写回。工具以 Workspace 相对路径访问普通文件，禁止越界及经过符号链接。
- `shell` 保存一次完整执行的原始日志。Harness 向模型显示退出码和长日志尾部，并提供从 SQLite 分页读取的 `read_log`。

# 运行模式

- 无参数：按次执行工具调用（默认模式）。
- `-proxy -allow 目标 ...`：常驻白名单转发代理，只面向 HTTPS 仓库目标。只放行 CONNECT 隧道；「主机:端口」登记精确匹配，裸主机登记默认放行 443；明文 HTTP 一律拒绝；TLS 证书由客户端正常校验，代理只转发原始字节。
- `-idle` 作为可接管 Executor 容器的常驻入口，`-check-offline` 在仅有回环接口时输出 `lo`。两者和按次启动的 Worker 均取自 Harness 的只读镜像挂载。
- `-workspace-identity` 输出容器真实挂载根的设备号与 inode。只读外部调用在派发前校验挂载根和工作目录，外部 Shell 仅允许 IP 套接字，避免访问目录中可能存在的宿主 Unix 服务端点。
- `-proxy-until Unix毫秒 -allow 目标 ...` 为单次 Executor 工具提供与 Java 进程独立的绝对截止时间。到时整个代理进程与已建立的隧道一起退出。
- `-tlsserve 正文 证书路径 私钥路径`：常驻受控 TLS 测试目标，加载指定证书私钥监听 443，对任意请求返回固定正文，仅供联网范围验收使用。

构建镜像：

```bash
scripts/build-sandbox-image.sh
```

产物标识 `jadecodeii-sandbox:dev`（项目选定的执行镜像）与 `jadecodeii-gatekeeper:dev`（Harness 固定的可信代理镜像，只含 Worker 二进制），供模块 03 的 Docker 验收与统一接线使用。
