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

# Resolve script directory
SOURCE="${BASH_SOURCE[0]}"
while [[ -h ${SOURCE} ]]; do
  SCRIPT_DIR="$(cd -P "$(dirname "${SOURCE}")" >/dev/null && pwd)"
  SOURCE="$(readlink "${SOURCE}")"
  [[ ${SOURCE} != /* ]] && SOURCE="${SCRIPT_DIR}/${SOURCE}"
done
SCRIPT_DIR="$(cd -P "$(dirname "${SOURCE}")" >/dev/null && pwd)"

RESULTS_DIR="${SCRIPT_DIR}/results"
README="${SCRIPT_DIR}/../README.md"
BENCHMARKS_DOC="${SCRIPT_DIR}/BENCHMARKS.md"

# The results file to publish: the argument, or the last run's results/latest.json.
SOURCE_FILE="${1:-${RESULTS_DIR}/latest.json}"

if [[ ! -f "${SOURCE_FILE}" ]]; then
  echo "ERROR: ${SOURCE_FILE} not found. Run ./run-benchmarks.sh first or pass a results file."
  exit 1
fi

echo "Using results from: ${SOURCE_FILE}"

# A run with --trials has several results for each server and scenario. Publish the trial with the median requests/sec,
# so that a row's throughput, latency and errors all come from one trial. With an even number of trials that is the
# lower of the two middle ones.
TRIALS="$(jq '[.results | group_by([.server, .scenario, .tool])[] | length] | max // 1' "${SOURCE_FILE}")"
PUBLISHED="$(mktemp)"
trap 'rm -f "${PUBLISHED}"' EXIT
jq '.results |= (group_by([.server, .scenario, .tool]) | map(sort_by(.metrics.rps) | .[((length - 1) / 2) | floor]))' \
  "${SOURCE_FILE}" > "${PUBLISHED}"
LATEST="${PUBLISHED}"

# Extract system info and timestamp
TIMESTAMP="$(jq -r '.timestamp' "${LATEST}")"
SYSTEM_DESC="$(jq -r '[.system.os, .system.arch, (.system.cpuCores | tostring) + " cores", .system.cpuModel] | join(", ")' "${LATEST}")"
RAM_GB="$(jq -r '.system.ramGB' "${LATEST}")"
JAVA_VERSION="$(jq -r '.system.javaVersion' "${LATEST}")"
MACHINE_MODEL="$(jq -r '.system.machineModel // "unknown"' "${LATEST}")"
OS_VERSION="$(jq -r '.system.osVersion // ""' "${LATEST}")"
DATE_FORMATTED="$(echo "${TIMESTAMP}" | cut -d'T' -f1)"
# Commit and cooldown, for the run-condition lines in BENCHMARKS.md. Results files from before these fields leave them out.
RUN_NOTES="$(jq -r '
  (if .git then "_Commit: \(.git.commit)\(if .git.dirty then " (uncommitted changes)" else "" end)._" else empty end),
  (if .cooldown then "_Cooldown: each server started at or below \(.cooldown.limitC) °C ("
    + ([.cooldown.servers[] | "\(.server) \(.startC // "?") °C" + (if .waitedS >= 15 then " after \(.waitedS) s" else "" end)]
       | join(", ")) + ")._" else empty end)
' "${LATEST}")"
if [[ "${TRIALS}" -gt 1 ]]; then
  TRIALS_NOTE="_Each row is the median of ${TRIALS} trials._"
  if [[ -n "${RUN_NOTES}" ]]; then
    RUN_NOTES="${RUN_NOTES}"$'\n'"${TRIALS_NOTE}"
  else
    RUN_NOTES="${TRIALS_NOTE}"
  fi
fi

# The command the run recorded. Results files from before that field get the scenario list of the section instead,
# with the options the file shows were used.
COMMAND="$(jq -r '.command // empty' "${LATEST}")"
FALLBACK_OPTIONS=""
if [[ "${TRIALS}" -gt 1 ]]; then
  FALLBACK_OPTIONS+=" --trials ${TRIALS}"
fi
if jq -e '.cooldown' "${LATEST}" &>/dev/null; then
  FALLBACK_OPTIONS+=" --cooldown"
fi

MACHINE_LINE=""
if [[ "${MACHINE_MODEL}" != "unknown" && -n "${MACHINE_MODEL}" ]]; then
  MACHINE_LINE=" (${MACHINE_MODEL})"
fi
OS_LINE=""
if [[ -n "${OS_VERSION}" && "${OS_VERSION}" != "null" ]]; then
  OS_LINE=$'\n'"_OS: ${OS_VERSION}._"
fi

# Server display name mapping
server_display_name() {
  case "$1" in
    self)            echo "Latte http" ;;
    jdk-httpserver)  echo "JDK HttpServer" ;;
    jetty)           echo "Jetty" ;;
    netty)           echo "Netty" ;;
    tomcat)          echo "Apache Tomcat" ;;
    helidon)         echo "Helidon" ;;
    undertow)        echo "Undertow" ;;
    *)               echo "$1" ;;
  esac
}

# A value as a percentage of a reference, to one decimal place. "?" when there is no reference.
# Args: $1=value, $2=reference
percent_of() {
  # Use bc for the zero check since jq may output "0.00" rather than "0".
  if [[ -n "$2" && "$2" != "null" ]] && [[ "$(echo "$2 > 0" | bc -l 2>/dev/null)" == "1" ]]; then
    echo "$(echo "scale=1; $1 * 100 / $2" | bc) %"
  else
    echo "?"
  fi
}

# ---------------------------------------------------------------------------
# Highlight the reference server without changing the throughput ranking.
highlight_latte() {
  awk -F'|' 'BEGIN { OFS = "|" }
    $3 ~ /^ *Latte http *$/ {
      for (i = 2; i < NF; i++) {
        gsub(/^ +| +$/, "", $i)
        $i = " **" $i "** "
      }
    }
    { print }'
}

# HTTP/1.1 helpers
# ---------------------------------------------------------------------------

# Generate an HTTP/1.1 wrk results table for a given scenario. Rows are ranked by requests/sec, best first.
# Args: $1=scenario, $2=tool_filter, $3=self_rps
generate_h1_table() {
  local scenario="$1"
  local tool="$2"
  local self_rps="$3"

  echo "| # | Server         | Requests/sec | Failures/sec | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |"
  echo "|--:|----------------|-------------:|-------------:|-----------------:|-----------------:|----------:|--------------:|"

  # Include duration_us as a per-row field so the failures/sec calc uses this trial's duration,
  # not a multi-trial concatenation (the prior nested jq returned N values for matrix runs).
  jq -r --arg scenario "${scenario}" --arg tool "${tool}" \
    '[.results[] | select(.scenario == $scenario and .tool == $tool)] | sort_by(-.metrics.rps) | .[0].metrics.rps as $leader | to_entries[] | .key as $i | .value | [($i + 1 | tostring), ($leader | tostring), .server, (.metrics.rps | tostring), ((.metrics.errors_connect + .metrics.errors_read + .metrics.errors_write + .metrics.errors_timeout) | tostring), (.metrics.avg_latency_us | tostring), (.metrics.p99_us | tostring), (.metrics.duration_us | tostring)] | @tsv' \
    "${LATEST}" | while IFS=$'\t' read -r rank leader_rps server rps errors avg_lat p99_lat duration_us; do

    display_name="$(server_display_name "${server}")"

    # Convert microseconds to milliseconds
    avg_lat_ms="$(printf "%.2f" "$(echo "scale=4; ${avg_lat} / 1000" | bc)")"
    p99_lat_ms="$(printf "%.2f" "$(echo "scale=4; ${p99_lat} / 1000" | bc)")"

    # Calculate failures per second from this trial's errors / duration
    if [[ -n "${duration_us}" && "${duration_us}" != "0" && "${duration_us}" != "null" ]]; then
      fps="$(echo "scale=1; ${errors} * 1000000 / ${duration_us}" | bc)"
    else
      fps="0"
    fi

    rps_formatted="$(printf "%'.0f" "${rps}")"
    printf "| %1s | %-14s | %12s | %12s | %16s | %16s | %9s | %13s |\n" \
      "${rank}" "${display_name}" "${rps_formatted}" "${fps}" "${avg_lat_ms}" "${p99_lat_ms}" \
      "$(percent_of "${rps}" "${leader_rps}")" "$(percent_of "${rps}" "${self_rps}")"
  done | highlight_latte
}

# ---------------------------------------------------------------------------
# HTTP/2 helpers
# ---------------------------------------------------------------------------

# Generate an HTTP/2 h2load results table for a given scenario. Rows are ranked by requests/sec, best first.
# Args: $1=scenario, $2=self_rps
generate_h2_table() {
  local scenario="$1"
  local self_rps="$2"

  echo "| # | Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |"
  echo "|--:|---------------|-------------:|-------:|-----------------:|-----------------:|----------:|--------------:|"

  jq -r --arg scenario "${scenario}" \
    '[.results[] | select(.scenario == $scenario and .tool == "h2load")] | sort_by(-.metrics.rps) | .[0].metrics.rps as $leader | to_entries[] | .key as $i | .value | [($i + 1 | tostring), ($leader | tostring), .server, (.metrics.rps | tostring), (.metrics.errors_other | tostring), (.metrics.avg_latency_us | tostring), (.metrics.p99_us | tostring)] | @tsv' \
    "${LATEST}" | while IFS=$'\t' read -r rank leader_rps server rps errors avg_lat p99_lat; do

    display_name="$(server_display_name "${server}")"

    # Convert microseconds to milliseconds. h2load before 1.69.0 reports no p99, which the results file holds as null.
    avg_lat_ms="$(printf "%.2f" "$(echo "scale=4; ${avg_lat} / 1000" | bc)")"
    if [[ "${p99_lat}" == "null" ]]; then
      p99_lat_ms="n/a"
    else
      p99_lat_ms="$(printf "%.2f" "$(echo "scale=4; ${p99_lat} / 1000" | bc)")"
    fi

    rps_formatted="$(printf "%'.0f" "${rps}")"
    printf "| %1s | %-13s | %12s | %6s | %16s | %16s | %9s | %13s |\n" \
      "${rank}" "${display_name}" "${rps_formatted}" "${errors}" "${avg_lat_ms}" "${p99_lat_ms}" \
      "$(percent_of "${rps}" "${leader_rps}")" "$(percent_of "${rps}" "${self_rps}")"
  done | highlight_latte
}

# ---------------------------------------------------------------------------
# Inject a block of content between two HTML comment markers in README.md.
# The markers themselves are preserved; only the content between them is replaced.
# Args: $1=start_marker, $2=end_marker, $3=content_file
# ---------------------------------------------------------------------------
inject_section() {
  local start_marker="$1"
  local end_marker="$2"
  local content_file="$3"
  local target_file="${4:-${README}}"

  python3 - "${target_file}" "${start_marker}" "${end_marker}" "${content_file}" << 'PYEOF'
import sys, re

target_path, start_marker, end_marker, content_path = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]

with open(target_path, 'r') as f:
    text = f.read()

with open(content_path, 'r') as f:
    new_content = f.read().rstrip('\n')

# Escape markers for use as literal strings in regex
sm = re.escape(start_marker)
em = re.escape(end_marker)

pattern = rf'({sm})\n.*?({em})'
replacement = rf'\1\n{new_content}\n\2'

new_text, n = re.subn(pattern, replacement, text, count=1, flags=re.DOTALL)
if n == 0:
    print(f"ERROR: Could not find markers '{start_marker}' ... '{end_marker}' in {target_path}", file=sys.stderr)
    sys.exit(1)

with open(target_path, 'w') as f:
    f.write(new_text)
PYEOF
}

# ---------------------------------------------------------------------------
# Build HTTP/1.1 section content
# ---------------------------------------------------------------------------

# Pick primary h1.1 scenario — prefer hello, fall back to baseline
H1_SCENARIO="hello"
if ! jq -e '.results[] | select(.scenario == "hello" and .tool == "wrk")' "${LATEST}" &>/dev/null; then
  H1_SCENARIO="baseline"
fi

HAS_H1_DATA=false
if jq -e --arg s "${H1_SCENARIO}" '.results[] | select(.scenario == $s and .tool == "wrk")' "${LATEST}" &>/dev/null; then
  HAS_H1_DATA=true
fi

HAS_HIGH_CONCURRENCY=false
if jq -e '.results[] | select(.scenario == "high-concurrency" and .tool == "wrk")' "${LATEST}" &>/dev/null; then
  HAS_HIGH_CONCURRENCY=true
fi

H1_FILE="$(mktemp)"
trap 'rm -f "${PUBLISHED}" "${H1_FILE}"' EXIT

if [[ "${HAS_H1_DATA}" == "true" ]]; then
  SELF_RPS="$(jq -r --arg s "${H1_SCENARIO}" '.results[] | select(.server == "self" and .scenario == $s and .tool == "wrk") | .metrics.rps' "${LATEST}" 2>/dev/null | head -1 || echo "0")"
  [[ -z "${SELF_RPS}" || "${SELF_RPS}" == "null" ]] && SELF_RPS="0"

  {
    echo "### HTTP/1.1 (wrk)"
    echo ""
    echo "#### Hello scenario (low concurrency, baseline)"
    echo ""
    generate_h1_table "${H1_SCENARIO}" "wrk" "${SELF_RPS}"

    if [[ "${HAS_HIGH_CONCURRENCY}" == "true" ]]; then
      HC_SELF_RPS="$(jq -r '.results[] | select(.server == "self" and .scenario == "high-concurrency" and .tool == "wrk") | .metrics.rps' "${LATEST}" 2>/dev/null | head -1 || echo "0")"
      [[ -z "${HC_SELF_RPS}" || "${HC_SELF_RPS}" == "null" ]] && HC_SELF_RPS="0"

      echo ""
      echo "#### Under stress (1,000 concurrent connections)"
      echo ""
      generate_h1_table "high-concurrency" "wrk" "${HC_SELF_RPS}"
      echo ""
      echo "_JDK HttpServer (\`com.sun.net.httpserver\`) is included as a baseline since it ships with the JDK and requires no dependencies. However, as the stress test shows, it is not suitable for production workloads — it suffers significant failures under high concurrency._"
    fi

    echo ""
    printf "_Benchmark performed %s on %s, %sGB RAM%s._%s\n" \
      "${DATE_FORMATTED}" "${SYSTEM_DESC}" "${RAM_GB}" "${MACHINE_LINE}" "${OS_LINE}"
    echo "_Java: ${JAVA_VERSION}._"
    if [[ -n "${LATTE_VERSION:-}" ]]; then
      echo "_Latte http: ${LATTE_VERSION}._"
    fi
    if [[ -n "${RUN_NOTES}" ]]; then
      echo "${RUN_NOTES}"
    fi
    echo ""
    echo "To reproduce:"
    echo '```bash'
    echo "cd benchmarks"
    if [[ -n "${COMMAND}" ]]; then
      echo "${COMMAND}"
    elif [[ "${HAS_HIGH_CONCURRENCY}" == "true" ]]; then
      echo "./run-benchmarks.sh --scenarios ${H1_SCENARIO},high-concurrency${FALLBACK_OPTIONS}"
    else
      echo "./run-benchmarks.sh --scenarios ${H1_SCENARIO}${FALLBACK_OPTIONS}"
    fi
    echo "./update-benchmarks.sh"
    echo '```'
  } > "${H1_FILE}"

  inject_section "<!-- H1-BENCHMARK-START -->" "<!-- H1-BENCHMARK-END -->" "${H1_FILE}" "${BENCHMARKS_DOC}"
  echo "benchmarks/BENCHMARKS.md HTTP/1.1 section updated."
else
  echo "No HTTP/1.1 wrk results found — skipping H1 section update."
fi

# ---------------------------------------------------------------------------
# Build HTTP/2 section content
# ---------------------------------------------------------------------------

# Scenario list — each entry: "scenario_name|heading|paragraph". Adding a new h2 scenario is a
# one-line edit. Order here determines render order in the README.
H2_SCENARIOS=(
  "h2-hello|h2-hello (1 connection × 100 streams)|Baseline h2 throughput — single connection, many concurrent streams."
  "h2-high-stream-concurrency|h2-high-stream-concurrency (10 conns × 100 streams)|Backend / proxy shape: many streams per connection. Netty's home field (event-loop demuxes inline)."
  "h2-high-connection-concurrency|h2-high-connection-concurrency (500 conns × 2 streams)|Browser / CDN shape: same 1000 in-flight, but many sockets with few streams each."
  "h2-compute|h2-compute (CPU-bound, chained SHA-256)|Handler does ~500us–1ms of real CPU work per request. Protocol overhead becomes <20% of cost; all servers should converge near the CPU-bound ceiling."
  "h2-io|h2-io (blocking-IO, Thread.sleep 10ms)|Simulates a downstream call. Worker-pool servers (Tomcat, Jetty) hit their default pool size as a hard ceiling; virtual-thread / event-loop servers don't."
  "h2-stream|h2-stream (128KB response, per-chunk flush)|Handler writes 16 × 8KB chunks with explicit flush() between. Tests honor-flush wire path — Latte/Jetty emit per-chunk DATA frames; Tomcat coalesces; Netty sends FullHttpResponse (no chunking)."
  "h2-large-response|h2-large-response (128KB response, one-shot)|Handler writes the body once; server chooses framing. Counterpart to h2-stream — the gap quantifies the cost of honoring per-chunk flush."
  "h2-tls-hello|h2-tls-hello (TLS+ALPN, 1 connection × 100 streams)|Same shape as h2-hello but over TLS+ALPN."
  "h2-tls-high-stream-concurrency|h2-tls-high-stream-concurrency (TLS+ALPN, 10 conns × 100 streams)|Same shape as h2-high-stream-concurrency but over TLS+ALPN."
)

ANY_H2=false
for entry in "${H2_SCENARIOS[@]}"; do
  scenario="${entry%%|*}"
  if jq -e --arg s "${scenario}" '.results[] | select(.scenario == $s and .tool == "h2load")' "${LATEST}" &>/dev/null; then
    ANY_H2=true
    break
  fi
done

HAS_TLS=false
for tls_scenario in "h2-tls-hello" "h2-tls-high-stream-concurrency"; do
  if jq -e --arg s "${tls_scenario}" '.results[] | select(.scenario == $s and .tool == "h2load")' "${LATEST}" &>/dev/null; then
    HAS_TLS=true
    break
  fi
done

H2_FILE="$(mktemp)"
trap 'rm -f "${PUBLISHED}" "${H1_FILE}" "${H2_FILE}"' EXIT

if [[ "${ANY_H2}" == "true" ]]; then
  {
    echo "### HTTP/2 (h2load)"
    echo ""

    for entry in "${H2_SCENARIOS[@]}"; do
      IFS='|' read -r scenario heading paragraph <<< "${entry}"
      if jq -e --arg s "${scenario}" '.results[] | select(.scenario == $s and .tool == "h2load")' "${LATEST}" &>/dev/null; then
        self_rps="$(jq -r --arg s "${scenario}" '.results[] | select(.server == "self" and .scenario == $s and .tool == "h2load") | .metrics.rps' "${LATEST}" 2>/dev/null | head -1 || echo "0")"
        [[ -z "${self_rps}" || "${self_rps}" == "null" ]] && self_rps="0"

        echo "#### ${heading}"
        echo ""
        echo "${paragraph}"
        echo ""
        generate_h2_table "${scenario}" "${self_rps}"
        echo ""
      fi
    done

    if [[ "${HAS_TLS}" == "true" ]]; then
      echo "_TLS scenarios use a self-signed certificate at \`benchmarks/certs/server.crt\` (benchmark fixture only). All four servers terminate TLS and use ALPN to negotiate h2._"
      echo ""
    fi

    echo "_JDK HttpServer does not support HTTP/2 and is excluded from h2 results._"
    echo ""
    printf "_Benchmark performed %s on %s, %sGB RAM%s._%s\n" \
      "${DATE_FORMATTED}" "${SYSTEM_DESC}" "${RAM_GB}" "${MACHINE_LINE}" "${OS_LINE}"
    echo "_Java: ${JAVA_VERSION}._"
    if [[ -n "${LATTE_VERSION:-}" ]]; then
      echo "_Latte http: ${LATTE_VERSION}._"
    fi
    if [[ -n "${RUN_NOTES}" ]]; then
      echo "${RUN_NOTES}"
    fi
    echo ""
    echo "To reproduce (requires \`brew install nghttp2\`):"
    echo '```bash'
    echo "cd benchmarks"
    if [[ -n "${COMMAND}" ]]; then
      echo "${COMMAND}"
    else
      echo "./run-benchmarks.sh --scenarios h2-hello,h2-high-stream-concurrency,h2-high-connection-concurrency,h2-compute,h2-io,h2-stream,h2-large-response,h2-tls-hello,h2-tls-high-stream-concurrency${FALLBACK_OPTIONS}"
    fi
    echo "./update-benchmarks.sh"
    echo '```'
  } > "${H2_FILE}"

  inject_section "<!-- H2-BENCHMARK-START -->" "<!-- H2-BENCHMARK-END -->" "${H2_FILE}" "${BENCHMARKS_DOC}"
  echo "benchmarks/BENCHMARKS.md HTTP/2 section updated."
else
  echo "No HTTP/2 h2load results found — skipping H2 section update (placeholder table preserved)."
fi

# ---------------------------------------------------------------------------
# Build the README:PERFORMANCE summary for top-level README.md (brief: h2-io headline + link)
# ---------------------------------------------------------------------------

SUMMARY_FILE="$(mktemp)"
trap 'rm -f "${PUBLISHED}" "${H1_FILE}" "${H2_FILE}" "${SUMMARY_FILE}"' EXIT

if jq -e '.results[] | select(.scenario == "h2-io" and .tool == "h2load")' "${LATEST}" &>/dev/null; then
  IO_SELF_RPS="$(jq -r '.results[] | select(.server == "self" and .scenario == "h2-io" and .tool == "h2load") | .metrics.rps' "${LATEST}" 2>/dev/null | head -1)"
  [[ -z "${IO_SELF_RPS}" || "${IO_SELF_RPS}" == "null" ]] && IO_SELF_RPS="0"

  HAS_H2_HELLO=false
  H2_HELLO_SELF_RPS="0"
  if jq -e '.results[] | select(.scenario == "h2-hello" and .tool == "h2load")' "${LATEST}" &>/dev/null; then
    HAS_H2_HELLO=true
    H2_HELLO_SELF_RPS="$(jq -r '.results[] | select(.server == "self" and .scenario == "h2-hello" and .tool == "h2load") | .metrics.rps' "${LATEST}" 2>/dev/null | head -1 || echo "0")"
    [[ -z "${H2_HELLO_SELF_RPS}" || "${H2_HELLO_SELF_RPS}" == "null" ]] && H2_HELLO_SELF_RPS="0"
  fi

  HAS_HELLO=false
  HELLO_SELF_RPS="0"
  if jq -e '.results[] | select(.scenario == "hello" and .tool == "wrk")' "${LATEST}" &>/dev/null; then
    HAS_HELLO=true
    HELLO_SELF_RPS="$(jq -r '.results[] | select(.server == "self" and .scenario == "hello" and .tool == "wrk") | .metrics.rps' "${LATEST}" 2>/dev/null | head -1 || echo "0")"
    [[ -z "${HELLO_SELF_RPS}" || "${HELLO_SELF_RPS}" == "null" ]] && HELLO_SELF_RPS="0"
  fi

  {
    echo "On HTTP/2, Latte HTTP and Netty are the two fastest servers in every scenario. Latte leads on single-connection throughput, with and without TLS, and on CPU-bound handlers, streaming and large responses. Netty leads when many streams or connections are multiplexed. In the **blocking-IO scenario**, which simulates a handler waiting on a database, cache, or downstream HTTP call — the most common shape for real web apps — the two are close, and both are several times faster than the worker-pool servers (Tomcat, Jetty, Undertow), which are bottlenecked by their default thread-pool size. On HTTP/1.1 the servers are closer together: Latte leads under high concurrency and mixed load and trails on simple requests."
    echo ""

    if [[ "${HAS_H2_HELLO}" == "true" ]]; then
      echo "**HTTP/2 scenario: \`h2-hello\`** (baseline h2 throughput — 1 connection × 100 concurrent streams)"
      echo ""
      generate_h2_table "h2-hello" "${H2_HELLO_SELF_RPS}"
      echo ""
    fi

    echo "**Headline scenario: \`h2-io\`** (handler does \`Thread.sleep(10ms)\` per request, 10 conns × 100 streams = 1000 in-flight)"
    echo ""
    generate_h2_table "h2-io" "${IO_SELF_RPS}"
    echo ""

    if [[ "${HAS_HELLO}" == "true" ]]; then
      echo "**HTTP/1.1 scenario: \`hello\`** (\`wrk\`, \`GET /hello\`, 12 threads × 100 connections, plain HTTP)"
      echo ""
      generate_h1_table "hello" "wrk" "${HELLO_SELF_RPS}"
      echo ""
    fi

    echo "**See [benchmarks/BENCHMARKS.md](benchmarks/BENCHMARKS.md)** for every scenario across all six servers — including HTTP/1, CPU-bound, multiplexed stream concurrency, browser-shape connection concurrency, large-response throughput, and per-scenario rationale on what each scenario was designed to expose."
    echo ""
    printf "_Benchmark performed %s on %s, %sGB RAM%s._%s\n" \
      "${DATE_FORMATTED}" "${SYSTEM_DESC}" "${RAM_GB}" "${MACHINE_LINE}" "${OS_LINE}"
    echo "_Java: ${JAVA_VERSION}._"
    if [[ -n "${LATTE_VERSION:-}" ]]; then
      echo "_Latte http: ${LATTE_VERSION}._"
    fi
  } > "${SUMMARY_FILE}"

  inject_section "<!-- README:PERFORMANCE:START -->" "<!-- README:PERFORMANCE:END -->" "${SUMMARY_FILE}" "${README}"
  echo "README.md performance summary updated."
else
  echo "No h2-io result found — skipping the README performance summary."
fi

if [[ "${HAS_H1_DATA}" == false && "${ANY_H2}" == false ]]; then
  echo "No reportable scenarios found." >&2
  exit 1
fi

# Keep the original run, including every trial, so the published tables can be regenerated.
mkdir -p "${SCRIPT_DIR}/results"
if [[ ! "${SOURCE_FILE}" -ef "${SCRIPT_DIR}/results/latest.json" ]]; then
  cp "${SOURCE_FILE}" "${SCRIPT_DIR}/results/latest.json"
fi
echo "Stage the report and its source from the repository root"
echo "git add README.md benchmarks/BENCHMARKS.md benchmarks/results/latest.json"
