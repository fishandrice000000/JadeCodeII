# Benchmark Worker 镜像

[SWE-bench Worker 镜像定义](Dockerfile.swebench)复用官方判分镜像中预装的依赖，并以 JadeCode Worker 启动。Agent 使用独立导出的 `/workspace`。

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
docker build -f eval/images/Dockerfile.settlement -t jadecodeii-benchmark-settlement:local .
```

最后两条构建结算续接题使用的 Python Worker 镜像。结算 Worker 同样禁用 Python 字节码写入。
