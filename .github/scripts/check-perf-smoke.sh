#!/usr/bin/env bash
# Threshold gate for the scheduled/manual performance smoke job.
# Evidence and justification: docs/reference/h1-load-harness.md ("Performance regression gate").
set -euo pipefail

h1_json="${1:?usage: check-perf-smoke.sh <h1-load.json> <h2-streaming-body.log>}"
h2_log="${2:?usage: check-perf-smoke.sh <h1-load.json> <h2-streaming-body.log>}"

[[ -s "$h1_json" ]] || { echo "missing H1 report: $h1_json" >&2; exit 1; }
[[ -s "$h2_log" ]] || { echo "missing H2 harness log: $h2_log" >&2; exit 1; }

# H1: the harness itself exits non-zero on request errors, but re-assert the
# JSON so a partial or empty report cannot silently pass. Throughput and
# latency stay report-only (shared loopback JVM + runner CPU noise).
jq -e '
  (.results | type == "array" and length > 0) and
  all(.results[]; (.errors == 0) and (.requests > 0) and (.warnings | type == "array"))
' "$h1_json" > /dev/null || {
  echo "H1 threshold failed: expected at least one scenario with errors == 0 and requests > 0" >&2
  jq '.results' "$h1_json" >&2 || true
  exit 1
}
jq -r '.results[] | "H1 \(.scenario): requests=\(.requests) errors=\(.errors) warnings=\(.warnings | length)"' "$h1_json"

# H2: measured 10 MiB upload with -Xmx1g. Evidence
# (docs/plans/h2-streaming-body-evidence.md, one dev machine):
#   /buffered toChunk:    allocated/req 49.65 MB, max peak heap 53.02 MB
#   /stream runForeach:   allocated/req 40.24 MB, max peak heap 41.55 MB
# Ceilings add headroom for CI noise (~1.6x on buffered allocation, ~2.3x on
# streamed max peak heap) while still failing a return to body-sized or
# quadratic materialisation (the previous 640-frame readAll was ~3 GB).
MAX_BUFFERED_ALLOC_MB="${PERF_MAX_BUFFERED_ALLOC_MB:-80}"
MAX_STREAM_MAX_PEAK_MB="${PERF_MAX_STREAM_MAX_PEAK_MB:-96}"

awk -F'|' -v max_buffered="$MAX_BUFFERED_ALLOC_MB" -v max_stream_peak="$MAX_STREAM_MAX_PEAK_MB" '
  function mb(value,    n) {
    n = value
    gsub(/^[[:space:]]+|[[:space:]]+$/, "", n)
    sub(/[[:space:]]*MB$/, "", n)
    return n + 0
  }
  /^\|[[:space:]]*\/buffered[[:space:]]*\|/ {
    buffered_seen = 1
    buffered_alloc = mb($5)
    buffered_peak = mb($7)
  }
  /^\|[[:space:]]*\/stream[[:space:]]*\|/ {
    stream_seen = 1
    stream_alloc = mb($5)
    stream_peak = mb($7)
  }
  END {
    if (!buffered_seen || !stream_seen) {
      print "H2 threshold failed: expected /buffered and /stream rows in the harness table" > "/dev/stderr"
      exit 1
    }
    printf "H2 /buffered: allocated/req=%.2f MB (limit %.2f MB), max peak heap=%.2f MB (report-only)\n", buffered_alloc, max_buffered, buffered_peak
    printf "H2 /stream: allocated/req=%.2f MB (report-only), max peak heap=%.2f MB (limit %.2f MB)\n", stream_alloc, stream_peak, max_stream_peak
    failed = 0
    if (buffered_alloc <= 0 || buffered_alloc > max_buffered) {
      printf "H2 threshold failed: /buffered allocated/req %.2f MB exceeds ceiling %.2f MB\n", buffered_alloc, max_buffered > "/dev/stderr"
      failed = 1
    }
    if (stream_peak <= 0 || stream_peak > max_stream_peak) {
      printf "H2 threshold failed: /stream max peak heap %.2f MB exceeds bound %.2f MB\n", stream_peak, max_stream_peak > "/dev/stderr"
      failed = 1
    }
    if (stream_alloc <= 0) {
      print "H2 threshold failed: /stream allocated/req was not reported" > "/dev/stderr"
      failed = 1
    }
    exit failed
  }
' "$h2_log"

echo "Smoke thresholds passed"
