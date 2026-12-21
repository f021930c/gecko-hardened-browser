# Multi-stage build producing a tiny (<15 MB), self-healing relay container
FROM golang:alpine AS builder
RUN apk add --no-cache ca-certificates tzdata
WORKDIR /src
COPY windows-server/go.mod windows-server/go.sum ./
RUN go mod download
COPY windows-server/ ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/gecko-relay ./cmd/gecko-relay

FROM alpine:3.21
RUN apk add --no-cache ca-certificates tzdata && \
    addgroup -S relay && adduser -S -G relay relay && \
    mkdir -p /data/logs && chown -R relay:relay /data

COPY --from=builder /out/gecko-relay /usr/local/bin/gecko-relay

ENV GECKO_RELAY_CONFIG=/data/config.json \
    LISTEN_ADDR=0.0.0.0:8787

VOLUME ["/data"]
EXPOSE 8787

USER relay

# Native health probe every 20s; Docker daemon / orchestrator auto-restarts unhealthy or exited containers
HEALTHCHECK --interval=20s --timeout=4s --start-period=5s --retries=3 \
    CMD ["/usr/local/bin/gecko-relay", "-healthcheck"]

ENTRYPOINT ["/usr/local/bin/gecko-relay"]
CMD ["run"]
