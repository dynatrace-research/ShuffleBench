#!/usr/bin/env bash
# dump-per-series-metrics.sh — Export per-node Prometheus metrics as wide CSVs,
# split per Theodolite experiment (load/resource) inside one Execution.
#
# Why split per experiment?
# A single Execution can run multiple loads (e.g. 15000 then 30000). Querying
# the full execution window mixes both runs into one file. This script finds the
# concrete experiments from Theodolite's results files (exp<ID>_<load>_<res>_*.csv)
# and writes one directory per (load,res):
#
#   results-extra/<execution>/
#     experiments.txt
#     load15000_res4_rep1/
#       node_cpu_sut_pct.csv
#       ...
#     load15000_res4_rep2/
#       ...
#     load30000_res4_rep1/
#       ...
#
# Metrics exported (for each nodegroup in {sut, manager, loadgen, infra, kafka, kafka-intermediate}):
#   node_cpu_<grp>_pct.csv
#   node_memory_<grp>_bytes.csv
#   node_network_rx_<grp>_bps.csv
#   node_network_tx_<grp>_bps.csv
# kafka-intermediate CSVs are empty for arms that don't use the intermediate cluster.
#
# Per-container CPU of the engine containers on SUT nodes (containers with a CPU
# limit on label_type=sut nodes; selected by node and limit, not by name, so it works
# for Flink, Spark and Kafka Streams alike; one series per container):
#   pod_cpu_sut_cores.csv            CPU used, in cores (the limit is 1.5)
#   pod_cpu_throttled_sut_ratio.csv  share of 100 ms CFS periods in which the
#                                    container hit its CPU limit and was paused (0..1).
#
# Optional environment variables:
#   LOCAL_RESULTS_DIR=<dir>         compute the windows from a local copy of the
#                                   execution's Theodolite results (the folder with
#                                   exp<ID>_*.csv) instead of the operator pod. The
#                                   operator is not contacted, so the execution and its
#                                   results can be deleted as soon as they are copied.
#                                   Faster too: no kubectl exec per CSV.
#   WINDOWS_FILE=<experiments.txt>  take the (load,res,rep,start,end) windows from an
#                                   existing experiments.txt instead of the Theodolite
#                                   operator (for executions already pulled from it).
#   POD_METRICS_ONLY=1              write only the pod_* CSVs; leave node_* CSVs as is.
# Prometheus keeps its data in an emptyDir, so backfilling works only for runs since
# the Prometheus pod last started.
#
# Requires: kubectl, python3.
set -euo pipefail

EXEC="${1:?usage: $0 <execution-name> [out-dir] [step-seconds]}"
OUT_DIR="${2:-./results-extra/${EXEC}}"
STEP="${3:-5}"

mkdir -p "$OUT_DIR"
# Clean legacy flat outputs from older script versions to avoid mixing formats.
rm -f "${OUT_DIR}"/node_*.csv

echo "### Execution: $EXEC"

# ─────────────────────────────────────────────────────────────────────────────
# 1) Locate pods we need (operator + prometheus)
# ─────────────────────────────────────────────────────────────────────────────
PROM_POD=$(kubectl get pod -l app.kubernetes.io/name=prometheus -o jsonpath='{.items[0].metadata.name}')
echo "### Prometheus pod: $PROM_POD"

if [[ -n "${WINDOWS_FILE:-}" ]]; then
  EXPS_WITH_WINDOWS=$(grep -E '^[0-9]' "$WINDOWS_FILE" || true)
  if [[ -z "$EXPS_WITH_WINDOWS" ]]; then
    echo "ERROR: no windows in $WINDOWS_FILE" >&2
    exit 1
  fi
  echo "### Windows from:   $WINDOWS_FILE"
