#!/usr/bin/env bash

#
# Copyright (c) 2026 The Latte Project
# SPDX-License-Identifier: MIT
#

# Use case: Publishing a labelled run highlights Latte and saves the source alongside the reports.
set -euo pipefail
cd "$(dirname "$0")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir "$work/benchmarks"
cp update-benchmarks.sh BENCHMARKS.md "$work/benchmarks/"
cp ../README.md "$work/"
cd "$work/benchmarks"
mkdir results
echo "{}" > results/latest.json
cat > run.json <<'JSON'
{
  "timestamp":"2026-12-23T00:00:00Z",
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
  grep -F '| **2** | **Latte http** | **80** | **0** | **0.10** | **0.30** | **80.0 %** | **100.0 %** |' "$report"
  grep -F '| **1** | **Latte http** | **40** |' "$report"
  grep -F '| 1 | Jetty' "$report"
done
cmp run.json results/latest.json
./update-benchmarks.sh
cmp run.json results/latest.json
