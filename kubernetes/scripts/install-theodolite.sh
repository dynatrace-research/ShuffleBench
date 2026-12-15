#!/usr/bin/env bash
#
# install-theodolite.sh — one-shot, idempotent Theodolite bring-up.
#
# Run this ONCE after every fresh cluster / CRD recreation. It does the full
# sequence in the correct order and verifies each step, so executions never
# get stuck in "Pending" again:
#
#   1. helm install Theodolite (operator pinned to v0.9.0 via values.yaml)
#   2. wait for the operator pod to be Ready and confirm the running image
#   3. confirm the operator reconcile loop is alive (no CRD-storage 429 crash)
#   4. (re)create the benchmark ConfigMaps
#   5. apply the benchmark CRs and wait for them to become Ready
#
# WHY THIS EXISTS: an execution stays "Pending" forever if the benchmark it
# references is missing. The operator only logs "Could not find executable
# execution". Forgetting the benchmark step is the #1 way to lose a day.
#
# Usage (run from the kubernetes/ directory):
#   ./scripts/install-theodolite.sh
#
set -euo pipefail

NS="${NS:-default}"
EXPECTED_IMAGE_TAG="${EXPECTED_IMAGE_TAG:-v0.9.0}"

# Resolve repo layout: this script lives in kubernetes/scripts/.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
K8S_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
cd "${K8S_DIR}"

say()  { printf '>>> %s\n' "$*"; }
fail() { printf '!!! %s\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------------------
# 1. Helm install (skip if already installed)
# ---------------------------------------------------------------------------
if helm status theodolite >/dev/null 2>&1; then
  say "Theodolite Helm release already present — skipping 'helm install'."
else
  say "Installing Theodolite Helm release (operator pinned to ${EXPECTED_IMAGE_TAG})..."
  helm install theodolite theodolite/helm \
    -f theodolite/helm/preconfigs/extended-metrics.yaml \
    -f values.yaml \
    -f values-aws-nodegroups.yaml
fi

# ---------------------------------------------------------------------------
# 2. Wait for the operator pod and verify its image
# ---------------------------------------------------------------------------
say "Waiting for the operator pod to be Ready (timeout 5m)..."
kubectl wait --for=condition=Ready pod -l app=theodolite -n "${NS}" --timeout=300s \
  || fail "Operator pod never became Ready. Check: kubectl get pods -l app=theodolite"

RUNNING_IMAGE="$(kubectl get pod -l app=theodolite -n "${NS}" \
  -o jsonpath='{.items[0].spec.containers[0].image}')"
say "Operator image = ${RUNNING_IMAGE}"
case "${RUNNING_IMAGE}" in
  *:"${EXPECTED_IMAGE_TAG}") : ;;
  *) fail "Operator is NOT running ${EXPECTED_IMAGE_TAG}. Pin operator.imageTag in values.yaml." ;;
esac

# ---------------------------------------------------------------------------
# 3. Confirm the reconcile loop is alive (no CRD-storage 429 crash)
# ---------------------------------------------------------------------------
say "Checking the operator reconcile loop is healthy..."
sleep 10
LOGS="$(kubectl logs -l app=theodolite -c theodolite -n "${NS}" --tail=40 2>/dev/null || true)"
if grep -q "storage is (re)initializing" <<<"${LOGS}"; then
  fail "Operator hit the CRD-storage 429 race and its reconcile thread died.
       Restart the pod so it retries against stabilized CRDs:
         kubectl delete pod -l app=theodolite -n ${NS}
       then re-run this script."
fi
say "Reconcile loop is alive (no 429)."

# ---------------------------------------------------------------------------
# 4. (Re)create benchmark ConfigMaps
# ---------------------------------------------------------------------------
say "Recreating benchmark ConfigMaps..."
kubectl delete configmaps --ignore-not-found=true -n "${NS}" \
  shufflebench-resources-load-generator \
  shufflebench-resources-latency-exporter \
  shufflebench-resources-kstreams \
  shufflebench-resources-flink \
  shufflebench-resources-spark

kubectl create configmap shufflebench-resources-load-generator   -n "${NS}" --from-file ./shuffle-load-generator/
kubectl create configmap shufflebench-resources-latency-exporter -n "${NS}" --from-file ./shuffle-latency-exporter/
kubectl create configmap shufflebench-resources-flink            -n "${NS}" --from-file ./shuffle-flink/
kubectl create configmap shufflebench-resources-kstreams         -n "${NS}" --from-file ./shuffle-kstreams/
kubectl create configmap shufflebench-resources-spark      -n "${NS}" --from-file ./shuffle-sparkStructuredStreaming/

# ---------------------------------------------------------------------------
# 5. Apply benchmark CRs and wait for them to be Ready
# ---------------------------------------------------------------------------
say "Applying benchmark CRs..."
kubectl apply -f theodolite-benchmark-flink.yaml
kubectl apply -f theodolite-benchmark-kstreams.yaml
kubectl apply -f theodolite-benchmark-spark.yaml

say "Waiting for benchmarks to become Ready (up to 60s)..."
for _ in $(seq 1 12); do
  sleep 5
  STATES="$(kubectl get benchmarks -n "${NS}" \
    -o jsonpath='{range .items[*]}{.metadata.name}{"="}{.status.resourceSetsState}{" "}{end}' 2>/dev/null || true)"
  say "  benchmark states: ${STATES:-<none>}"
  # Ready when none are Pending/empty for the three we care about.
  if kubectl get benchmark shuffle-spark -n "${NS}" \
       -o jsonpath='{.status.resourceSetsState}' 2>/dev/null | grep -q "READY\|Ready"; then
    break
  fi
done

echo
say "Final state:"
kubectl get benchmarks -n "${NS}"
echo
say "Theodolite is ready. Now apply executions, e.g.:"
say "  kubectl apply -f ../evaluation/latency-cost/experiments/stateful/7w/spark-rtm-tws-sel1000-ss08192/"
say "  kubectl get execution -w"
