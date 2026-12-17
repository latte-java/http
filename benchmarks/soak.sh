#!/usr/bin/env bash

#
# Copyright (c) 2026, The Latte Project
#
# Licensed under the MIT License. See LICENSE in the project root for full license text.
#
# Soak test for the self server. Runs steady HTTP/1.1 keep-alive, HTTP/1.1 connection-churn and HTTP/2 load for a long
# time with a capped heap, samples the server's resources as it goes, then stops the load and checks that the server
# gives back what it used. Not part of run-benchmarks.sh or the build; run it by hand.
#

set -euo pipefail

ulimit -S -n 32768

# --- Defaults ---
DURATION="1h"
INTERVAL="60s"
CONNECTIONS=50
CHURN_RATE=200
HEAP="512m"
MAX_GROWTH=25
LABEL=""
OUTPUT_DIR=""
BUILD=1

SCRIPT_DIR="$(cd -P "$(dirname "${BASH_SOURCE[0]}")" >/dev/null && pwd)"
SELF_DIR="${SCRIPT_DIR}/self"
SCENARIO_DIR="${SCRIPT_DIR}/scenarios"
DEFAULT_OUTPUT_DIR="${SCRIPT_DIR}/stress-results"

usage() {
  cat <<EOF
Usage: $0 [OPTIONS]

Runs mixed load against the self server for a long time and checks for leaks: retained heap and platform threads must
not keep growing, and once the load stops and the keep-alive timeout passes, every connection must be closed and the
open file count back where it started.

Options:
  --duration    <time>   How long to run the load: 90s, 30m, 12h (default: ${DURATION})
  --interval    <time>   Time between resource samples (default: ${INTERVAL})
  --connections <n>      Keep-alive HTTP/1.1 connections; HTTP/2 uses a tenth of this (default: ${CONNECTIONS})
  --churn-rate  <n>      New HTTP/1.1 connections a second, one request each. 0 opens them as fast as the client can,
                         which on macOS runs out of local ports within a minute (default: ${CHURN_RATE})
  --heap        <size>   Server -Xmx, so a leak fails in hours rather than days (default: ${HEAP})
  --max-growth  <pct>    Allowed growth of retained heap and threads from the second quarter of the run to the last
                         (default: ${MAX_GROWTH})
  --label       <name>   Appended to the results directory name
  --output      <dir>    Where results go (default: benchmarks/stress-results/)
  --no-build             Reuse self/build/dist
  -h, --help             This message

Exits 1 if a load tool reported an error or a check failed.
EOF
  exit "${1:-0}"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --duration)    DURATION="$2"; shift 2 ;;
    --interval)    INTERVAL="$2"; shift 2 ;;
    --connections) CONNECTIONS="$2"; shift 2 ;;
    --churn-rate)  CHURN_RATE="$2"; shift 2 ;;
    --heap)        HEAP="$2"; shift 2 ;;
    --max-growth)  MAX_GROWTH="$2"; shift 2 ;;
    --label)       LABEL="$2"; shift 2 ;;
    --output)      OUTPUT_DIR="$2"; shift 2 ;;
    --no-build)    BUILD=0; shift ;;
    -h|--help)     usage ;;
    *)             echo "ERROR: Unknown option: $1" >&2; usage 1 ;;
  esac
done

for cmd in wrk h2load latte java jcmd jq curl lsof; do
  command -v "${cmd}" >/dev/null || { echo "ERROR: '${cmd}' is not installed or not in PATH." >&2; exit 1; }
done

# Accepts 90, 90s, 30m or 12h and prints seconds.
to_seconds() {
  if [[ "$1" =~ ^([1-9][0-9]*)([smh]?)$ ]]; then
    case "${BASH_REMATCH[2]}" in
      m) echo $(( BASH_REMATCH[1] * 60 )) ;;
      h) echo $(( BASH_REMATCH[1] * 3600 )) ;;
      *) echo "${BASH_REMATCH[1]}" ;;
    esac
  else
    echo "ERROR: [$1] is not a duration. Use a whole number with s, m or h, such as 90s, 30m or 12h." >&2
    exit 1
  fi
}

DURATION_SECS="$(to_seconds "${DURATION}")"
INTERVAL_SECS="$(to_seconds "${INTERVAL}")"
for n in "${CONNECTIONS}" "${MAX_GROWTH}"; do
  [[ "${n}" =~ ^[1-9][0-9]*$ ]] || { echo "ERROR: --connections and --max-growth must be positive integers." >&2; exit 1; }
