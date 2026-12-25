#!/usr/bin/env bash

#
# Copyright (c) 2025, FusionAuth, All Rights Reserved
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
# either express or implied. See the License for the specific
# language governing permissions and limitations under the License.
#

set -euo pipefail

# Raise the soft file descriptor limit for this process and its children (wrk, server start.sh, etc.).
# macOS defaults can be as low as 256, which is insufficient for high-concurrency benchmarks where
# wrk opens 1000+ simultaneous connections. This only affects the current process tree — it does not
# change system defaults or persist after the script exits. Linux and macOS only.
ulimit -S -n 32768

# Resolve script directory
SOURCE="${BASH_SOURCE[0]}"
while [[ -h ${SOURCE} ]]; do
  SCRIPT_DIR="$(cd -P "$(dirname "${SOURCE}")" >/dev/null && pwd)"
  SOURCE="$(readlink "${SOURCE}")"
  [[ ${SOURCE} != /* ]] && SOURCE="${SCRIPT_DIR}/${SOURCE}"
done
SCRIPT_DIR="$(cd -P "$(dirname "${SOURCE}")" >/dev/null && pwd)"

# Defaults
ALL_SERVERS="self jdk-httpserver jetty netty tomcat helidon undertow"
ALL_SCENARIOS="baseline hello post-load large-file high-concurrency mixed browser-headers h2-hello h2-high-stream-concurrency h2-high-connection-concurrency h2-compute h2-io h2-stream h2-large-response h2-tls-hello h2-tls-high-stream-concurrency"
SERVERS="${ALL_SERVERS}"
SCENARIOS="${ALL_SCENARIOS}"
LABEL=""
OUTPUT_DIR="${SCRIPT_DIR}/results"
DURATION="30s"
TRIALS=""
QUICK=0
NO_BUILD=0
DO_UPDATE=0
COOLDOWN=0
COOLDOWN_PAUSE_S=60

usage() {
  echo "Usage: $0 [OPTIONS]"
  echo ""
  echo "Options:"
  echo "  --servers <list>     Comma-separated server list (default: all)"
  echo "                       Available: ${ALL_SERVERS// /, }"
  echo "  --scenarios <list>   Comma-separated scenario list (default: all)"
  echo "                       Available: ${ALL_SCENARIOS// /, }"
  echo "  --label <name>       Label for the results file"
  echo "  --output <dir>       Output directory (default: benchmarks/results/)"
  echo "  --duration <time>    Duration per scenario (default: 30s)"
  echo "  --trials <n>         Number of trials per scenario (default: 3; 1 with --quick)"
  echo "  --quick              One 5s trial per scenario (smoke runs)"
  echo "  --no-build           Skip the server builds (reuse each server's build/dist)"
  echo "  --cooldown           Before each server, wait until the CPU is back within 2°C of its temperature"
  echo "                       before the first build, so run order gives no server an edge."
  echo "                       On Linux it pauses 60s before each one instead."
  echo "                       Strongly recommended for any run you compare or publish."
  echo "  --cooldown-pause <s> Seconds --cooldown pauses on Linux (default: 60)"
  echo "  --update             Run update-benchmarks.sh on the results when the run completes"
  echo "  -h, --help           Show this help"
  exit 0
}

# Parse arguments
# The options this run was started with, recorded in the results so the report can show how to reproduce it.
RUN_COMMAND="./run-benchmarks.sh"
for arg in "$@"; do
  # Quote only what the shell would change. %q alone also escapes the commas in a list.
  [[ "${arg}" =~ ^[A-Za-z0-9_,./:=-]+$ ]] || printf -v arg '%q' "${arg}"
  RUN_COMMAND+=" ${arg}"
done
while [[ $# -gt 0 ]]; do
  case "$1" in
    --servers)   SERVERS="${2//,/ }"; shift 2 ;;
    --scenarios) SCENARIOS="${2//,/ }"; shift 2 ;;
    --label)     LABEL="$2"; shift 2 ;;
    --output)    OUTPUT_DIR="$2"; shift 2 ;;
    --duration)  DURATION="$2"; shift 2 ;;
    --trials)    TRIALS="$2"; shift 2 ;;
    --quick)     QUICK=1; shift ;;
    --no-build)  NO_BUILD=1; shift ;;
    --cooldown)  COOLDOWN=1; shift ;;
    --cooldown-pause) COOLDOWN_PAUSE_S="$2"; shift 2 ;;
    --update)    DO_UPDATE=1; shift ;;
    -h|--help)   usage ;;
    *)           echo "Unknown option: $1"; usage ;;
  esac
done

# --- Prerequisites ---

if [[ ! "${COOLDOWN_PAUSE_S}" =~ ^[0-9]+$ ]]; then
  echo "ERROR: --cooldown-pause takes a whole number of seconds, not [${COOLDOWN_PAUSE_S}]." >&2
  exit 1
fi
if [[ "${COOLDOWN}" -eq 0 && "${QUICK}" -eq 0 ]]; then
  echo "WARNING: Running without --cooldown. Each server starts on a CPU the ones before it heated, so run order" >&2
  echo "can change the ranking. Use --cooldown for any run you compare or publish." >&2
fi

check_command() {
  if ! command -v "$1" &>/dev/null; then
    echo "ERROR: '$1' is not installed or not in PATH."
    exit 1
  fi
}

check_command wrk
check_command latte
check_command java
check_command curl
check_command jq

# h2load is optional — h2-* scenarios are skipped gracefully when it is absent.
HAS_H2LOAD=1
if ! command -v h2load &>/dev/null; then
  HAS_H2LOAD=0
fi

# Tomcat's catalina.sh falls back to `/usr/libexec/java_home` when JAVA_HOME is unset. On macOS that returns whichever JDK Apple's
# system-wide registry chooses (often the oldest one — on this dev machine, JDK 8), which does not recognize --add-opens and refuses
# to start. Resolve JAVA_HOME from whatever `java` is on PATH so every server runs on the same JDK we're benchmarking with.
if [[ -z "${JAVA_HOME:-}" ]]; then
  RESOLVED_JAVA_HOME="$(java -XshowSettings:properties -version 2>&1 | awk -F' = ' '/java.home/ {print $2; exit}')"
  if [[ -n "${RESOLVED_JAVA_HOME}" && -d "${RESOLVED_JAVA_HOME}" ]]; then
    export JAVA_HOME="${RESOLVED_JAVA_HOME}"
  fi
fi

# --- Parse duration to seconds ---

duration_to_seconds() {
  local dur="$1"
  local num="${dur%[smhSMH]}"
  local unit="${dur#"${num}"}"
  case "${unit}" in
    s|S|"") echo "${num}" ;;
    m|M)    echo $(( num * 60 )) ;;
    h|H)    echo $(( num * 3600 )) ;;
    *)      echo "${num}" ;;
  esac
}

if [[ "${QUICK}" -eq 1 ]]; then
  DURATION="5s"
  TRIALS="${TRIALS:-1}"
fi
TRIALS="${TRIALS:-3}"
DURATION_SECS="$(duration_to_seconds "${DURATION}")"

# Prints the hottest CPU die temperature in °C, or nothing when it can't be read. macOS on Apple Silicon only: it runs
# thermal/cpu-temp.swift, compiled into thermal/build/ when the source is newer than the binary.
cpu_temp() {
  local src="${SCRIPT_DIR}/thermal/cpu-temp.swift" tool="${SCRIPT_DIR}/thermal/build/cpu-temp"
  if [[ ! "${tool}" -nt "${src}" ]]; then
    mkdir -p "$(dirname "${tool}")"
    swiftc -O -o "${tool}" "${src}" >/dev/null 2>&1 || return 0
  fi
  "${tool}" 2>/dev/null || true
}

# On macOS, waits until the CPU is back at or below COOLDOWN_LIMIT_C, for at most COOLDOWN_MAX_S, and records the
# temperature the server starts at in COOLDOWN_JSON. Elsewhere, pauses for COOLDOWN_PAUSE_S.
cooldown() {
  local server="$1" start="${SECONDS}" temp
  if [[ "$(uname -s)" != "Darwin" ]]; then
    echo "    cooldown: pausing ${COOLDOWN_PAUSE_S}s"
    sleep "${COOLDOWN_PAUSE_S}"
    return
  fi
  temp="$(cpu_temp)"
  while awk -v t="${temp}" -v limit="${COOLDOWN_LIMIT_C}" 'BEGIN { exit !(t > limit) }'; do
    if (( SECONDS - start >= COOLDOWN_MAX_S )); then
      echo "    cooldown: still ${temp}°C after $(( SECONDS - start ))s, starting anyway" >&2
      break
    fi
    sleep 15
    temp="$(cpu_temp)"
  done
  echo "    cooldown: ${temp}°C after $(( SECONDS - start ))s"
  COOLDOWN_JSON="$(jq -c --arg s "${server}" --arg t "${temp}" --argjson w "$(( SECONDS - start ))" \
    '. + [{server: $s, startC: ($t | if . == "" then null else tonumber end), waitedS: $w}]' <<< "${COOLDOWN_JSON}")"
}

# Servers run one after another, and a fanless laptop slows down as it heats, so without a pause each server would
# start on a machine the ones before it had heated. With --cooldown, before each server starts the run waits until the
# hottest CPU die sensor is back within COOLDOWN_TOLERANCE_C of its reading here.
COOLDOWN_TOLERANCE_C=2
COOLDOWN_MAX_S=1800
COOLDOWN_LIMIT_C=""
COOLDOWN_JSON="[]"
if [[ "${COOLDOWN}" -eq 1 && "$(uname -s)" == "Darwin" ]]; then
  # The first call can compile the reader, so let that heat pass before the reference reading.
  cpu_temp >/dev/null
  sleep 15
  START_TEMP="$(cpu_temp)"
  if [[ -z "${START_TEMP}" ]]; then
    echo "ERROR: --cooldown couldn't read the CPU temperature. It needs macOS on Apple Silicon, and swiftc from the"
    echo "Xcode Command Line Tools to build thermal/cpu-temp.swift. Run without --cooldown."
    exit 1
  fi
  COOLDOWN_LIMIT_C="$(awk -v t="${START_TEMP}" -v d="${COOLDOWN_TOLERANCE_C}" 'BEGIN { printf "%.1f", t + d }')"
fi

# --- Elapsed timer helpers ---
# Starts a background process that prints elapsed time on the current line.
# Usage: start_timer "prefix message"
#        ... long-running command ...
#        stop_timer
TIMER_PID=""
TIMER_START=0
start_timer() {
  local msg="$1"
  TIMER_START="${SECONDS}"
  (
    while true; do
      local elapsed=$(( SECONDS - TIMER_START ))
      printf "\r    %s ... %ds" "${msg}" "${elapsed}"
      sleep 1
    done
  ) &
  TIMER_PID=$!
}

stop_timer() {
  if [[ -n "${TIMER_PID}" ]]; then
    kill "${TIMER_PID}" 2>/dev/null || true
    wait "${TIMER_PID}" 2>/dev/null || true
    TIMER_PID=""
    printf "\r\033[K"  # Clear the timer line
  fi
  TIMER_ELAPSED=$(( SECONDS - TIMER_START ))
}
cleanup_on_exit() {
  stop_timer
  # If set -e or a Ctrl+C aborts the script mid-scenario, stop_server is never called explicitly.
  # Try to clean up whatever server PID is currently tracked.
  if [[ -n "${SERVER_PID:-}" ]]; then
    kill -- -"${SERVER_PID}" 2>/dev/null || kill "${SERVER_PID}" 2>/dev/null || true
    kill -9 -- -"${SERVER_PID}" 2>/dev/null || kill -9 "${SERVER_PID}" 2>/dev/null || true
  fi
}
trap cleanup_on_exit EXIT

# --- Banner ---

SUITE_START="${SECONDS}"
SUITE_START_TIME="$(date '+%H:%M:%S')"
echo "=== latte-java http Benchmark Suite (started ${SUITE_START_TIME}) ==="
echo ""

# --- System metadata ---

OS="$(uname -s)"
ARCH="$(uname -m)"
CPU_CORES="$(getconf _NPROCESSORS_ONLN 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo unknown)"
if [[ "${OS}" == "Darwin" ]]; then
  CPU_MODEL="$(sysctl -n machdep.cpu.brand_string 2>/dev/null || echo unknown)"
  RAM_GB="$(( $(sysctl -n hw.memsize 2>/dev/null || echo 0) / 1073741824 ))"
  MACHINE_MODEL="$(system_profiler SPHardwareDataType 2>/dev/null | grep 'Model Name' | sed 's/.*: *//' || echo unknown)"
  OS_VERSION="$(sw_vers -productName 2>/dev/null || echo macOS) $(sw_vers -productVersion 2>/dev/null || echo unknown)"
else
  CPU_MODEL="$(lscpu 2>/dev/null | grep 'Model name' | sed 's/.*: *//' || echo unknown)"
  RAM_GB="$(( $(grep MemTotal /proc/meminfo 2>/dev/null | awk '{print $2}' || echo 0) / 1048576 ))"
  MACHINE_MODEL="$(cat /sys/devices/virtual/dmi/id/product_name 2>/dev/null || echo unknown)"
  if [[ -f /etc/os-release ]]; then
    OS_VERSION="$(. /etc/os-release && echo "${PRETTY_NAME}")"
  else
    OS_VERSION="Linux $(uname -r)"
  fi
fi
JAVA_VERSION="$(java -version 2>&1 | head -1 || echo unknown)"
GIT_COMMIT="$(git -C "${SCRIPT_DIR}/.." rev-parse --short HEAD 2>/dev/null || echo unknown)"
GIT_DIRTY=false
if [[ -n "$(git -C "${SCRIPT_DIR}/.." status --porcelain --untracked-files=no 2>/dev/null)" ]]; then
  GIT_DIRTY=true
fi
# The version a server's project.latte assigns to a variable. Args: $1=server, $2=variable
server_version() {
  sed -n "s/^$2 *= *\"\([^\"]*\)\".*/\1/p" "${SCRIPT_DIR}/$1/project.latte"
}
LIBRARY_VERSIONS="$(jq -n \
  --arg latte "$(sed -n 's/.*name: "http", version: "\([^"]*\)".*/\1/p' "${SCRIPT_DIR}/../project.latte")" \
  --arg jetty "$(server_version jetty jettyVersion)" \
  --arg netty "$(server_version netty nettyVersion)" \
  --arg tomcat "$(server_version tomcat tomcatVersion)" \
  --arg helidon "$(server_version helidon helidonVersion)" \
  --arg undertow "$(server_version undertow undertowVersion)" \
  '{"Latte http": $latte, Jetty: $jetty, Netty: $netty, "Apache Tomcat": $tomcat, Helidon: $helidon, Undertow: $undertow}')"
WRK_VERSION="$(set +o pipefail; wrk -v 2>&1 | head -1)"
H2LOAD_VERSION=""
if [[ "${HAS_H2LOAD}" == "1" ]]; then
  H2LOAD_VERSION="$(set +o pipefail; h2load --version 2>&1 | head -1)"
fi

echo "Machine:  ${MACHINE_MODEL}"
echo "OS:       ${OS_VERSION}"
echo "System:   ${OS} ${ARCH}, ${CPU_CORES} cores, ${RAM_GB}GB RAM"
echo "CPU:      ${CPU_MODEL}"
echo "Java:     ${JAVA_VERSION}"
echo "wrk:      ${WRK_VERSION}"
if [[ "${HAS_H2LOAD}" == "1" ]]; then
  echo "h2load:   ${H2LOAD_VERSION}"
else
  echo "h2load:   not installed (h2-* scenarios will be skipped; brew install nghttp2)"
fi
echo "Duration: ${DURATION} (${DURATION_SECS}s)"
echo "Commit:   ${GIT_COMMIT}$([[ "${GIT_DIRTY}" == true ]] && echo " (uncommitted changes)")"
if [[ -n "${COOLDOWN_LIMIT_C}" ]]; then
  echo "Cooldown: CPU at ${START_TEMP}°C, so each server starts at or below ${COOLDOWN_LIMIT_C}°C"
fi
echo ""

# --- Scenario configuration ---
# Maps scenario name -> "tool threads connections [streams] endpoint"
# tool is "wrk" or "h2load"
# wrk entries:    tool threads connections endpoint
# h2load entries: tool threads connections streams endpoint

scenario_config() {
  case "$1" in
    baseline)            echo "wrk    12 100    /" ;;
    hello)               echo "wrk    12 100    /hello" ;;
    post-load)           echo "wrk    12 100    /load" ;;
    large-file)          echo "wrk    4  10     /file?size=1048576" ;;
    high-concurrency)    echo "wrk    12 1000   /" ;;
    mixed)               echo "wrk    12 100    /" ;;
    browser-headers)     echo "wrk    12 100    /" ;;
    h2-hello)                       echo "h2load 1  1    100 /hello" ;;                # 1 thread, 1 TCP connection, 100 streams
    h2-high-stream-concurrency)     echo "h2load 4  10   100 /hello" ;;                # 10 conns x 100 streams: many-streams-per-conn (backend / proxy shape)
    h2-high-connection-concurrency) echo "h2load 4  500  2   /hello" ;;                # 500 conns x 2 streams: many-conns-few-streams (browser / CDN shape)
    h2-compute)                     echo "h2load 4  10   100 /compute?rounds=5000" ;;  # CPU-bound: chained SHA-256 ~500us-1ms/req
    h2-io)                          echo "h2load 4  10   100 /io?ms=10" ;;             # blocking-IO: 10ms downstream call simulation
    h2-stream)                      echo "h2load 4  10   100 /stream?size=131072" ;;   # 128KB chunked response per stream (handler forces per-chunk flush)
    h2-large-response)              echo "h2load 4  10   100 /large-response?size=131072" ;;   # 128KB one-shot response (handler writes whole body, server chooses framing)
    h2-tls-hello)                       echo "h2load 1  1    100 /hello" ;;            # same shape as h2-hello but over TLS+ALPN
    h2-tls-high-stream-concurrency)     echo "h2load 4  10   100 /hello" ;;            # same shape as h2-high-stream-concurrency but over TLS+ALPN
    *)                   echo ""; return 1 ;;
  esac
}

