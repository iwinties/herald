ARG BUILD_FROM=mcr.microsoft.com/dotnet/runtime:8.0-alpine
ARG APP_IMAGE=ghcr.io/iwinties/herald-tizen-installer:0.1.0

# Supervisor-context Dockerfile (build context: ha-addon/herald_tizen_installer/).
# Prebuilt per-arch HA add-on images configured via config.yaml `image:` are built from
# tizen/installer/Dockerfile (--target ha-addon). For local Supervisor builds without
# pulling GHCR, build the standalone image first (`docker build -t herald-tizen-installer tizen/installer`)
# and pass `--build-arg APP_IMAGE=herald-tizen-installer`.
FROM ${APP_IMAGE} AS app

FROM ${BUILD_FROM}
WORKDIR /app

RUN apk add --no-cache jq

COPY --from=app /app/ /app/
COPY run.sh /run.sh
RUN chmod a+x /run.sh

ENV HERALD_TIZEN_DATA_DIR=/data
ENTRYPOINT ["/run.sh"]
