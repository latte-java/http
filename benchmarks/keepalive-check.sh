#!/usr/bin/env bash

#
# Copyright (c) 2026, The Latte Project
#
# Licensed under the MIT License. See LICENSE in the project root for full license text.
#
# Checks the keep-alive close race behind a reverse proxy. The proxy keeps its connection to the self server idle for
# longer than the server's keep-alive timeout, so the server is the one that closes it. A request the proxy sends on
# that connection just as the server closes it fails, and the client sees a 502 or 503. Requests are spaced to land
# around the server's timeout to hit that moment often. Not part of run-benchmarks.sh or the build; run it by hand.
#

set -euo pipefail

# --- Defaults ---
DURATION="5m"
PROXIES="caddy"
SERVER_IDLE_MS=2000
PROXY_IDLE="60s"
JITTER_MS=20
LABEL=""
OUTPUT_DIR=""
BUILD=1

SCRIPT_DIR="$(cd -P "$(dirname "${BASH_SOURCE[0]}")" >/dev/null && pwd)"
SELF_DIR="${SCRIPT_DIR}/self"
TEMPLATE_DIR="${SCRIPT_DIR}/keep-alive"
DEFAULT_OUTPUT_DIR="${SCRIPT_DIR}/stress-results"
PROXY_PORT=9080

usage() {
  cat <<EOF
Usage: $0 [OPTIONS]

Sends requests through a reverse proxy to the self server, each one sent about when the server closes the proxy's idle
connection, and counts the requests that fail. GET and POST alternate: proxies often retry a failed GET on their own,
which hides the race, and don't retry a POST.

Options:
  --duration    <time>   How long to run against each proxy: 90s, 5m, 1h (default: ${DURATION})
  --proxy       <list>   caddy, nginx, envoy, a comma-separated list, or all (default: ${PROXIES})
  --server-idle <ms>     The server's keep-alive timeout. Shorter means more tries in the same time; the race is the
                         same at any length (default: ${SERVER_IDLE_MS})
  --proxy-idle  <time>   How long the proxy keeps an idle connection to the server. Must be longer than
                         --server-idle for the race to happen (default: ${PROXY_IDLE})
  --jitter-ms   <ms>     Requests are spaced --server-idle plus or minus up to this much (default: ${JITTER_MS})
  --label       <name>   Appended to the results directory name
  --output      <dir>    Where results go (default: benchmarks/stress-results/)
  --no-build             Reuse self/build/dist
  -h, --help             This message

Needs Docker. Exits 1 if any request failed.
EOF
  exit "${1:-0}"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --duration)    DURATION="$2"; shift 2 ;;
    --proxy)       PROXIES="$2"; shift 2 ;;
    --server-idle) SERVER_IDLE_MS="$2"; shift 2 ;;
    --proxy-idle)  PROXY_IDLE="$2"; shift 2 ;;
    --jitter-ms)   JITTER_MS="$2"; shift 2 ;;
    --label)       LABEL="$2"; shift 2 ;;
    --output)      OUTPUT_DIR="$2"; shift 2 ;;
    --no-build)    BUILD=0; shift ;;
    -h|--help)     usage ;;
    *)             echo "ERROR: Unknown option: $1" >&2; usage 1 ;;
  esac
done

for cmd in latte java curl docker lsof; do
  command -v "${cmd}" >/dev/null || { echo "ERROR: '${cmd}' is not installed or not in PATH." >&2; exit 1; }
done
docker info >/dev/null 2>&1 || { echo "ERROR: The Docker daemon is not running or can't be reached." >&2; exit 1; }

# Accepts 90, 90s, 5m or 1h and prints seconds.
to_seconds() {
  if [[ "$1" =~ ^([1-9][0-9]*)([smh]?)$ ]]; then
    case "${BASH_REMATCH[2]}" in
      m) echo $(( BASH_REMATCH[1] * 60 )) ;;
      h) echo $(( BASH_REMATCH[1] * 3600 )) ;;
      *) echo "${BASH_REMATCH[1]}" ;;
    esac
  else
    echo "ERROR: [$1] is not a duration. Use a whole number with s, m or h, such as 90s, 5m or 1h." >&2
    exit 1
  fi
}