# --- Server build and start configuration ---

server_build_target() {
  case "$1" in
    tomcat) echo "clean tomcat" ;;
    *)      echo "clean app" ;;
  esac
}

start_server() {
  local server="$1"
  local server_dir="${SCRIPT_DIR}/${server}"
  local log_file="${server_dir}/build/server.log"

  case "${server}" in
    tomcat)
      (cd "${server_dir}/build/dist/tomcat/apache-tomcat/bin" && ./catalina.sh run) >"${log_file}" 2>&1 &
      ;;
    *)
      (cd "${server_dir}/build/dist" && ./start.sh) >"${log_file}" 2>&1 &
      ;;
  esac

  SERVER_PID=$!
}

wait_for_server() {
  local server="$1"
  local timeout=30
  local elapsed=0
  # The "self" server uses h2c prior-knowledge; plain HTTP/1.1 curl will fail.
  # Use --http2-prior-knowledge for that server so the health-check actually connects.
  local curl_extra_flags=""
  if [[ "${server}" == "self" ]]; then
    curl_extra_flags="--http2-prior-knowledge"
  fi
  while [[ ${elapsed} -lt ${timeout} ]]; do
    if curl ${curl_extra_flags} -s -o /dev/null -w "%{http_code}" http://127.0.0.1:8080/ 2>/dev/null | grep -q "200"; then
      return 0
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done
  echo "ERROR: Server did not start within ${timeout}s"
  return 1
}

