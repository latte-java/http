#!/usr/bin/env bash

#
# Copyright (c) 2026 The Latte Project
# SPDX-License-Identifier: MIT
#

set -euo pipefail

usage() {
  cat <<'EOF'
Usage: compare-results.sh <baseline.json> <candidate.json> [--threshold N]

Prints a Markdown table of the candidate against the baseline per (server, scenario): requests/sec and P99
latency, each with its change in percent, averaged over trials. Rows whose requests/sec moved by at least N percent
are flagged: ▲ better, ▼ worse. P99 latency is shown but not flagged; it is too noisy on a laptop to gate on.

  --threshold N   Flag changes of at least N percent (default: 5)

Exits 1 when any flagged row is worse, so the script can gate a change.
EOF
}

THRESHOLD=5
BASELINE=""
CANDIDATE=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --threshold) THRESHOLD="$2"; shift 2 ;;
    -h|--help)   usage; exit 0 ;;
    *)
      if   [[ -z "${BASELINE}" ]];  then BASELINE="$1"; shift
      elif [[ -z "${CANDIDATE}" ]]; then CANDIDATE="$1"; shift
      else echo "Unexpected argument: $1" >&2; usage; exit 2; fi ;;
  esac
done

[[ -f "${BASELINE}" ]]  || { echo "Missing baseline: ${BASELINE}" >&2; usage; exit 2; }
[[ -f "${CANDIDATE}" ]] || { echo "Missing candidate: ${CANDIDATE}" >&2; usage; exit 2; }

describe() {
  jq -r '"\(.timestamp) · commit \(.git.commit // "unknown")\(if .git.dirty == true then " (uncommitted changes)" else "" end) · \(.system.machineModel // "unknown")"' "$1"
}
echo "Baseline:  ${BASELINE} ($(describe "${BASELINE}"))"
echo "Candidate: ${CANDIDATE} ($(describe "${CANDIDATE}"))"
echo ""

# Prints the table, then a last line of "REGRESSED" or "OK".
OUTPUT="$(jq -n -r --slurpfile a "${BASELINE}" --slurpfile b "${CANDIDATE}" --argjson t "${THRESHOLD}" '
  def commas: (round | tostring) as $s | ($s | length) as $n
    | [range(0; $n) | $s[.:. + 1] + (if . < $n - 1 and ($n - . - 1) % 3 == 0 then "," else "" end)] | join("");
  def delta($old; $new): if $old == null or $new == null or $old == 0 then null else ($new - $old) / $old * 100 end;
  def fmt: if . == null then "—" else (if . > 0 then "+" else "" end) + (. * 10 | round / 10 | tostring) + " %" end;
  def ms: if . == null then "—" else (. / 10 | round / 100 | tostring) end;
  # Mean rps and p99 per server/scenario, over however many trials the file has. The p99 is null when a trial has none.
  def means: .results | group_by("\(.server)/\(.scenario)")
    | map({key: "\(.[0].server)/\(.[0].scenario)", value: {server: .[0].server, scenario: .[0].scenario,
        rps: (map(.metrics.rps) | add / length),
        p99: (map(.metrics.p99_us) | if any(. == null) then null else add / length end)}})
    | from_entries;
  ($a[0] | means) as $base
  | [($b[0] | means)[] | . as $r | $base["\(.server)/\(.scenario)"] as $old | select($old != null)
     | delta($old.rps; $r.rps) as $drps
     | (if $drps != null and $drps <= -$t then "▼" elif $drps != null and $drps >= $t then "▲" else "" end) as $flag
     | {row: "| \(.server) | \(.scenario) | \($old.rps | commas) | \($r.rps | commas) | \($drps | fmt) | \($old.p99 | ms) | \($r.p99 | ms) | \(delta($old.p99; $r.p99) | fmt) | \($flag) |",
        worse: ($flag == "▼")}] as $rows
  | "| Server | Scenario | RPS A | RPS B | Δ RPS | P99 ms A | P99 ms B | Δ P99 | Flag |",
    "|:--|:--|--:|--:|--:|--:|--:|--:|:-:|",
    ($rows[] | .row),
    (if any($rows[]; .worse) then "REGRESSED" else "OK" end)
')"

echo "${OUTPUT}" | sed '$d'
echo ""
echo "A is the baseline, B the candidate. Flagged at ±${THRESHOLD} % requests/sec."
[[ "$(echo "${OUTPUT}" | tail -1)" == "OK" ]]
