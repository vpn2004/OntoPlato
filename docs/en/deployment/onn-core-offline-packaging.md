# ONN-Core Closed-Source Offline Packaging and Delivery Guide

> **Scope**: ONN-Core is a proprietary dual-engine database component whose source code and binaries are never committed to the OntoPlato repository. Publishers package pre-compiled static binaries into a minimal runtime container image and export an offline `.tar` archive; operators load the archive and start the zero-PostgreSQL stack via `deploy/docker-compose.zero-pg.yml`.

## 1. Publisher: Build and Export Offline Image Archive

Compile static Go binaries (`CGO_ENABLED=0`, `-trimpath -ldflags="-s -w"`) for `linux/amd64` and/or `linux/arm64`, optionally generate `SHA256SUMS`, then run:

```bash
node apps/onn-core/build.mjs \
  --arch amd64 \
  --version v16.0.1 \
  --bin-dir /tmp/onn-core-release \
  --export-tar dist/ontoplato-onn-core-v16.0.1-amd64.tar
```

## 2. Operator: Load Image and Start Zero-PG Stack

```bash
docker load -i ontoplato-onn-core-v16.0.1-amd64.tar
cd deploy
docker compose -f docker-compose.zero-pg.yml up -d --wait
```

Verify readiness:

```bash
docker exec ontoplato-onn-core wget -qO- http://127.0.0.1:8080/readyz
```