stop_server() {
  if [[ -n "${SERVER_PID:-}" ]]; then
    # Kill the process group to ensure child processes are also terminated
    kill -- -"${SERVER_PID}" 2>/dev/null || kill "${SERVER_PID}" 2>/dev/null || true
    wait "${SERVER_PID}" 2>/dev/null || true
    SERVER_PID=""
  fi

  # Also check for anything still on port 8080
  local pids
  pids="$(lsof -ti :8080 2>/dev/null || true)"
  if [[ -n "${pids}" ]]; then
    echo "${pids}" | xargs kill 2>/dev/null || true
    sleep 1
  fi
}

# --- Run a single wrk benchmark ---
# Args: $1=server, $2=scenario, $3=threads, $4=connections, $5=endpoint, $6=trial
# Appends result to RESULTS_JSON
run_wrk_benchmark() {
  local server="$1" scenario="$2" threads="$3" connections="$4" endpoint="$5" trial="$6"

  local trial_label=""
  if [[ "${TRIALS}" -gt 1 ]]; then
    trial_label=" [trial ${trial}/${TRIALS}]"
  fi
  echo "  [wrk] Running: ${scenario} (${threads}t, ${connections}c, ${DURATION}) -> ${endpoint}${trial_label}"

  # Run wrk and capture JSON output from the Lua done() callback
  start_timer "[wrk] ${server}/${scenario}${trial_label}"
  local wrk_output
  wrk_output="$(wrk -t"${threads}" -c"${connections}" -d"${DURATION}" \
    -s "${SCENARIO_DIR}/${scenario}.lua" \
    "http://localhost:8080${endpoint}" 2>&1)"
  stop_timer

  # The JSON line is the last line of output (from the done() callback)
  local json_line
  json_line="$(echo "${wrk_output}" | grep '^{' | tail -1)"

  if [[ -z "${json_line}" ]]; then
    echo "    WARNING: No JSON output from wrk for ${server}/${scenario}"
    echo "    wrk output: ${wrk_output}"
    return
  fi

  # Build the result entry
  local result_entry
  result_entry="$(jq -n \
    --arg server "${server}" \
    --arg tool "wrk" \
    --arg protocol "http/1.1" \
    --arg scenario "${scenario}" \
    --argjson threads "${threads}" \
    --argjson connections "${connections}" \
    --arg duration "${DURATION}" \
    --arg endpoint "${endpoint}" \
    --argjson trial "${trial}" \
    --argjson metrics "${json_line}" \
    '{
      server: $server,
      tool: $tool,
      protocol: $protocol,
      scenario: $scenario,
      config: { threads: $threads, connections: $connections, duration: $duration, endpoint: $endpoint, trial: $trial },
      metrics: $metrics
    }'
  )"

  RESULTS_JSON="$(echo "${RESULTS_JSON}" | jq --argjson entry "${result_entry}" '. + [$entry]')"

  # Print summary
  local rps avg_lat p99_lat errors
  rps="$(echo "${json_line}" | jq -r '.rps')"
  avg_lat="$(echo "${json_line}" | jq -r '.avg_latency_us')"
  p99_lat="$(echo "${json_line}" | jq -r '.p99_us')"
  errors="$(echo "${json_line}" | jq -r '.errors_connect + .errors_read + .errors_write + .errors_timeout')"
  printf "    RPS: %'.0f | Avg Latency: %'.0f us | P99: %'.0f us | Errors: %d | Duration: %ds\n" \
    "${rps}" "${avg_lat}" "${p99_lat}" "${errors}" "${TIMER_ELAPSED}"
}