DURATION_SECS="$(to_seconds "${DURATION}")"
PROXY_IDLE_SECS="$(to_seconds "${PROXY_IDLE}")"
for n in "${SERVER_IDLE_MS}" "${JITTER_MS}"; do
  [[ "${n}" =~ ^[0-9]+$ ]] || { echo "ERROR: --server-idle and --jitter-ms must be whole numbers of milliseconds." >&2; exit 1; }
done
(( SERVER_IDLE_MS > JITTER_MS )) || { echo "ERROR: --server-idle must be longer than --jitter-ms." >&2; exit 1; }
if (( PROXY_IDLE_SECS * 1000 <= SERVER_IDLE_MS )); then
  echo "ERROR: --proxy-idle (${PROXY_IDLE}) must be longer than --server-idle (${SERVER_IDLE_MS} ms), or the proxy closes first and there is no race." >&2
  exit 1
fi
[[ "${PROXIES}" == "all" ]] && PROXIES="caddy,nginx,envoy"
IFS=, read -r -a PROXY_LIST <<<"${PROXIES}"
for proxy in "${PROXY_LIST[@]}"; do
  [[ "${proxy}" =~ ^(caddy|nginx|envoy)$ ]] || { echo "ERROR: Unknown proxy [${proxy}]. Use caddy, nginx, envoy or all." >&2; exit 1; }
done
if [[ -n "${LABEL}" && "${LABEL}" =~ [[:space:]/] ]]; then
  echo "ERROR: --label must not contain whitespace or '/' (got: ${LABEL})" >&2
  exit 1
fi

TIMESTAMP="$(date -u +%Y-%m-%dT%H-%M-%SZ)"
RUN_DIR="${OUTPUT_DIR:-${DEFAULT_OUTPUT_DIR}}/${TIMESTAMP}-keep-alive${LABEL:+-${LABEL}}"
mkdir -p "${RUN_DIR}"
CONTAINER="latte-http-keep-alive-$$"
SERVER_PID=""

cleanup() {
  docker rm -f "${CONTAINER}" >/dev/null 2>&1 || true
  if [[ -n "${SERVER_PID}" ]] && kill "${SERVER_PID}" 2>/dev/null; then
    # The server takes a few seconds to shut down; wait so the next run can bind its ports.
    for _ in $(seq 1 20); do
      kill -0 "${SERVER_PID}" 2>/dev/null || break
      sleep 0.5
    done
    kill -9 "${SERVER_PID}" 2>/dev/null || true
  fi
  local pids
  pids="$(lsof -ti tcp:8080 -sTCP:LISTEN 2>/dev/null || true)"
  [[ -n "${pids}" ]] && echo "${pids}" | xargs kill 2>/dev/null || true
}
trap cleanup EXIT INT TERM

for port in 8080 8443 "${PROXY_PORT}"; do
  if lsof -ti "tcp:${port}" -sTCP:LISTEN >/dev/null 2>&1; then
    echo "ERROR: Port ${port} is in use by PID $(lsof -ti "tcp:${port}" -sTCP:LISTEN | head -1)." >&2
    exit 1
  fi
done

if [[ "${BUILD}" == 1 ]]; then
  echo "--- Building self ---"
  (cd "${SELF_DIR}" && latte clean app) >"${RUN_DIR}/build.log" 2>&1 || {
    echo "ERROR: build failed. See ${RUN_DIR}/build.log" >&2
    exit 1
  }
fi

echo "--- Starting self (keep-alive timeout ${SERVER_IDLE_MS} ms) ---"
JAVA_OPTS="-Dorg.lattejava.http.benchmark.keepAliveTimeout=PT$(( SERVER_IDLE_MS / 1000 )).$(printf '%03d' $(( SERVER_IDLE_MS % 1000 )))S" \
  bash -c "cd '${SELF_DIR}/build/dist' && exec ./start.sh" >"${RUN_DIR}/server.log" 2>&1 &
for _ in $(seq 1 30); do
  curl -s -o /dev/null http://localhost:8080/ 2>/dev/null && break
  sleep 1
