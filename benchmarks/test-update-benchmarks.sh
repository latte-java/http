#!/usr/bin/env bash

#
# Copyright (c) 2026 The Latte Project
# SPDX-License-Identifier: MIT
#

# Use case: Publishing a labelled run keeps Latte in plain text and saves the source alongside the reports.
set -euo pipefail
cd "$(dirname "$0")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir "$work/benchmarks"
cp update-benchmarks.sh run-conditions.jq BENCHMARKS.md "$work/benchmarks/"
cp ../README.md "$work/"
cd "$work/benchmarks"
mkdir results
echo "{}" > results/latest.json
cat > run.json <<'JSON'
{
  "timestamp":"2026-12-23T00:00:00Z",
  "system":{"os":"Linux","arch":"aarch64","osVersion":"Ubuntu","machineModel":"c6g.metal","cpuModel":"Neoverse-N1","cpuCores":64,"ramGB":125,"javaVersion":"openjdk 25"},
  "results":[
    {"scenario":"hello","tool":"wrk","server":"self","metrics":{"rps":80,"avg_latency_us":100,"p99_us":300,"duration_us":1000000,"errors_connect":0,"errors_read":0,"errors_write":0,"errors_timeout":0}},
    {"scenario":"hello","tool":"wrk","server":"jetty","metrics":{"rps":100,"avg_latency_us":100,"p99_us":300,"duration_us":1000000,"errors_connect":0,"errors_read":0,"errors_write":0,"errors_timeout":0}},
    {"scenario":"h2-io","tool":"h2load","server":"self","metrics":{"rps":40,"avg_latency_us":100,"p99_us":300,"errors_other":0}},
    {"scenario":"h2-io","tool":"h2load","server":"self","metrics":{"rps":50,"avg_latency_us":100,"p99_us":300,"errors_other":0}}
  ]
}
JSON
./update-benchmarks.sh run.json
for report in BENCHMARKS.md ../README.md; do
  grep -E '^\| 2 \| Latte http +\| +80 \| .*80.0 % \| +100.0 % \|' "$report"
  grep -E '^\| 1 \| Latte http +\| +40 \|' "$report"
  grep -F '| 1 | Jetty' "$report"
done
cmp run.json results/latest.json
./update-benchmarks.sh
cmp run.json results/latest.json

# Old results must distinguish a suggested command from a recorded invocation.
grep -Fx '| Setting | Value |' BENCHMARKS.md
grep -Fx 'The original command was not recorded. This example uses the available run settings.' BENCHMARKS.md
if grep -E '^\| .*\*\*(latte|Latte http|latte-jwt)\*\*' BENCHMARKS.md ../README.md; then exit 1; fi

# The machine, versions and cooldown read the same in the report and the root README.
for report in BENCHMARKS.md ../README.md; do
  grep -F 'c6g.metal, Neoverse-N1, 64 cores, 125 GB RAM' "$report"
  grep -F 'This run had no cooldown' "$report"
done
grep -Fx '| Cooldown | off |' BENCHMARKS.md
grep -Fx '_Cooldown: off._' ../README.md
jq '.cooldown = {pauseS: 60}' run.json > paused.json
./update-benchmarks.sh paused.json
grep -Fx '| Cooldown | 60 s pause before each server |' BENCHMARKS.md
jq '.cooldown = {limitC: 57.6, servers: [{server: "first", startC: 57.2, waitedS: 33}]}' run.json > cooled.json
./update-benchmarks.sh cooled.json
grep -Fx '| Cooldown | waited for 57.6 °C or below before each server (started at: first 57.2 °C after 33 s) |' BENCHMARKS.md
if grep -F 'This run had no cooldown' BENCHMARKS.md ../README.md; then exit 1; fi

# Preserve the exact command, including a shell-escaped argument.
command='./run-benchmarks.sh --label test\ run'
jq --arg cmd "$command" '.command = $cmd' run.json > recorded.json
mv recorded.json run.json
./update-benchmarks.sh run.json
grep -Fx "$command" BENCHMARKS.md
grep -Fx "$command" ../README.md
if grep -F 'original command was not recorded' BENCHMARKS.md; then exit 1; fi