# --- Run a single h2load benchmark ---
# Args: $1=server, $2=scenario, $3=threads, $4=connections, $5=streams, $6=endpoint, $7=trial
# Appends result to RESULTS_JSON
run_h2load_benchmark() {
  local server="$1" scenario="$2" threads="$3" connections="$4" streams="$5" endpoint="$6" trial="$7"

  local trial_label=""
  if [[ "${TRIALS}" -gt 1 ]]; then
    trial_label=" [trial ${trial}/${TRIALS}]"
  fi
  echo "  [h2load] Running: ${scenario} (${threads}t, ${connections}c, ${streams}s, ${DURATION}) -> ${endpoint}${trial_label}"

  start_timer "[h2load] ${server}/${scenario}${trial_label}"

  # h2-tls-* scenarios go over TLS+ALPN on port 8443; cleartext h2c uses port 8080.
  # h2load uses SSL_VERIFY_NONE by default for client TLS — no flag needed to accept the
  # self-signed benchmark cert. (--ca-file does not exist on h2load.)
  local h2load_url
  if [[ "${scenario}" == h2-tls-* ]]; then
    h2load_url="https://127.0.0.1:8443${endpoint}"
  else
    h2load_url="http://127.0.0.1:8080${endpoint}"
  fi

  local h2load_output h2load_exit
  set +e
  h2load_output="$(h2load \
    --duration="${DURATION_SECS}" \
    --clients="${connections}" \
    --max-concurrent-streams="${streams}" \
    --threads="${threads}" \
    "${h2load_url}" 2>&1)"
  h2load_exit=$?
  set -e
  stop_timer

  if [[ ${h2load_exit} -ne 0 ]]; then
    echo "    h2load exited ${h2load_exit}; output:"
    echo "${h2load_output}" | sed 's/^/      /'
    # Don't bubble up — leave parsing to record zero metrics; the outer cleanup will still kill the server.
  fi

  # Parse h2load text output.
  # h2load summary line: "finished in Xs, NNN.NN req/s, ..." -> rps
  # h2load latency table: its columns depend on the version, so each value is found by its column name.
  #   before 1.69.0: min, max, mean, sd, +/- sd                      (no p99)
  #     "time for request:       81us     39.12ms      792us      1.02ms    91.20%"
  #   from 1.69.0:   min, max, median, p95, p99, mean, sd, +/- sd
  #     "request     :       81us     39.12ms       685us     1.45ms     2.12ms      792us   ..."
  # "status codes: N 2xx, ..." -> errors = total - 2xx
  local rps avg_lat_us p99_us errors total_req succeeded

  rps="$(echo "${h2load_output}" | grep -E 'req/s' | grep -oE '[0-9]+(\.[0-9]+)?\s+req/s' | grep -oE '^[0-9]+(\.[0-9]+)?' | head -1)"

  # Prints the request row's value under the named column, or nothing when this h2load has no such column.
  h2load_request_stat() {
    echo "${h2load_output}" | awk -v column="$1" '
      $1 == "min" && $2 == "max" { for (i = 1; i <= NF; i++) if ($i == column && !index_of) index_of = i; next }
      /^(time for )?request *:/ { sub(/^[^:]*:/, ""); count = split($0, values, " "); if (index_of && index_of <= count) print values[index_of]; exit }'
  }

  avg_lat_us="$(h2load_request_stat mean)"
  p99_us="$(h2load_request_stat p99)"

  # Convert latency strings like "1.23ms" or "456us" to microseconds
  convert_to_us() {
    local val="$1"
    local num unit
    num="$(echo "${val}" | grep -oE '^[0-9.]+')"
    unit="$(echo "${val}" | grep -oE '[a-z]+$')"
    case "${unit}" in
      us)  printf "%.0f" "${num}" ;;
      ms)  printf "%.0f" "$(echo "${num} * 1000" | bc)" ;;
      s)   printf "%.0f" "$(echo "${num} * 1000000" | bc)" ;;
      *)   echo "0" ;;
    esac
  }

  avg_lat_us="$(convert_to_us "${avg_lat_us:-0us}")"
  # A missing p99 is stored as null, not zero, so that it is never read as a measured value.
  local p99_label="n/a"
  if [[ -n "${p99_us}" ]]; then
    p99_us="$(convert_to_us "${p99_us}")"
    p99_label="$(printf "%'.0f us" "${p99_us}")"
  else
    p99_us="null"
  fi
  rps="${rps:-0}"

  # Count errors: total requests minus succeeded (2xx)
  total_req="$(echo "${h2load_output}" | grep 'requests:' | grep -oE '[0-9]+ total' | grep -oE '^[0-9]+' | head -1)"
  succeeded="$(echo "${h2load_output}" | grep 'status codes:' | grep -oE '[0-9]+ 2xx' | grep -oE '^[0-9]+' | head -1)"
  total_req="${total_req:-0}"
  succeeded="${succeeded:-0}"
  errors=$(( total_req - succeeded ))
  if [[ "${errors}" -lt 0 ]]; then errors=0; fi

  if [[ "${rps}" == "0" ]]; then
    echo "    WARNING: Could not parse h2load output for ${server}/${scenario}"
    echo "    h2load output: ${h2load_output}"
    return
  fi

  # Build the result entry
  local result_entry
  result_entry="$(jq -n \
    --arg server "${server}" \
    --arg tool "h2load" \
    --arg protocol "h2c" \
    --arg scenario "${scenario}" \
    --argjson threads "${threads}" \
    --argjson connections "${connections}" \
    --argjson streams "${streams}" \
    --arg duration "${DURATION}" \
    --arg endpoint "${endpoint}" \
    --argjson trial "${trial}" \
    --argjson rps "${rps}" \
    --argjson avg_latency_us "${avg_lat_us}" \
    --argjson p99_us "${p99_us}" \
    --argjson errors "${errors}" \
    '{
      server: $server,
      tool: $tool,
      protocol: $protocol,
      scenario: $scenario,
      config: { threads: $threads, connections: $connections, streams: $streams, duration: $duration, endpoint: $endpoint, trial: $trial },
      metrics: { rps: $rps, avg_latency_us: $avg_latency_us, p99_us: $p99_us, errors_connect: 0, errors_read: 0, errors_write: 0, errors_timeout: 0, errors_other: $errors }
    }'
  )"

  RESULTS_JSON="$(echo "${RESULTS_JSON}" | jq --argjson entry "${result_entry}" '. + [$entry]')"

  printf "    RPS: %'.0f | Avg Latency: %'.0f us | P99: %s | Errors: %d | Duration: %ds\n" \
    "${rps}" "${avg_lat_us}" "${p99_label}" "${errors}" "${TIMER_ELAPSED}"
}

