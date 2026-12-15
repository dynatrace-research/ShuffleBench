#!/usr/bin/env bash
# scale-cluster.sh — convenience wrapper for capacity-sweep experiments.
#
# What this does:
#   - Resolves region + cluster from your current kube-context (or env vars).
#   - Scales an eksctl nodegroup to a desired size, raising the ASG max if
#     needed (so you never get blocked by previous --nodes-max settings).
#   - Optional `ladder` mode: applies a sequence of sizes with a wait between
#     them, so you can run a sweep hands-off.
#   - Optional `--sync-workers` flag: also rescales the matching framework
#     worker workload (flink-taskmanager / spark-worker / shuffle-kstreams)
#     to N replicas, so K8s workers and AWS nodes stay aligned 1:1.
#   - Optional `--sync-kafka <cr>` flag: also patches the Strimzi Kafka CR
#     replica count and prints the partition-rebalance commands to run after.
#   - Optional `--rebalance` flag (requires `--sync-kafka`): automatically
#     runs kafka-reassign-partitions inside a broker pod to redistribute
#     existing partitions across all brokers after scaling.
#
# This script does NOT change the cluster itself. It only adjusts existing
# nodegroup capacity and (optionally) Deployments. Suitable for runs where
# you're sweeping `sut` from 4 → 64 (or scaling `loadgen` for higher offered
# load) without recreating the cluster.
#
# Examples:
#   scale-cluster.sh sut 16
#   scale-cluster.sh sut 16 --sync-workers flink
#   scale-cluster.sh sut 16 --sync-workers spark
#   scale-cluster.sh sut 16 --sync-workers kstreams
#   scale-cluster.sh loadgen 16
#   scale-cluster.sh kafka 4 --sync-kafka theodolite-kafka
#   scale-cluster.sh kafka 4 --sync-kafka theodolite-kafka --rebalance
#   scale-cluster.sh ladder sut 4 8 16 32 64 --wait 60
#   scale-cluster.sh ladder sut 4 8 16 32 64 --wait 90 --sync-workers flink
#
# Requires: eksctl, kubectl, awk, bash, jq optional. AWS creds with eksctl perms.

set -euo pipefail

usage() {
  cat <<EOF
Usage:
  $0 <nodegroup> <nodes>                       Scale a nodegroup to <nodes>
  $0 --<nodegroup> <nodes>                     Same, flag-style (e.g. --loadgen 4)
  $0 <nodegroup> <nodes> --sync-workers <fw>   Also scale framework workers
  $0 kafka <nodes> --sync-kafka <cr>           Scale kafka nodegroup + Strimzi CR
  $0 ladder <nodegroup> <n1> <n2> ...          Run a capacity ladder
                          [--wait <sec>] [--sync-workers <fw>]
                          [--max <cap>]

Nodegroups: sut | loadgen | manager | infra | kafka

Options:
  --sync-workers <fw>   Sync K8s workload replicas to <nodes>.
                        <fw> ∈ flink | spark | kstreams
  --sync-kafka <cr>     Patch Strimzi Kafka CR <cr> replicas to <nodes> and
                        print the partition-rebalance commands to run after.
  --rebalance           Auto-run kafka-reassign-partitions after scaling
                        (requires --sync-kafka). Execs into the first broker pod.
  --wait <sec>          Seconds between ladder steps (default: 60).
  --max <cap>           Override max ASG cap when scaling
                        (defaults to max of all step sizes).
  --region <r>          Override AWS region (default: from kube-context or env).
  --cluster <c>         Override cluster name (default: from kube-context).
  --namespace <ns>      Kubernetes namespace for worker workloads (default: default).

Notes:
  * Uses eksctl scale nodegroup --nodes-min 0 --nodes-max so you never need to
    manually adjust the ASG bounds before the next step (works for scale-down too).
  * 'ladder' mode prints aggregate-rate-friendly time markers between steps,
    so you can correlate with Prometheus during the run.
  * After scaling Kafka brokers UP, existing partitions are not automatically
    moved to new brokers. Use --rebalance or run the printed commands manually.
  * Before scaling Kafka brokers DOWN, reassign partitions away from brokers
    being removed first, then scale down.
EOF
}

