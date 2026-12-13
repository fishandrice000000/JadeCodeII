# Benchmark Worker 镜像

[SWE-bench Worker 镜像定义](Dockerfile.swebench)复用官方判分镜像中预装的依赖，并以 JadeCode Worker 启动。Agent 使用独立导出的 `/workspace`。自制题复用 [Python Worker 镜像定义](Dockerfile.python)。

## 30 分钟基线

pytest 构建生成的版本模块从官方镜像提取。沙箱通过 `docker exec` 启动 Worker，Worker 在处理工具调用前把缺省版本模块放到 Git 忽略的 Workspace 路径。镜像环境禁用 Python 字节码写入，供每次 `docker exec` 继承。

从仓库根目录构建本轮镜像。先通过 `scripts/build-sandbox-image.sh` 准备基础 Worker 镜像，再执行以下命令。

```sh
docker build -f eval/images/Dockerfile.swebench \
  --build-arg SWE_IMAGE=swebench/sweb.eval.x86_64.pytest-dev_1776_pytest-5787@sha256:48c6ca4406eb36dae43e08dc2137b750239b8ad8f9ccdf2924e8fc2177fca241 \
  -t jadecodeii-benchmark-pytest-5787:local .
docker build -f eval/images/Dockerfile.swebench \
  --build-arg SWE_IMAGE=swebench/sweb.eval.x86_64.django_1776_django-16263@sha256:82700a720fd444baafe5b0a83a16784dad712f8da1dc2c2b7070a5c6650e0739 \
  -t jadecodeii-benchmark-django-16263:local .
scripts/build-eval-image.sh
docker build -f eval/images/Dockerfile.python -t jadecodeii-benchmark-settlement:local .
```

最后两条构建结算续接题使用的 Python Worker 镜像。结算 Worker 同样禁用 Python 字节码写入。

## 90 分钟扩展采集

从仓库根目录执行 [镜像准备脚本](build-90min.sh)。

```sh
bash eval/images/build-90min.sh
```

脚本按固定 digest 拉取三个官方镜像，给 SWE-bench 4.1.0 所需的本地镜像名打标签，并构建三个 SWE Worker 镜像和一个库存题 Worker 镜像。SWE 官方判分使用原始镜像，Agent 和 Verifier 使用对应的 Worker 镜像。

scikit-learn 的 Cython 扩展保存在官方镜像的源码目录。构建时核对该目录与固定起始提交的文件内容一致，只导出编译后的 `.so` 文件。沙箱通过 [Worker 启动脚本](worker-entrypoint.sh)将这些 Git 忽略的扩展补入独立 Workspace。Python 从 Workspace 导入可编辑的源码。

## Task 上下文场景

配置合并、日报与备份保留策略题的执行和独立判分共用一个镜像标签。准备基础评测镜像后，从仓库根目录构建。[Python Worker 镜像定义](Dockerfile.python)

```sh
docker build --network none -f eval/images/Dockerfile.python -t jadecodeii-context-wait:local .
```

## SlopCodeBench 备份调度长程题

[文件备份镜像](Dockerfile.scb-file-backup)在 Python Worker 镜像上加入固定版本的 PyYAML。Executor、Verifier 和候选 CLI 判分使用同一个镜像 ID，官方 pytest 在评测侧运行。构建命令和准备流程见[题目说明](../cases/scb-file-backup/README.md)。