# --- Run benchmarks ---

SCENARIO_DIR="${SCRIPT_DIR}/scenarios"
export SCENARIO_DIR

mkdir -p "${OUTPUT_DIR}"

TIMESTAMP="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
# Use ISO timestamp for filename (colons replaced with dashes for filesystem safety)
DATE_LABEL="$(date -u +%Y-%m-%dT%H-%M-%SZ)"
if [[ -n "${LABEL}" ]]; then
  RESULT_FILE="${OUTPUT_DIR}/${DATE_LABEL}-${LABEL}.json"
else
  RESULT_FILE="${OUTPUT_DIR}/${DATE_LABEL}.json"
fi

# Collect all results as JSON array elements
RESULTS_JSON="[]"

for server in ${SERVERS}; do
  server_dir="${SCRIPT_DIR}/${server}"

  if [[ ! -d "${server_dir}" ]]; then
    echo "WARNING: Server directory not found: ${server_dir}, skipping."
    continue
  fi

  if [[ "${NO_BUILD}" -eq 0 ]]; then
    echo "--- Building ${server} ---"
    build_target="$(server_build_target "${server}")"
    (cd "${server_dir}" && latte ${build_target}) || {
      echo "ERROR: Failed to build ${server}, skipping."
      continue
    }
  elif [[ ! -d "${server_dir}/build/dist" ]]; then
    echo "ERROR: --no-build needs an earlier build of ${server} in ${server_dir}/build/dist, skipping."
    continue
  fi

  if [[ "${COOLDOWN}" -eq 1 ]]; then
    cooldown "${server}"
  fi

  echo "--- Starting ${server} ---"
  stop_server
  start_server "${server}"

  if ! wait_for_server "${server}"; then
    echo "ERROR: ${server} failed to start, skipping."
    stop_server
    continue
  fi

  echo "--- ${server} is ready on port 8080 ---"
  echo ""

  for scenario in ${SCENARIOS}; do
    config="$(scenario_config "${scenario}")" || {
      echo "WARNING: Unknown scenario: ${scenario}, skipping."
      continue
    }

    # First token is the tool selector; remainder is tool-specific params.
    read -r tool rest_config <<< "${config}"

    if [[ "${tool}" == "h2load" ]]; then
      if [[ "${HAS_H2LOAD}" == "0" ]]; then
        echo "    SKIPPED — h2load not installed (brew install nghttp2)"
        continue
      fi
      # jdk-httpserver is HTTP/1.1-only; h2-* scenarios are not supported.
      if [[ "${server}" == "jdk-httpserver" ]]; then
        echo "  [h2load] SKIPPED — jdk-httpserver does not support HTTP/2"
        continue
      fi
      read -r threads connections streams endpoint <<< "${rest_config}"
      for trial in $(seq 1 "${TRIALS}"); do
        run_h2load_benchmark "${server}" "${scenario}" "${threads}" "${connections}" "${streams}" "${endpoint}" "${trial}"
      done
    else
      read -r threads connections endpoint <<< "${rest_config}"
      for trial in $(seq 1 "${TRIALS}"); do
        run_wrk_benchmark "${server}" "${scenario}" "${threads}" "${connections}" "${endpoint}" "${trial}"
      done
    fi
  done

  echo ""
  echo "--- Stopping ${server} ---"
  stop_server
  echo ""