# ---------- arg parsing ----------
if [[ $# -lt 2 ]]; then
  usage; exit 2
fi

NS="default"
SYNC_FW=""
SYNC_KAFKA=""
DO_REBALANCE=0
WAIT_S=60
EXPLICIT_MAX=""
REGION_OVR=""
CLUSTER_OVR=""

# Accept 'ladder' subcommand first; otherwise '<nodegroup> <nodes>'.
MODE="single"
if [[ "$1" == "ladder" ]]; then
  MODE="ladder"
  shift
fi

# Allow friendly flag-style invocations: `--loadgen 4`, `--sut 8`, etc.
# (positional `loadgen 4` still works exactly as before).
case "$1" in
  --loadgen|--sut|--manager|--infra)
    NG="${1#--}"; shift
    ;;
  *)
    NG="$1"; shift
    ;;
esac
declare -a SIZES
if [[ "$MODE" == "single" ]]; then
  SIZES+=("$1"); shift
else
  while [[ $# -gt 0 && ! "$1" =~ ^-- ]]; do SIZES+=("$1"); shift; done
  if [[ ${#SIZES[@]} -lt 1 ]]; then
    echo "ladder mode needs at least one size"; usage; exit 2
  fi
fi

while [[ $# -gt 0 ]]; do
  case "$1" in
    --sync-workers) SYNC_FW="$2"; shift 2;;
    --sync-kafka)   SYNC_KAFKA="$2"; shift 2;;
    --rebalance)    DO_REBALANCE=1; shift;;
    --wait)         WAIT_S="$2"; shift 2;;
    --max)          EXPLICIT_MAX="$2"; shift 2;;
    --region)       REGION_OVR="$2"; shift 2;;
    --cluster)      CLUSTER_OVR="$2"; shift 2;;
    --namespace)    NS="$2"; shift 2;;
    -h|--help)      usage; exit 0;;
    *)              echo "Unknown arg: $1"; usage; exit 2;;
  esac
done

# ---------- region + cluster resolution ----------
resolve_ctx() {
  local ctx region cluster
  if [[ -n "$REGION_OVR" ]]; then region="$REGION_OVR"; fi
  if [[ -n "$CLUSTER_OVR" ]]; then cluster="$CLUSTER_OVR"; fi

  ctx="$(kubectl config current-context 2>/dev/null || true)"

  # eksctl-style context: <user>@<cluster>.<region>.eksctl.io
  if [[ -z "${region:-}" || -z "${cluster:-}" ]]; then
    if [[ "$ctx" =~ @([^.]+)\.([^.]+)\.eksctl\.io$ ]]; then
      cluster="${cluster:-${BASH_REMATCH[1]}}"
      region="${region:-${BASH_REMATCH[2]}}"
    fi
  fi

  region="${region:-${AWS_REGION:-${AWS_DEFAULT_REGION:-}}}"

  if [[ -z "${region:-}" || -z "${cluster:-}" ]]; then
    echo "ERROR: Could not resolve region/cluster automatically." >&2
    echo "       Pass --region <r> --cluster <c>, or set AWS_REGION + use an eksctl kube-context." >&2
    exit 3
  fi

  REGION="$region"; CLUSTER="$cluster"
}
resolve_ctx

echo ">>> cluster=$CLUSTER  region=$REGION  nodegroup=$NG  ns=$NS"
echo ">>> sizes=${SIZES[*]}  wait=${WAIT_S}s  sync_workers='${SYNC_FW}'"

# ---------- helpers ----------
max_of_sizes() {
  local m=0
  for s in "${SIZES[@]}"; do
    if (( s > m )); then m="$s"; fi
  done
  echo "$m"
}
NEW_MAX="${EXPLICIT_MAX:-$(max_of_sizes)}"

scale_ng() {
  local n="$1"
  echo ">>> [$(date -u +%H:%M:%S)] eksctl scale $NG -> $n  (--nodes-min 0 --nodes-max $NEW_MAX)"
  eksctl scale nodegroup \
    --region "$REGION" \
    --cluster "$CLUSTER" \
    --name "$NG" \
    --nodes "$n" \
    --nodes-min 0 \
    --nodes-max "$NEW_MAX"
}

