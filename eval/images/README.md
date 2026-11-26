# Benchmark Worker 镜像

[SWE-bench Worker 镜像定义](Dockerfile.swebench)复用官方判分镜像中预装的依赖，并以 JadeCode Worker 启动。Agent 使用独立导出的 `/workspace`。

pytest 构建生成的版本模块从官方镜像提取。Worker 启动时把它放进 Git 忽略的 Workspace 路径，使该起始提交可以离线运行 pytest。SWE-bench Worker 禁用字节码写入，便于宿主机读取 Workspace 以生成补丁和验收副本。

从仓库根目录构建本轮镜像。先通过 `scripts/build-sandbox-image.sh` 准备基础 Worker 镜像，再执行以下命令。

```sh
docker build -f eval/images/Dockerfile.swebench \
  --build-arg SWE_IMAGE=swebench/sweb.eval.x86_64.pytest-dev_1776_pytest-5787@sha256:48c6ca4406eb36dae43e08dc2137b750239b8ad8f9ccdf2924e8fc2177fca241 \
  -t jadecodeii-benchmark-pytest-5787:local .
docker build -f eval/images/Dockerfile.swebench \
  --build-arg SWE_IMAGE=swebench/sweb.eval.x86_64.django_1776_django-16263@sha256:82700a720fd444baafe5b0a83a16784dad712f8da1dc2c2b7070a5c6650e0739 \
  -t jadecodeii-benchmark-django-16263:local .
scripts/build-eval-image.sh
```

最后一条构建结算续接题使用的 Python Worker 镜像。