done
SERVER_PID="$(lsof -ti tcp:8080 -sTCP:LISTEN 2>/dev/null | head -1 || true)"
[[ -n "${SERVER_PID}" ]] || { echo "ERROR: Server did not start within 30s. See ${RUN_DIR}/server.log" >&2; exit 1; }

start_proxy() {
  local proxy="$1" config image mount args=()
  case "${proxy}" in
    caddy) config=Caddyfile;  image="caddy:2.11-alpine";             mount=/etc/caddy/Caddyfile ;;
    nginx) config=nginx.conf; image="nginx:alpine";                  mount=/etc/nginx/nginx.conf ;;
    envoy) config=envoy.yaml; image="envoyproxy/envoy:v1.36-latest"; mount=/etc/envoy/envoy.yaml
           # One worker, so every request goes through the same pooled connection.
           args=(envoy -c /etc/envoy/envoy.yaml --concurrency 1 --log-level warn) ;;
  esac
  sed "s/PROXY_IDLE/${PROXY_IDLE}/" "${TEMPLATE_DIR}/${config}" >"${RUN_DIR}/${proxy}-${config}"
  docker run -d --name "${CONTAINER}" --add-host host.docker.internal:host-gateway -p "${PROXY_PORT}:9080" \
    -v "${RUN_DIR}/${proxy}-${config}:${mount}:ro" "${image}" ${args[@]+"${args[@]}"} >/dev/null
  for _ in $(seq 1 30); do
    [[ "$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:${PROXY_PORT}/hello" 2>/dev/null)" == 200 ]] && return 0
    sleep 1
  done
  echo "ERROR: ${proxy} did not start within 30s. Its log:" >&2
  docker logs "${CONTAINER}" 2>&1 | tail -20 >&2
  exit 1
}

FAILED=0
SUMMARY=()
for proxy in "${PROXY_LIST[@]}"; do
  echo "--- ${proxy}: ${DURATION}, server idle ${SERVER_IDLE_MS} ms, proxy idle ${PROXY_IDLE}, jitter ${JITTER_MS} ms ---"
  start_proxy "${proxy}"
  log="${RUN_DIR}/${proxy}.csv"
  echo "request,method,gap_ms,status" >"${log}"
  n=0
  start=$SECONDS
  while (( SECONDS - start < DURATION_SECS )); do
    gap=$(( SERVER_IDLE_MS + RANDOM % (2 * JITTER_MS + 1) - JITTER_MS ))
    sleep "$(( gap / 1000 )).$(printf '%03d' $(( gap % 1000 )))"
    n=$(( n + 1 ))
    if (( n % 2 )); then
      method=GET
      status="$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "http://localhost:${PROXY_PORT}/hello" || true)"
    else
      method=POST
      status="$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 -X POST --data-binary 'keep-alive check' \
        -H 'Content-Type: application/octet-stream' "http://localhost:${PROXY_PORT}/load" || true)"
    fi
    echo "${n},${method},${gap},${status}" >>"${log}"
    [[ "${status}" == 200 ]] || echo "  request ${n} (${method}, ${gap} ms after the last) got [${status}]"
  done
  docker logs "${CONTAINER}" >"${RUN_DIR}/${proxy}.log" 2>&1 || true
  docker rm -f "${CONTAINER}" >/dev/null

  for method in GET POST; do
    total="$(awk -F, -v m="${method}" '$2 == m' "${log}" | wc -l | tr -d ' ')"
    bad="$(awk -F, -v m="${method}" '$2 == m && $4 != 200' "${log}" | wc -l | tr -d ' ')"
    SUMMARY+=("$(printf '%-6s %-5s %4d of %4d failed' "${proxy}" "${method}" "${bad}" "${total}")")
    (( bad > 0 )) && FAILED=1
  done
done

echo
printf '%s\n' "${SUMMARY[@]}" | tee "${RUN_DIR}/summary.txt"
echo "Results: ${RUN_DIR}"
if (( FAILED )); then
  echo "FAILED: requests failed when the server closed an idle connection the proxy was about to reuse."
  exit 1
fi
echo "PASSED"