# Map nodegroup → workload + container per framework. Only relevant for sut.
sync_workers() {
  local n="$1" fw="$2"
  case "$NG" in
    sut) ;;
    *)
      echo ">>> --sync-workers ignored: only meaningful for nodegroup 'sut' (got '$NG')."
      return 0
      ;;
  esac
  case "$fw" in
    flink)
      kubectl -n "$NS" scale deploy/flink-taskmanager --replicas="$n" || true
      ;;
    spark)
      kubectl -n "$NS" scale deploy/spark-worker --replicas="$n" || true
      ;;
    kstreams)
      kubectl -n "$NS" scale deploy/shuffle-kstreams --replicas="$n" || true
      ;;
    "")
      ;;
    *)
      echo "Unknown framework for --sync-workers: $fw" >&2
      exit 2
      ;;
  esac
}

wait_for_ng_ready() {
  local n="$1"
  echo ">>> waiting for $n nodes labelled type=$NG to be Ready (timeout 10m)..."
  local deadline=$((SECONDS + 600))
  while (( SECONDS < deadline )); do
    local count
    count=$(kubectl get nodes -L type --no-headers 2>/dev/null \
      | awk -v t="$NG" '$NF==t && $2=="Ready"{c++} END{print c+0}')
    if (( count >= n )); then
      echo ">>> $count $NG nodes Ready."
      return 0
    fi
    sleep 5
  done
  echo "WARN: timed out waiting for $n $NG nodes to be Ready (continuing)."
}

# Patch the Strimzi Kafka CR replica count.
sync_kafka_cr() {
  local n="$1" cr="$2"
  echo ">>> patching Kafka CR '$cr' replicas -> $n in namespace $NS..."
  kubectl -n "$NS" patch kafka "$cr" \
    --type=merge -p "{\"spec\":{\"kafka\":{\"replicas\":$n}}}" || true
}

KAFKA_BIN="/opt/kafka/bin"

# Print the partition-rebalance commands the user should run after scaling.
kafka_rebalance_hint() {
  local n="$1" cr="$2"
  local broker_list pod
  broker_list=$(seq -s, 0 $((n-1)))
  pod="${cr}-kafka-0"
  cat << HINT

┌─ Kafka partition rebalance needed ──────────────────────────────────────────
│  Brokers scaled to $n but existing partitions haven't moved to new brokers.
│  Re-run with --rebalance to do this automatically, or exec manually:
│
│  # 1. Build topics JSON + generate plan (pipe a script into the broker pod):
│  kubectl -n $NS exec -i $pod -- bash << 'INNER'
│    $KAFKA_BIN/kafka-topics.sh --bootstrap-server localhost:9092 --list \\
│      | awk 'BEGIN{printf "{\"topics\":["} NR>1{printf ","} \\
│             {printf "{\"topic\":\"%s\"}",$\$0} END{printf "],\"version\":1}\\n"}' \\
│      > /tmp/topics.json
│    $KAFKA_BIN/kafka-reassign-partitions.sh --bootstrap-server localhost:9092 \\
│      --broker-list $broker_list --topics-to-move-json-file /tmp/topics.json \\
│      --generate 2>/dev/null | awk '/^\{/{j=\$0} END{print j}' > /tmp/reassign.json
│  INNER
│
│  # 2. Execute:
│  kubectl -n $NS exec $pod -- \\
│    $KAFKA_BIN/kafka-reassign-partitions.sh --bootstrap-server localhost:9092 \\
│    --reassignment-json-file /tmp/reassign.json --execute
│
│  # 3. Verify (repeat until all show 'completed successfully'):
│  kubectl -n $NS exec $pod -- \\
│    $KAFKA_BIN/kafka-reassign-partitions.sh --bootstrap-server localhost:9092 \\
│    --reassignment-json-file /tmp/reassign.json --verify
└─────────────────────────────────────────────────────────────────────────────

HINT
}

# Wait for Strimzi Kafka CR to report Ready=True.
wait_for_kafka_ready() {
  local cr="$1" timeout="${2:-600}"
  echo ">>> waiting for Kafka CR '$cr' to be Ready (timeout ${timeout}s)..."
  local deadline=$((SECONDS + timeout))
  while (( SECONDS < deadline )); do
    local ready
    ready=$(kubectl -n "$NS" get kafka "$cr" \
      -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)
    if [[ "$ready" == "True" ]]; then
      echo ">>> Kafka CR '$cr' is Ready."
      return 0
    fi
    sleep 10
  done
  echo "WARN: Kafka CR '$cr' not Ready after ${timeout}s."
  return 1
}