elif [[ -n "${LOCAL_RESULTS_DIR:-}" ]]; then
  # Windows from a local copy of the Theodolite results (exp<ID>_<load>_<res>_*_<rep>.csv),
  # computed exactly as below (min/max timestamp over all CSVs of one load/res/rep).
  # Needs no operator pod, so the execution and its results can already be deleted.
  echo "### Windows from:   $LOCAL_RESULTS_DIR (local results)"
  EXPS_WITH_WINDOWS=$(python3 -I - "$LOCAL_RESULTS_DIR" "$EXEC" <<'PY'
import csv, glob, json, os, re, sys
d, exec_name = sys.argv[1], sys.argv[2]
pat = re.compile(r'^exp(\d+)_(\d+)_(\d+)_.+_(\d+)\.csv$')
ids, win = set(), {}
for path in glob.glob(os.path.join(d, 'exp*_*.csv')):
    m = pat.match(os.path.basename(path))
    if not m:
        continue
    ids.add(m.group(1))
    key = tuple(int(x) for x in m.group(2, 3, 4))
    with open(path, newline='') as f:
        for row in csv.reader(f):
            if len(row) < 2 or row[0] == 'labels' or row[0].startswith('#'):
                continue
            try:
                ts = int(float(row[1]))
            except ValueError:
                continue
            mn, mx = win.get(key, (ts, ts))
            win[key] = (min(mn, ts), max(mx, ts))
if len(ids) != 1:
    sys.exit(f"ERROR: expected CSVs of exactly one exp<ID> in {d}, found {sorted(ids) or 'none'}")
cfg = glob.glob(os.path.join(d, f'exp{ids.pop()}-execution-configuration*'))
if cfg:
    try:
        name = json.load(open(cfg[0])).get('name', '')
    except ValueError:
        name = ''
    if name and name != exec_name:
        sys.exit(f"ERROR: {d} holds execution '{name}', not '{exec_name}'")
for (load, res, rep), (mn, mx) in sorted(win.items()):
    print(f"{load}\t{res}\t{rep}\t{mn}\t{mx}")
PY
)
  if [[ -z "$EXPS_WITH_WINDOWS" ]]; then
    echo "ERROR: could not derive windows from $LOCAL_RESULTS_DIR" >&2
    exit 1
  fi
  {
    echo "# execution: $EXEC"
    echo "# source: local results $LOCAL_RESULTS_DIR"
    echo "# format: load<TAB>resource<TAB>rep<TAB>start_epoch<TAB>end_epoch"
    echo "$EXPS_WITH_WINDOWS"
  } > "$OUT_DIR/experiments.txt"
else

OP_POD=$(kubectl get pods -o name | grep -E '^pod/theodolite-operator-' | head -1 | cut -d/ -f2 || true)
if [[ -z "$OP_POD" ]]; then
  echo "ERROR: could not find Theodolite operator pod (pod/theodolite-operator-*)" >&2
  exit 1
fi
echo "### Operator pod:   $OP_POD"

# Determine where Theodolite stores results in results-access container.
if kubectl exec "$OP_POD" -c results-access -- sh -c 'test -d /results'; then
  RESULTS_DIR="/results"
elif kubectl exec "$OP_POD" -c results-access -- sh -c 'test -d /deployments/results'; then
  RESULTS_DIR="/deployments/results"
else
  echo "ERROR: results dir not found (/results or /deployments/results) in results-access container" >&2
  exit 1
fi
echo "### Results dir:    $RESULTS_DIR"

