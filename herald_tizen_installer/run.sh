#!/usr/bin/env sh
set -eu

OPTIONS_FILE="/data/options.json"
LOG_LEVEL="info"
RELEASE_REPO="iwinties/herald"

if [ -f "${OPTIONS_FILE}" ] && command -v jq >/dev/null 2>&1; then
  HERALD_TIZEN_INGRESS_IP="$(jq -r '.supervisor_ip // empty' "${OPTIONS_FILE}" 2>/dev/null || true)"
  export HERALD_TIZEN_INGRESS_IP
  parsed_level="$(jq -r '.log_level // "info"' "${OPTIONS_FILE}" 2>/dev/null || printf '%s' "info")"
  parsed_repo="$(jq -r '.release_repo // "iwinties/herald"' "${OPTIONS_FILE}" 2>/dev/null || printf '%s' "iwinties/herald")"
  if [ -n "${parsed_level}" ] && [ "${parsed_level}" != "null" ]; then
    LOG_LEVEL="${parsed_level}"
  fi
  if [ -n "${parsed_repo}" ] && [ "${parsed_repo}" != "null" ]; then
    RELEASE_REPO="${parsed_repo}"
  fi
fi

export HERALD_TIZEN_LOG_LEVEL="${LOG_LEVEL}"
export HERALD_TIZEN_DATA_DIR="/data"

exec dotnet /app/herald-tizen-installer.dll serve \
  --data-dir /data \
  --ingress \
  --bind 0.0.0.0 \
  --port 8099 \
  --repo "${RELEASE_REPO}"