done

# --- Write results file ---

# The results go in on standard input. Linux caps one argument at 128 KiB, and a run of several trials is larger.
FULL_RESULT="$(echo "${RESULTS_JSON}" | jq \
  --argjson version 1 \
  --arg timestamp "${TIMESTAMP}" \
  --arg os "${OS}" \
  --arg arch "${ARCH}" \
  --arg osVersion "${OS_VERSION}" \
  --arg machineModel "${MACHINE_MODEL}" \
  --arg cpuModel "${CPU_MODEL}" \
  --argjson cpuCores "${CPU_CORES}" \
  --argjson ramGB "${RAM_GB}" \
  --arg javaVersion "${JAVA_VERSION}" \
  --arg description "Local benchmark" \
  --arg wrkVersion "${WRK_VERSION}" \
  --arg h2loadVersion "${H2LOAD_VERSION}" \
  --argjson libraryVersions "${LIBRARY_VERSIONS}" \
  --arg command "${RUN_COMMAND}" \
  --arg gitCommit "${GIT_COMMIT}" \
  --argjson gitDirty "${GIT_DIRTY}" \
  --argjson cooldown "${COOLDOWN}" \
  --argjson cooldownPause "${COOLDOWN_PAUSE_S}" \
  --arg cooldownLimit "${COOLDOWN_LIMIT_C}" \
  --argjson cooldownServers "${COOLDOWN_JSON}" \
  '{
    version: $version,
    timestamp: $timestamp,
    command: $command,
    system: {
      os: $os,
      arch: $arch,
      osVersion: $osVersion,
      machineModel: $machineModel,
      cpuModel: $cpuModel,
      cpuCores: $cpuCores,
      ramGB: $ramGB,
      javaVersion: $javaVersion,
      description: $description
    },
    tools: {
      wrkVersion: $wrkVersion,
      h2loadVersion: $h2loadVersion,
      libraryVersions: $libraryVersions
    },
    git: { commit: $gitCommit, dirty: $gitDirty },
    cooldown: (if $cooldown == 0 then null
               elif $cooldownLimit == "" then { pauseS: $cooldownPause }
               else { limitC: ($cooldownLimit | tonumber), servers: $cooldownServers } end),
    results: .
  }'
)"