# Delete and re-wait the ZK pod so the JVM DNS cache is cleared.
# Needed after scale-down/up cycles: ephemeral-storage ZK can cache a transient
# NXDOMAIN at startup (before the headless-service endpoint is fully populated),
# then loop forever in leader election without ever serving clients.
#
# Also restores the Kafka cluster ID in ZK after the restart, because ephemeral
# ZK generates a fresh random cluster ID on every restart — which causes all
# brokers to fail with InconsistentClusterIdException against their PVC-backed
# meta.properties. The ID is read from the first broker's meta.properties before
# deleting ZK so it can be written back once ZK is accepting connections.
restart_stuck_zk() {
  local cr="$1"
  local zk_pod="${cr}-zookeeper-0"
  local broker_pod="${cr}-kafka-0"
  local ZK_SHELL="/opt/kafka/bin/zookeeper-shell.sh"
  local ZK_LOCAL="127.0.0.1:12181"

  # Capture the cluster ID that the brokers know about (from PVC meta.properties).
  local cluster_id=""
  cluster_id=$(kubectl -n "$NS" exec "$broker_pod" -- \
    bash -c "grep ^cluster.id= /var/lib/kafka/data/meta.properties 2>/dev/null | cut -d= -f2" \
    2>/dev/null || true)
  if [[ -n "$cluster_id" ]]; then
    echo ">>> [zk-restart] captured broker cluster.id=$cluster_id from $broker_pod"
  else
    # Fall back to whatever ZK currently has (in case the broker pod isn't reachable).
    cluster_id=$(kubectl -n "$NS" exec "$zk_pod" -- \
      bash -c "$ZK_SHELL $ZK_LOCAL get /cluster/id 2>/dev/null" 2>/dev/null \
      | grep '"id"' | grep -o '"id":"[^"]*"' | cut -d'"' -f4 || true)
    echo ">>> [zk-restart] broker not readable; using ZK cluster.id=$cluster_id"
  fi

  echo ">>> [zk-restart] deleting stuck ZK pod $zk_pod to clear JVM DNS cache..."
  kubectl -n "$NS" delete pod "$zk_pod" --ignore-not-found || true
  echo ">>> [zk-restart] waiting for $zk_pod to be Ready..."
  kubectl -n "$NS" wait pod/"$zk_pod" --for=condition=Ready --timeout=5m || {
    echo "WARN: $zk_pod still not Ready after 5m."
    return 1
  }

  # Restore cluster ID so brokers (with persistent PVCs) can rejoin without
  # InconsistentClusterIdException.
  if [[ -n "$cluster_id" ]]; then
    echo ">>> [zk-restart] restoring cluster.id=$cluster_id in fresh ZK..."
    kubectl -n "$NS" exec "$zk_pod" -- bash -c \
      "$ZK_SHELL $ZK_LOCAL set /cluster/id '{\"version\":\"1\",\"id\":\"$cluster_id\"}' 2>/dev/null || true" \
      2>/dev/null || true
    # Verify.
    local stored
    stored=$(kubectl -n "$NS" exec "$zk_pod" -- \
      bash -c "$ZK_SHELL $ZK_LOCAL get /cluster/id 2>/dev/null" 2>/dev/null \
      | grep '"id"' | grep -o '"id":"[^"]*"' | cut -d'"' -f4 || true)
    if [[ "$stored" == "$cluster_id" ]]; then
      echo ">>> [zk-restart] cluster.id restored OK."
    else
      echo "WARN: cluster.id in ZK ($stored) doesn't match expected ($cluster_id) — brokers may fail."
    fi
  fi
}

