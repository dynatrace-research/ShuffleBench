#!/usr/bin/env bash
# finish-queue.sh — wait for a queue of Theodolite executions, fetch the results,
# then scale the SUT nodegroup down. For unattended evenings: start it detached
# right after applying the queue.
#
#   finish-queue.sh [--interval <s>] [--scale-sut <n>|--no-scale] [--dest <dir>] <execution>...
#
# 1. Polls `kubectl get executions` every --interval seconds (default 300) until
#    every named execution is Finished or Failure. kubectl errors are logged and
#    retried, never treated as "done".
# 2. Runs fetch-queue-results.sh (verdicts, histograms, Prometheus dumps). It never
#    overwrites an existing result folder and deletes nothing on the cluster.
# 3. Checks that each named execution now has a result folder with its CSVs and
#    latency_histogram_buckets.csv, and logs OK/MISSING per execution.
# 4. Scales the `sut` nodegroup to --scale-sut (default 0) with scale-cluster.sh,
#    whatever step 3 found: the operator and Prometheus run on the infra nodes, so a
#    failed fetch can be repeated later without the SUT nodes.
#
# Nothing is deleted: operator results and Execution objects stay for a manual check
# (fetch-queue-results.sh prints the cleanup commands).
#
# Example (detached; the machine must stay on and awake):
#   setsid nohup kubernetes/scripts/unattended/finish-queue.sh name1 name2 \
#     > kubernetes/scripts/unattended/logs/finish-queue-$(date +%Y%m%d-%H%M).log 2>&1 < /dev/null &
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPTS="$(cd "$HERE/.." && pwd)"
EXPERIMENTS="$(cd "$SCRIPTS/../../evaluation/latency-cost/analysis" && pwd)"  # analysis scripts
NS="${NS:-default}"

INTERVAL=300
SCALE_SUT=0
DEST="$EXPERIMENTS/../data/raw/stateful/500k"
NAMES=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --interval) INTERVAL="$2"; shift 2 ;;
    --scale-sut) SCALE_SUT="$2"; shift 2 ;;
    --no-scale) SCALE_SUT=""; shift ;;
    --dest) DEST="$2"; shift 2 ;;
    -h|--help) sed -n '2,26p' "$0"; exit 0 ;;
    -*) echo "unknown option: $1" >&2; exit 2 ;;
    *) NAMES+=("$1"); shift ;;
  esac
done
[[ ${#NAMES[@]} -gt 0 ]] || { echo "name at least one execution" >&2; exit 2; }

log() { echo "[$(date '+%F %T %Z')] $*"; }

log "Waiting for ${#NAMES[@]} executions (poll every ${INTERVAL}s): ${NAMES[*]}"
fails=0
while true; do
  if ! states=$(kubectl -n "$NS" get executions \
        -o jsonpath='{range .items[*]}{.metadata.name}={.status.executionState}{"\n"}{end}' 2>&1); then
    fails=$((fails + 1))
    log "WARN: kubectl failed ($fails in a row): $(echo "$states" | head -1)"
    sleep "$INTERVAL"; continue
  fi
  fails=0
  pending=()
  for n in "${NAMES[@]}"; do
    s=$(echo "$states" | awk -F= -v n="$n" '$1 == n {print $2}')
    case "$s" in
      Finished|Failure) ;;
      "") if echo "$states" | grep -q "^$n="; then pending+=("$n(no state)");
          else log "WARN: $n not found on the cluster; not waiting for it"; fi ;;
      *) pending+=("$n($s)") ;;
    esac
  done
  [[ ${#pending[@]} -eq 0 ]] && break
  log "Still waiting: ${pending[*]}"
  sleep "$INTERVAL"
done
log "All named executions are done:"
echo "$states" | grep -F -f <(printf '%s=\n' "${NAMES[@]}") | sed 's/^/    /'

log "Fetching results into $DEST"
"$HERE/fetch-queue-results.sh" --dest "$DEST"
rc=$?
log "fetch-queue-results.sh exit code: $rc"

log "Result check:"
all_ok=1
for n in "${NAMES[@]}"; do
  d="$DEST/$n"
  ncsv=$(ls "$d"/*.csv 2>/dev/null | wc -l)
  if [[ -d "$d" && $ncsv -gt 50 && -f "$d/latency_histogram_buckets.csv" ]]; then
    log "  OK      $n ($ncsv CSV files, histogram present)"
  else
    all_ok=0
    log "  MISSING $n (dir: $([[ -d $d ]] && echo yes || echo no), CSV files: $ncsv, histogram: $([[ -f $d/latency_histogram_buckets.csv ]] && echo yes || echo no))"
  fi
done
[[ $all_ok -eq 1 ]] && log "All results present." \
  || log "Some results are missing. The operator still holds them: rerun fetch-queue-results.sh by hand."

if [[ -n "$SCALE_SUT" ]]; then
  log "Scaling nodegroup sut to $SCALE_SUT"
  "$SCRIPTS/scale-cluster.sh" sut "$SCALE_SUT"
  log "scale-cluster.sh exit code: $?"
else
  log "--no-scale: SUT nodes left as they are"
fi
log "Done."
