# 沙箱 Worker 镜像：构建阶段用官方 Go 镜像编译，运行阶段只保留二进制与基础工具。
FROM golang:1.25-bookworm AS build
WORKDIR /src
COPY go.mod ./
COPY main.go files.go external_linux.go ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/jadecode-worker .

FROM debian:bookworm-slim
COPY --from=build /out/jadecode-worker /usr/local/bin/jadecode-worker
# 运行阶段保留联网与时间工具：curl 供受控联网调用使用，ca-certificates 供 HTTPS 校验。
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl \
    && rm -rf /var/lib/apt/lists/*
ENTRYPOINT ["/usr/local/bin/jadecode-worker"]
