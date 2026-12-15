#!/usr/bin/env bash
# reset-spark-bench.sh — Clean reset between Spark Structured Streaming benchmark
# runs without recreating the EKS cluster, EFS, or Kafka brokers.
#
# What it does:
#   1. Deletes the Theodolite Execution and live Spark/load-gen/latency-exporter
#      pods + service.
#   2. Wipes the Spark checkpoint directory on the EFS PVC (spark-checkpoint-pvc)
#      so Spark cannot resume from stale Kafka offsets.
#   3. Deletes and recreates the input/output Kafka topics from the Spark
#      tuned manifests, so offsets restart at 0.
#
# What it does NOT touch:
#   - EKS cluster, node groups, VPC, subnets, security groups
#   - Strimzi Kafka cluster or its EBS PVCs
#   - efs-sc StorageClass or the EFS filesystem itself
#   - Theodolite Helm release / operator / Prometheus / Grafana
#
# Usage:
#   ./reset-spark-bench.sh                                   # default execution name
#   ./reset-spark-bench.sh shufflebench-rtm-4w-03-spark-rtm  # specific execution
set -euo pipefail

EXEC="${1:-shufflebench-rtm-4w-05-spark-rtm-tuned}"
# Auto-pick the manifest dir from the execution name: scenarios 03/04 use the
# base (untuned) deployment, 05 uses the tuned one. Override via SPARK_DIR=...
if [[ -z "${SPARK_DIR:-}" ]]; then
  case "$EXEC" in
    *03-spark-microbatch*|*04-spark-rtm-basic*) SPARK_DIR="shuffle-sparkStructuredStreaming" ;;
    *)                                          SPARK_DIR="shuffle-sparkStructuredStreaming" ;;
  esac
fi
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
K8S_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
echo "### Using SPARK_DIR=${SPARK_DIR} for topic specs."

echo "### Stop execution + wait for it to be fully removed"
# Theodolite raises 'ExecutionFailedException: The execution was interrupted'
# if a new event arrives while a previous teardown is still running. So we:
#   1. Delete the Execution CR.
#   2. Wait for the Execution CR itself to disappear (operator finalizers).
#   3. Wait for every framework + load-gen + exporter pod to be gone.
# Spark's spark-master mounts EFS; on heavy checkpoint load EFS unmount can
# easily take 60–90 s, so we use a generous 240 s timeout.
kubectl delete execution "$EXEC" --ignore-not-found=true --wait=true --timeout=240s || true
kubectl wait --for=delete "execution/${EXEC}" --timeout=240s 2>/dev/null || true

kubectl delete statefulset shuffle-load-generator --ignore-not-found=true
kubectl delete deployment spark-master spark-worker shuffle-latency-exporter --ignore-not-found=true
kubectl delete service spark-master shuffle-latency-exporter --ignore-not-found=true

echo "### Wait for pods to fully terminate (EFS unmount can take ~60s)"
kubectl wait --for=delete pod -l component=spark-master       --timeout=240s 2>/dev/null || true
kubectl wait --for=delete pod -l component=spark-worker       --timeout=240s 2>/dev/null || true
kubectl wait --for=delete pod -l app=shuffle-load-generator   --timeout=180s 2>/dev/null || true
kubectl wait --for=delete pod -l app=shuffle-latency-exporter --timeout=180s 2>/dev/null || true

# Final guard: refuse to proceed if any Spark pod is somehow still around
# (would otherwise hold the EFS mount and break the cleaner pod below).
remaining=$(kubectl get pods -l 'component in (spark-master,spark-worker)' \
              -o name 2>/dev/null | wc -l | tr -d ' ')
if [[ "$remaining" != "0" ]]; then
  echo "ERROR: ${remaining} Spark pod(s) still present after teardown:" >&2
  kubectl get pods -l 'component in (spark-master,spark-worker)' >&2
  echo "Aborting to avoid corrupting the EFS checkpoint volume." >&2
  exit 1
fi

echo "### Clean Spark checkpoint on EFS PVC spark-checkpoint-pvc"
kubectl delete pod spark-checkpoint-cleaner --ignore-not-found=true
cat <<'EOF' | kubectl apply -f -
apiVersion: v1
kind: Pod
metadata:
  name: spark-checkpoint-cleaner
spec:
  restartPolicy: Never
  securityContext:
    runAsUser: 9999
    runAsGroup: 9999
    fsGroup: 9999
  containers:
    - name: cleaner
      image: busybox:1.36
      command:
        - sh
        - -c
        - |
          set -eux
          echo 'Before cleanup:'
          find /mnt/spark -maxdepth 2 -mindepth 1 -print | head -100 || true
          rm -rf /mnt/spark/* /mnt/spark/.??*
          echo 'After cleanup:'
          find /mnt/spark -maxdepth 2 -mindepth 1 -print | head -100 || true
      volumeMounts:
        - name: cp
          mountPath: /mnt/spark
  volumes:
    - name: cp
      persistentVolumeClaim:
        claimName: spark-checkpoint-pvc
EOF
kubectl wait --for=condition=Ready pod/spark-checkpoint-cleaner --timeout=120s || true
# Pod runs `find` then exits; give it a moment then collect logs.
sleep 5
kubectl logs spark-checkpoint-cleaner || true
kubectl delete pod spark-checkpoint-cleaner --ignore-not-found=true

echo "### Reset Kafka benchmark input/output topics"
kubectl delete kafkatopic input output --ignore-not-found=true
sleep 15
kubectl apply -f "${K8S_DIR}/${SPARK_DIR}/input-topic.yaml"
kubectl apply -f "${K8S_DIR}/${SPARK_DIR}/output-topic.yaml"
sleep 10
kubectl get kafkatopic input output

cat <<EOF

### Done.
Re-apply the execution, e.g.:
  kubectl apply -f experiments/Spark-RTM-paper/4w/05-spark-rtm-tuned/execution.yaml

Verify after ~90s:
  BROKER=\$(kubectl get pod -l strimzi.io/cluster=theodolite-kafka,strimzi.io/component-type=kafka -o jsonpath='{.items[0].metadata.name}')
  for t in input output; do
    kubectl exec "\$BROKER" -c kafka -- /opt/kafka/bin/kafka-get-offsets.sh \\
      --bootstrap-server theodolite-kafka-kafka-bootstrap:9092 --topic "\$t" --time -1
  done
EOF