# ─────────────────────────────────────────────────────────────────────────────
# 2) Resolve execution ID (exp<ID>) for this execution name
# ─────────────────────────────────────────────────────────────────────────────
mapfile -t CFG_FILES < <(
  kubectl exec "$OP_POD" -c results-access -- sh -c "ls -1 ${RESULTS_DIR}/exp*-execution-configuration ${RESULTS_DIR}/exp*-execution-configuration.json 2>/dev/null || true" \
    | tr -d '\r'
)
if [[ ${#CFG_FILES[@]} -eq 0 ]]; then
  echo "ERROR: no exp*-execution-configuration.json found under $RESULTS_DIR" >&2
  exit 1
fi

MATCHING_IDS=()
for cfg in "${CFG_FILES[@]}"; do
  id=$(basename "$cfg" | sed -E 's/^exp([0-9]+)-execution-configuration(\.json)?$/\1/')
  name=$(kubectl exec "$OP_POD" -c results-access -- sh -c "cat '$cfg'" \
    | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d.get("name", ""))' 2>/dev/null || true)
  if [[ "$name" == "$EXEC" ]]; then
    MATCHING_IDS+=("$id")
  fi
done

if [[ ${#MATCHING_IDS[@]} -eq 0 ]]; then
  echo "ERROR: no execution config found for name '$EXEC' under $RESULTS_DIR" >&2
  exit 1
fi

# Use the latest matching execution id.
EXP_ID=$(printf '%s\n' "${MATCHING_IDS[@]}" | sort -n | tail -1)
echo "### Matched exp id: exp${EXP_ID}"

# ─────────────────────────────────────────────────────────────────────────────
# 3) Discover (load,resource,rep) triples from Theodolite CSV filenames.
#    Filename format: exp<ID>_<load>_<res>_generic_<metric>_<rep>.csv
#    We key by (load,res,rep) so each repetition gets its own output directory.
# ─────────────────────────────────────────────────────────────────────────────
mapfile -t EXP_FILES < <(
  kubectl exec "$OP_POD" -c results-access -- sh -c "ls -1 ${RESULTS_DIR}/exp${EXP_ID}_*_*.csv 2>/dev/null || true" \
    | tr -d '\r'
)

if [[ ${#EXP_FILES[@]} -eq 0 ]]; then
  echo "ERROR: no exp${EXP_ID}_*_*.csv files found (execution may not have produced results yet)" >&2
  exit 1
fi

# Extract (load, res, rep) — the rep is the last numeric token before .csv.
TRIPLES=$(printf '%s\n' "${EXP_FILES[@]}" \
  | sed -E "s#.*/exp${EXP_ID}_([0-9]+)_([0-9]+)_[^/]+_([0-9]+)\.csv#\1\t\2\t\3#" \
  | grep -E '^[0-9]+' \
  | sort -u)

if [[ -z "$TRIPLES" ]]; then
  echo "ERROR: could not parse (load,resource,rep) triples from exp${EXP_ID} files" >&2
  exit 1
fi

echo "### Discovered experiments (load,resource,rep):"
echo "$TRIPLES" | awk -F'\t' '{printf "    load=%s res=%s rep=%s\n", $1, $2, $3}'

# For each (load,res,rep), derive [start,end] from timestamps in the matching CSVs.
EXPS_WITH_WINDOWS=$(echo "$TRIPLES" | while IFS=$'\t' read -r LOAD RES REP; do
  mapfile -t FILES < <(
    printf '%s\n' "${EXP_FILES[@]}" \
      | grep -E "/exp${EXP_ID}_${LOAD}_${RES}_[^/]+_${REP}\.csv$" || true
  )
  if [[ ${#FILES[@]} -eq 0 ]]; then
    continue
  fi

  # Pull all matching CSVs for this rep and compute min/max timestamp.
  # CSV format: labels,timestamp,value
  TMP=$(mktemp)
  for f in "${FILES[@]}"; do
    kubectl exec "$OP_POD" -c results-access -- sh -c "cat '$f'" >> "$TMP"
    echo >> "$TMP"
  done

  read -r MIN_TS MAX_TS < <(
    python3 - "$TMP" <<'PY'
import csv, sys
path = sys.argv[1]
mn = None
mx = None
with open(path, newline='') as f:
    for row in csv.reader(f):
        if len(row) < 2:
            continue
        if row[0] == 'labels' or row[0].startswith('#'):
            continue
        try:
            ts = int(float(row[1]))
        except Exception:
            continue
        mn = ts if mn is None else min(mn, ts)
        mx = ts if mx is None else max(mx, ts)
if mn is None or mx is None:
    print("0 0")
else:
    print(f"{mn} {mx}")
PY
  )
  rm -f "$TMP"

  if [[ "$MIN_TS" == "0" || "$MAX_TS" == "0" ]]; then
    continue
  fi

  echo -e "${LOAD}\t${RES}\t${REP}\t${MIN_TS}\t${MAX_TS}"
done)

if [[ -z "$EXPS_WITH_WINDOWS" ]]; then
  echo "ERROR: could not derive timestamp windows from exp${EXP_ID} CSV files" >&2
  exit 1
fi

# Save mapping file.
{
  echo "# execution: $EXEC"
  echo "# exp_id: exp${EXP_ID}"
  echo "# format: load<TAB>resource<TAB>rep<TAB>start_epoch<TAB>end_epoch"
  echo "$EXPS_WITH_WINDOWS"
} > "$OUT_DIR/experiments.txt"

fi  # WINDOWS_FILE

echo "### Experiment windows:"
echo "$EXPS_WITH_WINDOWS" | awk -F'\t' '{printf "    load=%s res=%s rep=%s [%s..%s] (%ds)\n", $1,$2,$3,$4,$5,$5-$4}'

# ─────────────────────────────────────────────────────────────────────────────
# 4) Prometheus query helpers
# ─────────────────────────────────────────────────────────────────────────────
PY_PARSE=$(cat <<'PY'
import csv, json, sys
out      = sys.argv[1]
start_ts = int(sys.argv[2])
data = json.loads(sys.stdin.read())
if data.get("status") != "success":
    print(f"WARN: Prometheus error: {data}", file=sys.stderr)
    sys.exit(0)

series = sorted(
    (data.get("data") or {}).get("result") or [],
    key=lambda s: sorted((s.get("metric") or {}).items()),
)

cols = []
for i, s in enumerate(series, 1):
    labels = "{" + ",".join(f"{k}={v}" for k, v in sorted((s.get("metric") or {}).items())) + "}"
    vals = s.get("values") or []
    ts = [int(float(t)) for t, _ in vals]
    vv = [v for _, v in vals]
    cols.append((f"n{i}", labels, ts, vv))

max_len = max((len(c[2]) for c in cols), default=0)
with open(out, "w", newline="") as f:
    if cols:
        f.write("# " + ", ".join(f"{n}={l}" for n, l, _, _ in cols) + "\n")
        f.write(f"# start_epoch={start_ts}  (time_s columns are seconds since experiment start)\n")
    w = csv.writer(f)
    header = []
    for n, _, _, _ in cols:
        header += [f"time_s_{n}", f"timestamp_{n}", f"value_{n}"]
    w.writerow(header)
    for i in range(max_len):
        row = []
        for _, _, t, v in cols:
            if i < len(t):
                row += [t[i] - start_ts, t[i], v[i]]
            else:
                row += ["", "", ""]
        w.writerow(row)
print(f"    wrote {max_len} rows × {len(cols)} series", file=sys.stderr)
PY
)

prom_query_range_json() {
  local query="$1" start="$2" end="$3"
  local encoded
  encoded=$(python3 -c "import sys, urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=''))" "$query")
  kubectl exec "$PROM_POD" -c prometheus -- wget -qO- \
    "http://localhost:9090/api/v1/query_range?query=${encoded}&start=${start}&end=${end}&step=${STEP}s"
}

run_query_range() {
  local query="$1" out_file="$2" start="$3" end="$4" origin="$5"
  echo "### → $(basename "$(dirname "$out_file")")/$(basename "$out_file")"
  prom_query_range_json "$query" "$start" "$end" \
    | python3 -c "$PY_PARSE" "$out_file" "$origin"
}

node_filter() {
  local label_type="$1"
  printf ' and on (instance) (label_replace(kube_node_info and on (node) kube_node_labels{label_type="%s"}, "instance", "$1:9100", "internal_ip", "(.*)"))' "$label_type"
}
PRIMARY_NIC_REGEX='en[sp][0-9].*|eth[0-9].*'

# ─────────────────────────────────────────────────────────────────────────────
# 5) Dump per-experiment per-nodegroup metrics
# ─────────────────────────────────────────────────────────────────────────────
while IFS=$'\t' read -r LOAD RES REP EXP_START EXP_END; do
  EXP_DIR="${OUT_DIR}/load${LOAD}_res${RES}_rep${REP}"
  mkdir -p "$EXP_DIR"
  echo "### Experiment load=${LOAD} res=${RES} rep=${REP} window=[${EXP_START}..${EXP_END}]"

  # Per-container CPU and CFS throttling of the engine containers on SUT nodes:
  # only containers with a CPU limit, which excludes the DaemonSets (kube-proxy,
  # aws-node, CSI drivers, node exporter) and the unlimited Kafka Streams JMX sidecar.
  SUT_LIMITED='and on (pod, container) (kube_pod_container_resource_limits{resource="cpu"} and on (node) kube_node_labels{label_type="sut"})'
  run_query_range \
    "sum by (pod, container) (rate(container_cpu_usage_seconds_total{container!=\"\",container!=\"POD\"}[1m])) ${SUT_LIMITED}" \
    "${EXP_DIR}/pod_cpu_sut_cores.csv" "$EXP_START" "$EXP_END" "$EXP_START"
  run_query_range \
    "(sum by (pod, container) (rate(container_cpu_cfs_throttled_periods_total{container!=\"\",container!=\"POD\"}[1m])) / sum by (pod, container) (rate(container_cpu_cfs_periods_total{container!=\"\",container!=\"POD\"}[1m]))) ${SUT_LIMITED}" \
    "${EXP_DIR}/pod_cpu_throttled_sut_ratio.csv" "$EXP_START" "$EXP_END" "$EXP_START"

  [[ "${POD_METRICS_ONLY:-0}" == 1 ]] && continue

  for ng in sut manager loadgen infra kafka kafka-intermediate; do
    FILTER="$(node_filter "$ng")"

    run_query_range \
      "100 - (avg by (instance) (irate(node_cpu_seconds_total{mode=\"idle\"}[1m])) * 100)${FILTER}" \
      "${EXP_DIR}/node_cpu_${ng}_pct.csv" "$EXP_START" "$EXP_END" "$EXP_START"

    run_query_range \
      "(node_memory_MemTotal_bytes - node_memory_MemAvailable_bytes)${FILTER}" \
      "${EXP_DIR}/node_memory_${ng}_bytes.csv" "$EXP_START" "$EXP_END" "$EXP_START"

    run_query_range \
      "sum by (instance) (irate(node_network_receive_bytes_total{device=~\"${PRIMARY_NIC_REGEX}\"}[1m]))${FILTER}" \
      "${EXP_DIR}/node_network_rx_${ng}_bps.csv" "$EXP_START" "$EXP_END" "$EXP_START"

    run_query_range \
      "sum by (instance) (irate(node_network_transmit_bytes_total{device=~\"${PRIMARY_NIC_REGEX}\"}[1m]))${FILTER}" \
      "${EXP_DIR}/node_network_tx_${ng}_bps.csv" "$EXP_START" "$EXP_END" "$EXP_START"
  done
done <<< "$EXPS_WITH_WINDOWS"

echo "### Done. Per-experiment CSVs in: ${OUT_DIR}"
ls -la "$OUT_DIR"
