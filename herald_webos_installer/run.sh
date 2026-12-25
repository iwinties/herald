#!/usr/bin/env sh
set -eu

OPTIONS_FILE="/data/options.json"
LOG_LEVEL="info"
RELEASE_REPO="iwinties/herald"
RENEW_HOURS="24"

if [ -f "${OPTIONS_FILE}" ] && command -v jq >/dev/null 2>&1; then
  HERALD_WEBOS_INGRESS_IP="$(jq -r '.supervisor_ip // empty' "${OPTIONS_FILE}" 2>/dev/null || true)"
  export HERALD_WEBOS_INGRESS_IP
  parsed_level="$(jq -r '.log_level // "info"' "${OPTIONS_FILE}" 2>/dev/null || printf '%s' "info")"
  parsed_repo="$(jq -r '.release_repo // "iwinties/herald"' "${OPTIONS_FILE}" 2>/dev/null || printf '%s' "iwinties/herald")"
  parsed_hours="$(jq -r '.devmode_renew_interval_hours // 24' "${OPTIONS_FILE}" 2>/dev/null || printf '%s' "24")"
  if [ -n "${parsed_level}" ] && [ "${parsed_level}" != "null" ]; then
    LOG_LEVEL="${parsed_level}"
  fi
  if [ -n "${parsed_repo}" ] && [ "${parsed_repo}" != "null" ]; then
    RELEASE_REPO="${parsed_repo}"
  fi
  case "${parsed_hours}" in
    ''|*[!0-9]*)
      ;;
    *)
      if [ "${parsed_hours}" -ge 1 ] && [ "${parsed_hours}" -le 168 ]; then
        RENEW_HOURS="${parsed_hours}"
      fi
      ;;
  esac
fi

export HERALD_WEBOS_LOG_LEVEL="${LOG_LEVEL}"
export HERALD_WEBOS_DATA_DIR="/data"

exec node /app/app/cli.mjs serve \
  --data-dir /data \
  --ingress \
  --bind 0.0.0.0 \
  --port 8098 \
  --repo "${RELEASE_REPO}" \
  --renew-interval-hours "${RENEW_HOURS}"