done
[[ "${CHURN_RATE}" =~ ^[0-9]+$ ]] || { echo "ERROR: --churn-rate must be a whole number." >&2; exit 1; }
if [[ -n "${LABEL}" && "${LABEL}" =~ [[:space:]/] ]]; then
  echo "ERROR: --label must not contain whitespace or '/' (got: ${LABEL})" >&2
  exit 1
fi

# HTTP/2 gets a tenth of the connections, at least two.
H2_CONNECTIONS=$(( CONNECTIONS / 10 > 2 ? CONNECTIONS / 10 : 2 ))
# Churn runs on 4 client connections, each pausing between requests so together they open CHURN_RATE a second.
CHURN_CONNECTIONS=4
CHURN_DELAY_MS=0
(( CHURN_RATE > 0 )) && CHURN_DELAY_MS=$(( CHURN_CONNECTIONS * 1000 / CHURN_RATE ))
# The server's default keep-alive timeout. The drain check waits this long plus the reaper's 2 s and some slack.
KEEP_ALIVE_SECS=20
DRAIN_SECS=$(( KEEP_ALIVE_SECS + 10 ))

TIMESTAMP="$(date -u +%Y-%m-%dT%H-%M-%SZ)"
RUN_DIR="${OUTPUT_DIR:-${DEFAULT_OUTPUT_DIR}}/${TIMESTAMP}-soak${LABEL:+-${LABEL}}"
mkdir -p "${RUN_DIR}"
SAMPLES="${RUN_DIR}/samples.csv"
SERVER_LOG="${RUN_DIR}/server.log"

SERVER_PID=""
LOAD_PIDS=()