# Auto-run partition reassignment inside the first broker pod.
# Uses heredocs piped via stdin (-i) to avoid all shell-quoting issues.
run_kafka_rebalance() {
  local n="$1" cr="$2"
  local broker_list pod
  broker_list=$(seq -s, 0 $((n-1)))
  pod="${cr}-kafka-0"

  echo ">>> [rebalance] waiting for $pod to be Ready..."
  kubectl -n "$NS" wait pod/"$pod" --for=condition=Ready --timeout=5m
  echo ">>> [rebalance] building topics-to-move JSON in $pod..."
  kubectl -n "$NS" exec -i "$pod" -- bash << HEREDOC
${KAFKA_BIN}/kafka-topics.sh --bootstrap-server localhost:9092 --list \
  | awk 'BEGIN{printf "{\"topics\":["} NR>1{printf ","} {printf "{\"topic\":\"%s\"}",\$0} END{printf "],\"version\":1}\n"}' \
  > /tmp/topics.json
HEREDOC

  echo ">>> [rebalance] generating reassignment plan for brokers [$broker_list]..."
  # --generate emits current assignment then proposed; keep only the last JSON block.
  kubectl -n "$NS" exec -i "$pod" -- bash << HEREDOC
${KAFKA_BIN}/kafka-reassign-partitions.sh --bootstrap-server localhost:9092 \
  --broker-list ${broker_list} \
  --topics-to-move-json-file /tmp/topics.json \
  --generate 2>/dev/null \
  | awk '/^\{/{json=\$0} END{print json}' \
  > /tmp/reassign.json
if ! grep -q '^\{' /tmp/reassign.json 2>/dev/null; then
  echo "INFO: no reassignment plan generated (no topics to move). topics.json content:" >&2
  cat /tmp/topics.json >&2
  echo "__NO_REASSIGN__"
  exit 0
fi
cat /tmp/reassign.json
HEREDOC

  echo ">>> [rebalance] executing reassignment..."
  plan_output=$(kubectl -n "$NS" exec "$pod" -- cat /tmp/reassign.json 2>/dev/null || true)
  if [[ "$plan_output" == "__NO_REASSIGN__" || -z "$plan_output" || ! "$plan_output" =~ ^\{ ]]; then
    echo ">>> [rebalance] no partitions to reassign — skipping execute step."
    return 0
  fi
  kubectl -n "$NS" exec -i "$pod" -- bash << HEREDOC
${KAFKA_BIN}/kafka-reassign-partitions.sh --bootstrap-server localhost:9092 \
  --reassignment-json-file /tmp/reassign.json --execute
HEREDOC

  echo ""
  echo ">>> [rebalance] reassignment submitted. Verify progress with:"
  echo "    kubectl -n $NS exec $pod -- \\"
  echo "      ${KAFKA_BIN}/kafka-reassign-partitions.sh --bootstrap-server localhost:9092 \\"
  echo "      --reassignment-json-file /tmp/reassign.json --verify"
}

# ---------- validation ----------
if [[ "$DO_REBALANCE" -eq 1 && -z "$SYNC_KAFKA" ]]; then
  echo "ERROR: --rebalance requires --sync-kafka <cr-name>." >&2
  exit 2
fi

# ---------- run ----------
for n in "${SIZES[@]}"; do
  scale_ng "$n"
  wait_for_ng_ready "$n"
  if [[ -n "$SYNC_FW" ]]; then
    sync_workers "$n" "$SYNC_FW"
  fi
  if [[ -n "$SYNC_KAFKA" ]]; then
    sync_kafka_cr "$n" "$SYNC_KAFKA"
    if ! wait_for_kafka_ready "$SYNC_KAFKA"; then
      echo ">>> Kafka not Ready — restarting stuck ZK pod and retrying..."
      restart_stuck_zk "$SYNC_KAFKA"
      wait_for_kafka_ready "$SYNC_KAFKA" || \
        echo "WARN: Kafka CR '$SYNC_KAFKA' still not Ready — check pods manually."
    fi
    if [[ "$DO_REBALANCE" -eq 1 ]]; then
      run_kafka_rebalance "$n" "$SYNC_KAFKA"
    else
      kafka_rebalance_hint "$n" "$SYNC_KAFKA"
    fi
  fi
  if [[ "$MODE" == "ladder" && "$n" != "${SIZES[-1]}" ]]; then
    echo ">>> [$(date -u +%H:%M:%S)] holding step at $n for ${WAIT_S}s before next..."
    sleep "$WAIT_S"
  fi
done

echo ">>> done. Nodegroup '$NG' final size = ${SIZES[-1]}."

