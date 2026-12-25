ARG BUILD_FROM=node:22-alpine
ARG APP_IMAGE=ghcr.io/iwinties/herald-webos-installer:0.1.10

# Supervisor-context Dockerfile (build context: ha-addon/herald_webos_installer/).
# Prebuilt per-arch HA add-on images configured via config.yaml `image:` are built from
# webos/installer/Dockerfile (--target ha-addon). For local Supervisor builds without
# pulling GHCR, build the standalone image first (`docker build -t herald-webos-installer webos/installer`)
# and pass `--build-arg APP_IMAGE=herald-webos-installer`.
FROM ${APP_IMAGE} AS app

FROM ${BUILD_FROM}
WORKDIR /app

RUN apk add --no-cache openssh-client-default openssh-keygen jq

COPY --from=app /app/ /app/
COPY run.sh /run.sh
RUN chmod a+x /run.sh

ENV HERALD_WEBOS_DATA_DIR=/data
ENTRYPOINT ["/run.sh"]
