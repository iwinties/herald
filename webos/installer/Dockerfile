ARG BUILD_FROM=node:22-alpine

FROM ${BUILD_FROM} AS base
WORKDIR /app

RUN apk add --no-cache openssh-client-default openssh-keygen jq

COPY package.json ./
COPY discovery/ ./discovery/
COPY devmode/ ./devmode/
COPY transport/ ./transport/
COPY app/ ./app/

RUN chmod a+x /app/app/cli.mjs

# Home Assistant Add-on target (build from webos/installer/ context):
#   docker build --target ha-addon -t ghcr.io/iwinties/herald-webos-installer-amd64:0.1.10 .
FROM base AS ha-addon
COPY ha-addon/herald_webos_installer/run.sh /run.sh
RUN chmod a+x /run.sh

ENV HERALD_WEBOS_DATA_DIR=/data
ENTRYPOINT ["/run.sh"]

# Default standalone container target (used by `docker build .` and `docker compose`):
FROM base AS standalone
ENV HERALD_WEBOS_DATA_DIR=/data
VOLUME ["/data"]
EXPOSE 8798

ENTRYPOINT ["node", "/app/app/cli.mjs"]
CMD ["serve", "--bind", "127.0.0.1", "--port", "8798", "--data-dir", "/data"]