cleanup() {
  for pid in "${LOAD_PIDS[@]:-}"; do
    [[ -n "${pid}" ]] && kill "${pid}" 2>/dev/null || true
  done
  # By PID: a server whose accept thread died no longer listens on 8080 but still holds 8443.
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

for port in 8080 8443; do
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

# Main rewrites this file only when a count changes, so one left by an earlier run would be read as this run's.
STATS_FILE="${SELF_DIR}/build/dist/benchmark-instrumenter"
rm -f "${STATS_FILE}"

echo "--- Starting self (-Xmx${HEAP}) ---"
# The server outlives the load by the drain wait; give it an hour of slack past that.
RUNTIME_SECS=$(( DURATION_SECS + DRAIN_SECS + 3600 ))
JAVA_OPTS="-Xmx${HEAP} -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=${RUN_DIR}
  -XX:StartFlightRecording=filename=${RUN_DIR}/soak.jfr,maxsize=256m,dumponexit=true
  -Dorg.lattejava.http.benchmark.runtime=PT${RUNTIME_SECS}S" \
  bash -c "cd '${SELF_DIR}/build/dist' && exec ./start.sh" >"${SERVER_LOG}" 2>&1 &

for _ in $(seq 1 30); do
  if curl -s -o /dev/null -w "%{http_code}" http://localhost:8080/ 2>/dev/null | grep -q 200; then
    break
  fi
  sleep 1
done
SERVER_PID="$(lsof -ti tcp:8080 -sTCP:LISTEN 2>/dev/null | head -1 || true)"
if [[ -z "${SERVER_PID}" ]]; then
  echo "ERROR: Server did not start within 30s. See ${SERVER_LOG}" >&2
  exit 1
fi

# The server's own count from the instrumenter file Main rewrites every 2 s, by its label.
server_stat() {
  local value
  value="$(awk -v label="$1" 'index($0, label) { gsub(/[^0-9]/, "", $NF); print $NF; exit }' "${STATS_FILE}" 2>/dev/null || true)"
  echo "${value:-0}"
}

# One CSV row: elapsed seconds, then the resources. Retained heap is measured after a full GC so garbage doesn't hide
# or fake a trend.
sample() {
  local elapsed="$1"
  jcmd "${SERVER_PID}" GC.run >/dev/null 2>&1 || true
  local heap_kb rss_kb fds threads
  heap_kb="$(jcmd "${SERVER_PID}" GC.heap_info 2>/dev/null | awk '/used/ { for (i = 1; i <= NF; i++) if ($i == "used") { gsub(/[^0-9]/, "", $(i+1)); print $(i+1); exit } }')"
  rss_kb="$(ps -o rss= -p "${SERVER_PID}" | tr -d ' ')"
  fds="$(lsof -nP -p "${SERVER_PID}" 2>/dev/null | tail -n +2 | wc -l | tr -d ' ')"
  threads="$(jcmd "${SERVER_PID}" Thread.print 2>/dev/null | grep -c '^"' || true)"
  echo "${elapsed},${heap_kb:-0},${rss_kb:-0},${fds},${threads},$(server_stat 'Active workers'),$(server_stat 'Total connections'),$(server_stat 'Accepted requests'),$(server_stat 'Bad requests')" >>"${SAMPLES}"
}

echo "elapsed_s,heap_retained_kb,rss_kb,open_files,platform_threads,active_workers,total_connections,accepted_requests,bad_requests" >"${SAMPLES}"
sample 0
BASELINE_FDS="$(tail -1 "${SAMPLES}" | cut -d, -f4)"

echo "--- Load for ${DURATION} (${CONNECTIONS} keep-alive, ${H2_CONNECTIONS} HTTP/2, churn ${CHURN_RATE}/s), results in ${RUN_DIR} ---"
export SCENARIO_DIR CHURN_DELAY_MS
wrk -t2 -c"${CONNECTIONS}" -d"${DURATION_SECS}s" --latency -s "${SCENARIO_DIR}/mixed.lua" \
  http://localhost:8080 >"${RUN_DIR}/wrk-keep-alive.log" 2>&1 &
LOAD_PIDS+=($!)
wrk -t1 -c"${CHURN_CONNECTIONS}" -d"${DURATION_SECS}s" -s "${SCENARIO_DIR}/soak-churn.lua" \
  http://localhost:8080 >"${RUN_DIR}/wrk-churn.log" 2>&1 &
LOAD_PIDS+=($!)
h2load -t1 -c"${H2_CONNECTIONS}" -m10 -D"${DURATION_SECS}" http://localhost:8080/hello >"${RUN_DIR}/h2load.log" 2>&1 &
LOAD_PIDS+=($!)

START=$SECONDS
while (( SECONDS - START < DURATION_SECS )); do
  sleep "$(( INTERVAL_SECS < DURATION_SECS - (SECONDS - START) ? INTERVAL_SECS : DURATION_SECS - (SECONDS - START) ))"
  if ! kill -0 "${SERVER_PID}" 2>/dev/null; then
    echo "ERROR: The server exited during the load. See ${SERVER_LOG}" >&2
    exit 1
  fi
  # An OutOfMemoryError can kill the accept and reaper threads and leave the process running but not serving.
  if grep -q OutOfMemoryError "${SERVER_LOG}"; then
    echo "ERROR: The server ran out of heap during the load. See ${SERVER_LOG}; the heap dump is in ${RUN_DIR}" >&2
    exit 1
  fi
  sample $(( SECONDS - START ))
  printf '  %6ss  %s\n' "$(( SECONDS - START ))" "$(tail -1 "${SAMPLES}" | awk -F, '{ printf "heap %d MB, rss %d MB, files %d, threads %d, workers %d, requests %d", $2/1024, $3/1024, $4, $5, $6, $8 }')"
done

for pid in "${LOAD_PIDS[@]}"; do
  wait "${pid}" || true
done
LOAD_PIDS=()

echo "--- Load done; waiting ${DRAIN_SECS}s for idle connections to close ---"
sleep "${DRAIN_SECS}"
sample "drain"

# --- Checks ---

FAILURES=()

# wrk prints these only when they are non-zero. With Connection: close, wrk counts every server close as a read error
# and sometimes a write error, so the churn run is judged on connect errors, timeouts and status codes only. A connect
# error there with --churn-rate 0 is usually the client running out of local ports, not the server.
for log in wrk-keep-alive wrk-churn; do
  socket_errors="$(awk -v churn="$([[ ${log} == wrk-churn ]] && echo 1)" '/Socket errors:/ {
      gsub(/,/, "")
      if (churn) { if ($4 + $10 > 0) print "connect " $4 ", timeout " $10 }
      else if ($4 + $6 + $8 + $10 > 0) print "connect " $4 ", read " $6 ", write " $8 ", timeout " $10
    }' "${RUN_DIR}/${log}.log")"
  non_2xx="$(awk '/Non-2xx or 3xx responses:/ { print $NF }' "${RUN_DIR}/${log}.log")"
  [[ -n "${socket_errors}" ]] && FAILURES+=("${log}: socket errors (${socket_errors})")
  [[ -n "${non_2xx}" ]] && FAILURES+=("${log}: ${non_2xx} responses were not 2xx or 3xx")
