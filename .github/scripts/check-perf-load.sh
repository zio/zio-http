#!/usr/bin/env bash
# Threshold gate for the env-gated H2 load cells and the mixed soak.
# Usage: check-perf-load.sh [flow-log window-log soak-log] (use - to skip a log)
set -euo pipefail

usage="usage: check-perf-load.sh [flow-log window-log soak-log] (use - to skip a log)"
flow_log="${1:--}"
window_log="${2:--}"
soak_log="${3:--}"
checked=0

fail() {
  echo "$*" >&2
  exit 1
}

if [[ "$flow_log" != "-" ]]; then
  checked=$((checked + 1))
  [[ -s "$flow_log" ]] || fail "missing flow-control log: $flow_log"

  cumulative="$(grep -F '[H2FlowControlConformanceSpec] cumulative ' "$flow_log" | tail -n 1 || true)"
  [[ -n "$cumulative" ]] || fail "2 GiB cumulative cell did not run (missing log line)"
  [[ "$cumulative" == *"failures=List()"* ]] || fail "2 GiB cumulative cell reported failures: $cumulative"

  bytes="$(sed -n 's/.* bytes=\([0-9][0-9]*\).*/\1/p' <<< "$cumulative" | head -n 1)"
  wu_wire="$(sed -n 's/.* wuWireBytes=\([0-9][0-9]*\).*/\1/p' <<< "$cumulative" | head -n 1)"
  [[ -n "$bytes" && -n "$wu_wire" ]] || fail "could not parse bytes/wuWireBytes from: $cumulative"
  awk -v bytes="$bytes" -v wire="$wu_wire" 'BEGIN {
    limit = bytes / 1000.0
    pct = (bytes > 0) ? (100.0 * wire / bytes) : 0.0
    printf "flow-control 2 GiB: bytes=%d wuWireBytes=%d (%.4f%% of body, limit 0.1000%%, worst case %.0f bytes)\n", bytes, wire, pct, limit
    if (bytes <= 0 || wire < 0 || wire > limit) {
      print "load threshold failed: WU wire bytes exceed 0.1% of body bytes" > "/dev/stderr"
      exit 1
    }
  }'

  concurrent="$(grep -F '[H2FlowControlConformanceSpec] concurrent ' "$flow_log" | tail -n 1 || true)"
  [[ -n "$concurrent" ]] || fail "four-stream concurrent cell did not run (missing log line)"
  [[ "$concurrent" == *"resets=List()"* ]] || fail "concurrent cell observed resets: $concurrent"
  [[ "$concurrent" == *"goAway=None"* ]] || fail "concurrent cell observed GOAWAY: $concurrent"
  [[ "$(grep -o 'Some(200)' <<< "$concurrent" | wc -l | tr -d ' ')" == "4" ]] ||
    fail "concurrent cell expected four 200 responses: $concurrent"
  echo "flow-control cells: zero resets/GOAWAY, all four concurrent streams 200"
fi

if [[ "$window_log" != "-" ]]; then
  checked=$((checked + 1))
  [[ -s "$window_log" ]] || fail "missing window-update load log: $window_log"

  single="$(grep -F '[H2WindowUpdateLoadSpec] single ' "$window_log" | tail -n 1 || true)"
  [[ -n "$single" ]] || fail "single-stream load cell did not run (missing log line)"

  concurrent="$(grep -F '[H2WindowUpdateLoadSpec] concurrent ' "$window_log" | tail -n 1 || true)"
  [[ -n "$concurrent" ]] || fail "eight-stream concurrent load cell did not run (missing log line)"
  # The spec asserts completed/200, zero resets and zero GOAWAY for both cells;
  # its printed line only carries frame/byte counters, so the step's exit code
  # carries the zero-error assertion and this re-check proves the cells ran.
  echo "window-update load cells: single + eight concurrent ran (zero resets/GOAWAY enforced by spec assertions)"
fi

if [[ "$soak_log" != "-" ]]; then
  checked=$((checked + 1))
  [[ -s "$soak_log" ]] || fail "missing mixed soak log: $soak_log"

  final="$(grep -F '[H2SoakMixedSpec] FINAL ' "$soak_log" | tail -n 1 || true)"
  [[ -n "$final" ]] || fail "mixed soak did not reach FINAL (missing log line)"
  [[ "$final" == *"h1Errors=0"* ]] || fail "mixed soak observed H1 errors: $final"
  [[ "$final" == *"unexpected=List()"* ]] || fail "mixed soak observed unexpected upload errors/resets/GOAWAY: $final"
  echo "mixed soak: h1Errors=0, unexpected=List()"
  echo "$final"
fi

[[ "$checked" -gt 0 ]] || fail "$usage"
echo "Load thresholds passed"