echo "${FULL_RESULT}" > "${RESULT_FILE}"
cp "${RESULT_FILE}" "${OUTPUT_DIR}/latest.json"
echo "=== Results written to ${RESULT_FILE} (copied to ${OUTPUT_DIR}/latest.json) ==="
echo ""

# --- Print summary table ---

echo "=== Summary ==="
echo ""
printf "%-15s %-18s %12s %12s %12s %8s\n" "Server" "Scenario" "RPS" "Avg Lat(us)" "P99(us)" "Errors"
printf "%-15s %-18s %12s %12s %12s %8s\n" "---------------" "------------------" "------------" "------------" "------------" "--------"

echo "${RESULTS_JSON}" | jq -r '.[] | [.server, .scenario, (.metrics.rps | tostring), (.metrics.avg_latency_us | tostring), (.metrics.p99_us // "n/a" | tostring), ((.metrics.errors_connect + .metrics.errors_read + .metrics.errors_write + .metrics.errors_timeout + (.metrics.errors_other // 0)) | tostring)] | @tsv' | \
  while IFS=$'\t' read -r srv scn rps avg p99 errs; do
    printf "%-15s %-18s %12.0f %12.0f %12s %8d\n" "${srv}" "${scn}" "${rps}" "${avg}" "${p99}" "${errs}"
  done

if [[ "${DO_UPDATE}" -eq 1 ]]; then
  echo ""
  "${SCRIPT_DIR}/update-benchmarks.sh" "${RESULT_FILE}"
fi

SUITE_ELAPSED=$(( SECONDS - SUITE_START ))
SUITE_MINS=$(( SUITE_ELAPSED / 60 ))
SUITE_SECS=$(( SUITE_ELAPSED % 60 ))
echo ""
echo "=== Done (${SUITE_MINS}m ${SUITE_SECS}s) ==="
