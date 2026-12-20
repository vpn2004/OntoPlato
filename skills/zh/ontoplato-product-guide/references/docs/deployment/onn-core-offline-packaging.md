# ONN-Core 闭源离线打包与交付指南

> **设计定位**：ONN-Core 作为独立专有（闭源）双引擎数据库组件，不将其源码或编译产物提交至 OntoPlato 代码仓库。发行方通过离线二进制打包脚本生成精简容器镜像与 `.tar` 离线交付包；部署方导入镜像后，通过 `deploy/docker-compose.zero-pg.yml` 一键拉起完整的零 PostgreSQL 版 OntoPlato。

---

## 一、发行方（闭源侧）：编译并导出离线镜像包

### 1. 编译纯 Go 静态二进制（在私有 ONN-Core 仓库中执行）

建议开启 `-trimpath` 与 `-ldflags="-s -w"` 去除本地路径与调试符号，生成无外部依赖的纯静态可执行文件：

```bash
mkdir -p /tmp/onn-core-release/linux-amd64
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 \
  go build -trimpath -ldflags="-s -w" -o /tmp/onn-core-release/linux-amd64/oms ./cmd/oms
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 \
  go build -trimpath -ldflags="-s -w" -o /tmp/onn-core-release/linux-amd64/onnctl ./cmd/onnctl

# 生成 SHA256 校验清单（可选，推荐）
(cd /tmp/onn-core-release/linux-amd64 && sha256sum oms onnctl > SHA256SUMS)
```

> 目录布局同时支持扁平目录（`<dir>/oms`）与多架构子目录（`<dir>/linux-amd64/oms`、`<dir>/linux-arm64/oms`）。

### 2. 在 OntoPlato 仓库中打包并导出离线 `.tar` 镜像

```bash
# 仅构建本地镜像（自动生成 ontoplato-onn-core:v16.0.1-amd64 和 ontoplato-onn-core:local）
ONN_CORE_BIN_DIR=/tmp/onn-core-release \
ONN_CORE_VERSION=v16.0.1 \
ARCH=amd64 \
make onn-core

# 构建并直接导出离线交付 tar 包
node apps/onn-core/build.mjs \
  --arch amd64 \
  --version v16.0.1 \
  --bin-dir /tmp/onn-core-release \
  --export-tar dist/ontoplato-onn-core-v16.0.1-amd64.tar
```

脚本会自动：
1. 定位目标架构的 `oms`（必选）和 `onnctl`（可选）；
2. 若目录中存在 `SHA256SUMS`（或指定 `--sha256-file`），在打包前强制校验 SHA256；
3. 使用 `apps/onn-core/Dockerfile` 打出精简 Alpine 运行时镜像（非 root 用户 `onn`、默认开启 `OMS_DOMAIN_AUTO_CREATE`、`OMS_SNAPSHOT_PAGINATION_ENABLED`、`OMS_EDGE_ATTRIBUTES_ENABLED` 与 `/readyz` 健康检查）；
4. 导出可直接交付给客户的离线镜像归档 `dist/ontoplato-onn-core-v16.0.1-amd64.tar`。

---

## 二、部署方（客户 / 私有化环境）：导入并一键启动

### 1. 导入离线镜像

```bash
docker load -i ontoplato-onn-core-v16.0.1-amd64.tar
```

导入后本机将同时拥有 `ontoplato-onn-core:v16.0.1-amd64` 与 `ontoplato-onn-core:local` 两个标签。

### 2. 配置环境变量并启动零 PG 版 OntoPlato

在 `deploy/.env` 中设置：

```bash
ARCH=amd64
ONN_CORE_IMAGE=ontoplato-onn-core:v16.0.1-amd64
ONN_CORE_GATEWAY_TOKEN=<替换为高强度随机Token>
```

启动全部服务（无需 PostgreSQL）：

```bash
cd deploy
docker compose -f docker-compose.zero-pg.yml up -d --wait
```

### 3. 验证就绪状态

```bash
docker exec ontoplato-onn-core wget -qO- http://127.0.0.1:8080/readyz
```

返回 `"status":"ready"` 且 `"sqlite_ready":true` 即表示 ONN-Core 与全套零 PG 服务就绪。
