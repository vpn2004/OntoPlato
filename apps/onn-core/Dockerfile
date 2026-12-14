# Minimal runtime image for pre-compiled closed-source ONN-Core binaries (oms + onnctl).
# Binaries are staged at build time from a local offline directory (ONN_CORE_BIN_DIR)
# and are never committed to the OntoPlato source repository.
FROM alpine:3.21

RUN apk add --no-cache ca-certificates tzdata wget \
  && addgroup -S onn \
  && adduser -S -G onn -h /data/onn onn \
  && mkdir -p /data/onn /run/onn \
  && chown -R onn:onn /data/onn /run/onn \
  && chmod 700 /run/onn

COPY --chmod=0755 bin/ /usr/local/bin/

ENV GIN_MODE=release \
    PORT=8080 \
    OMS_BIND_HOST=0.0.0.0 \
    OMS_DATA_DIR=/data/onn \
    OMS_GRPC_LISTEN_ADDR=0.0.0.0:19090 \
    OMS_DURABILITY_MODE=strict \
    OMS_DOMAIN_AUTO_CREATE=true \
    OMS_SNAPSHOT_PAGINATION_ENABLED=true \
    OMS_EDGE_ATTRIBUTES_ENABLED=true \
    OMS_BACKUP_SOCKET=/run/onn/backup.sock

USER onn
WORKDIR /data/onn

EXPOSE 8080 19090

HEALTHCHECK --interval=5s --timeout=5s --retries=12 \
  CMD wget -qO- http://127.0.0.1:${PORT}/readyz | grep -q '"status":"ready"'

ENTRYPOINT ["/usr/local/bin/oms"]
