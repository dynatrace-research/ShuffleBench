#!/usr/bin/env bash
# fetch-queue-results.sh — collect the results of a queue of Theodolite executions
# (applied together; the operator runs them one at a time), or of any executions whose
# results are still in the Theodolite operator.
#
#   fetch-queue-results.sh [--dest <dir>] [--no-dump] [--force]
#
# Steps (read-only on the cluster; nothing is deleted there):
#   1. Shows the executions; stops if one is still running
#      (override with --force).
#   2. Copies the operator's results into <dest>/_incoming-<timestamp>.
#   3. Splits them into one folder per execution (split_executions.py; files renamed
#      to exp0) and moves each folder to <dest>/<execution>. A folder that already
#      exists in <dest> is NOT overwritten; it stays in the _incoming folder.
#   4. Prints the SLO test verdicts (capacity.py) and writes each run's
#      latency_histogram_buckets.csv (capture_latency_histogram.py).
#   5. Dumps the Prometheus node and pod metrics per execution into
#      <dest>/<execution>/results-extra/<execution> (dump-per-series-metrics.sh with
#      LOCAL_RESULTS_DIR). Skip with --no-dump.
#   6. Prints the cleanup commands (not run).
#
# --dest defaults to evaluation/latency-cost/data/raw/stateful/500k.
# Run it before the operator or Prometheus pods restart: both keep data in emptyDirs.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPTS="$(cd "$HERE/.." && pwd)"
EXPERIMENTS="$(cd "$SCRIPTS/../../evaluation/latency-cost/analysis" && pwd)"  # analysis scripts
NS="${NS:-default}"

DEST="$EXPERIMENTS/../data/raw/stateful/500k"
DUMP=1
FORCE=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --dest) DEST="$2"; shift 2 ;;
    --no-dump) DUMP=0; shift ;;
    --force) FORCE=1; shift ;;
    -h|--help) sed -n '2,23p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done
mkdir -p "$DEST"
mkdir -p "$DEST"; DEST="$(cd "$DEST" && pwd)"

say() { echo; echo "### $*"; }

# 1) State of the queue and the executions.
say "Executions"
kubectl -n "$NS" get executions 2>/dev/null || true
busy=$(kubectl -n "$NS" get executions -o jsonpath='{range .items[*]}{.metadata.name}={.status.executionState}{"\n"}{end}' 2>/dev/null \
         | grep -E '=(Running|Pending|Restart)?$' || true)
if [[ -n "$busy" && $FORCE -eq 0 ]]; then
  echo "ERROR: still running: $(echo "$busy" | tr '\n' ' ')" >&2
  echo "       Its results would be incomplete. Wait, or use --force." >&2
  exit 1
fi

# 2) Copy the operator's results.
OP=$(kubectl -n "$NS" get pod -l app=theodolite -o jsonpath='{.items[0].metadata.name}')
if kubectl -n "$NS" exec "$OP" -c results-access -- test -d /results; then RDIR=/results
else RDIR=/deployments/results; fi
IN="$DEST/_incoming-$(date +%Y%m%d-%H%M%S)"
say "Copying $OP:$RDIR -> $IN"
if ! kubectl -n "$NS" cp "$OP:$RDIR" "$IN" -c results-access >/dev/null; then
  # kubectl cp streams many small files and has failed mid-copy with "connection
  # reset by peer" (2026-11-24, ~1200 files). One compressed tar stream works.
  echo "WARN: kubectl cp failed; copying again as one tar stream" >&2
  rm -rf "$IN"; mkdir -p "$IN"
  kubectl -n "$NS" exec "$OP" -c results-access -- tar czf - -C "$RDIR" . | tar xzf - -C "$IN"
fi
ls "$IN" | grep -E -o '^exp[0-9]+-execution-configuration' | sort -V | sed 's/^/  found /'

# 3) Split per execution and move into DEST.
# An execution deleted and re-applied leaves two exp<N> sets with the same name;
# split_executions.py would then collide. Keep the newest (highest N) and move the
# older sets into _superseded/ inside the _incoming folder.
python3 -I - "$IN" <<'PY'
import glob, json, os, re, shutil, sys
base = sys.argv[1]
by_name = {}
for cfg in glob.glob(os.path.join(base, 'exp*-execution-configuration')):
    m = re.fullmatch(r'exp(\d+)-execution-configuration', os.path.basename(cfg))
    if not m:
        continue
    try:
        name = json.load(open(cfg)).get('name', '')
    except ValueError:
        continue
    by_name.setdefault(name, []).append(int(m.group(1)))
for name, ids in by_name.items():
    for old in sorted(ids)[:-1]:
        dest = os.path.join(base, '_superseded', f'exp{old}')
        os.makedirs(dest, exist_ok=True)
        for f in os.listdir(base):
            if re.match(rf'^exp{old}[-_]', f):
                shutil.move(os.path.join(base, f), os.path.join(dest, f))
        print(f"  superseded: exp{old} ({name}); kept exp{max(ids)}")
PY
say "Splitting per execution"
python3 "$SCRIPTS/split_executions.py" "$IN"
left=$(ls "$IN" | grep -E '^exp[0-9]+[-_]' || true)
if [[ -n "$left" ]]; then
  echo "WARN: files not split (split_executions.py found no matching configuration):"
  echo "$left" | sed 's/^/  /' | head -20
fi
MOVED=()
for d in "$IN"/shufflebench-*/; do
  [[ -d "$d" ]] || continue
  name=$(basename "$d")
  if [[ -e "$DEST/$name" ]]; then
    echo "WARN: $DEST/$name exists; left in $IN/$name (not overwritten)"
  else
    mv "$d" "$DEST/$name"
    MOVED+=("$DEST/$name")
    echo "  -> $DEST/$name"
  fi
done
if [[ ${#MOVED[@]} -eq 0 ]]; then
  echo "Nothing new moved into $DEST."
  exit 0
fi

# 4) Verdicts.
say "SLO test verdicts"
(cd "$EXPERIMENTS" && python3 capacity.py "${MOVED[@]}") || echo "WARN: capacity.py failed"

# 4b) Latency histogram (last 600 s of repetition 1) from Prometheus.
say "Latency histograms"
for d in "${MOVED[@]}"; do
  (cd "$EXPERIMENTS" && python3 capture_latency_histogram.py --directory "$d" --label "$(basename "$d")" 2>&1 | tail -1) \
    || echo "WARN: histogram failed for $(basename "$d")"
done

# 5) Prometheus metrics.
if [[ $DUMP -eq 1 ]]; then
  for d in "${MOVED[@]}"; do
    name=$(basename "$d")
    say "Metrics for $name"
    LOCAL_RESULTS_DIR="$d" "$SCRIPTS/dump-per-series-metrics.sh" "$name" "$d/results-extra/$name" \
      2>&1 | grep -E '^### (Experiment |Done)|ERROR|WARN' || echo "WARN: metric dump failed for $name"
  done
fi

# 6) Cleanup, printed only.
say "Done. Results in: ${MOVED[*]}"
cat <<EOF

When you have checked the results, clean up (not done by this script):
  kubectl -n $NS exec $OP -c results-access -- sh -c 'rm -rf $RDIR/*'   # next runs start at exp0
  kubectl -n $NS delete executions --all
  $SCRIPTS/scale-cluster.sh sut <N>      # SUT nodes keep costing money until scaled down
The _incoming folder ($IN) can be deleted once nothing is left in it that you need.
EOF
