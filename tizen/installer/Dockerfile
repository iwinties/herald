ARG BUILD_FROM=mcr.microsoft.com/dotnet/runtime:8.0-alpine

FROM mcr.microsoft.com/dotnet/sdk:8.0-alpine AS build
WORKDIR /src

COPY sdb/ sdb/
COPY cert/ cert/
COPY signing/ signing/
COPY app/ app/

RUN dotnet publish app/Herald.TizenInstaller.csproj \
    -c Release \
    -o /out \
    --no-self-contained \
    /p:DebugType=None

# Home Assistant Add-on target (build from tizen/installer/ context):
#   docker build --target ha-addon -t ghcr.io/iwinties/herald-tizen-installer-amd64:0.1.0 .
FROM ${BUILD_FROM} AS ha-addon
WORKDIR /app

RUN apk add --no-cache jq

COPY --from=build /out/ /app/
COPY ha-addon/herald_tizen_installer/run.sh /run.sh
RUN chmod a+x /run.sh

ENV HERALD_TIZEN_DATA_DIR=/data
ENTRYPOINT ["/run.sh"]

# Default standalone container target (used by `docker build .` and `docker compose`):
FROM ${BUILD_FROM} AS standalone
WORKDIR /app

COPY --from=build /out/ /app/

ENV HERALD_TIZEN_DATA_DIR=/data
VOLUME ["/data"]
EXPOSE 8799 4794

ENTRYPOINT ["dotnet", "/app/herald-tizen-installer.dll"]
CMD ["serve", "--bind", "127.0.0.1", "--port", "8799", "--data-dir", "/data"]