done
h2_failed="$(awk '/^requests:/ { for (i = 1; i <= NF; i++) if ($i ~ /^(failed|errored|timeout)/) { gsub(/,/, "", $(i-1)); sum += $(i-1) } } END { print sum + 0 }' "${RUN_DIR}/h2load.log")"
(( h2_failed > 0 )) && FAILURES+=("h2load: ${h2_failed} requests failed, errored or timed out")

DRAIN_ROW="$(tail -1 "${SAMPLES}")"
DRAIN_WORKERS="$(echo "${DRAIN_ROW}" | cut -d, -f6)"
DRAIN_FDS="$(echo "${DRAIN_ROW}" | cut -d, -f4)"
(( DRAIN_WORKERS > 0 )) && FAILURES+=("${DRAIN_WORKERS} connections were still open ${DRAIN_SECS}s after the load stopped")
# JFR's repository and the JIT can open a few files over a run.
(( DRAIN_FDS > BASELINE_FDS + 10 )) && FAILURES+=("${DRAIN_FDS} files were open after the load stopped, against ${BASELINE_FDS} before it started")

# Trend: the median of the second quarter of samples against the last quarter. The first quarter is warm-up.
LOAD_ROWS="$(grep -v -e '^elapsed' -e '^0,' -e '^drain,' "${SAMPLES}")"
ROW_COUNT="$(echo "${LOAD_ROWS}" | grep -c . || true)"
TREND="skipped: ${ROW_COUNT} samples, at least 8 needed (lengthen --duration or shorten --interval)"
if (( ROW_COUNT >= 8 )); then
  median() { sort -n | awk '{ v[NR] = $1 } END { print (NR % 2) ? v[(NR + 1) / 2] : int((v[NR / 2] + v[NR / 2 + 1]) / 2) }'; }
  q=$(( ROW_COUNT / 4 ))
  TREND=""
  # column, name, absolute floor below which growth is noise
  for spec in "2 retained-heap-kb 8192" "5 platform-threads 5"; do
    read -r col name floor <<<"${spec}"
    early="$(echo "${LOAD_ROWS}" | sed -n "$(( q + 1 )),$(( 2 * q ))p" | cut -d, -f"${col}" | median)"
    late="$(echo "${LOAD_ROWS}" | tail -n "${q}" | cut -d, -f"${col}" | median)"
    TREND+="${name} ${early} -> ${late}; "
    if (( late > early + floor && (late - early) * 100 > early * MAX_GROWTH )); then
      FAILURES+=("${name} grew from ${early} to ${late}, more than ${MAX_GROWTH}%")
    fi
  done
fi

TREND="${TREND%; }"
REQUESTS="$(echo "${DRAIN_ROW}" | cut -d, -f8)"
BAD_REQUESTS="$(echo "${DRAIN_ROW}" | cut -d, -f9)"
jq -n \
  --arg duration "${DURATION}" --arg heap "${HEAP}" --argjson connections "${CONNECTIONS}" \
  --argjson churn_rate "${CHURN_RATE}" \
  --arg git "$(git -C "${SCRIPT_DIR}" rev-parse --short HEAD 2>/dev/null || echo unknown)" \
  --argjson requests "${REQUESTS:-0}" --argjson bad_requests "${BAD_REQUESTS:-0}" \
  --argjson baseline_fds "${BASELINE_FDS}" --argjson drain_fds "${DRAIN_FDS}" --argjson drain_workers "${DRAIN_WORKERS}" \
  --arg trend "${TREND}" \
  --argjson failures "$(printf '%s\n' "${FAILURES[@]:-}" | jq -R . | jq -s 'map(select(. != ""))')" \
  '{duration: $duration, heap: $heap, connections: $connections, churn_rate: $churn_rate, git: $git, requests: $requests,
    bad_requests: $bad_requests, open_files: {before: $baseline_fds, after_drain: $drain_fds},
    workers_after_drain: $drain_workers, trend: $trend, failures: $failures, passed: ($failures | length == 0)}' \
  >"${RUN_DIR}/summary.json"

echo
echo "Requests:  ${REQUESTS} (${BAD_REQUESTS} bad)"
echo "Files:     ${BASELINE_FDS} before, ${DRAIN_FDS} after the drain"
echo "Workers:   ${DRAIN_WORKERS} after the drain"
echo "Trend:     ${TREND}"
echo "Results:   ${RUN_DIR}"
if (( ${#FAILURES[@]} > 0 )); then
  echo
  echo "FAILED:"
  printf '  - %s\n' "${FAILURES[@]}"
  exit 1
fi
echo "PASSED"
