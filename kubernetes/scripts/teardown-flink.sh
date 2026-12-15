#!/usr/bin/env bash
# teardown-flink.sh — Cleanly remove a finished Flink benchmark run before
# switching to another framework (Spark, Kafka Streams, …) on the same EKS
# cluster.
#
# What it does:
#   1. Deletes any leftover Theodolite Execution that targeted shuffle-flink.
#   2. Deletes the Flink JobManager / TaskManager Deployments and Service,
#      the load-generator StatefulSet, and the latency-exporter Deployment +
#      Service so the next framework starts from a clean pod set.
#   3. Wipes the Flink checkpoint directory on the EFS PVC
#      (flink-checkpoint-pvc) so a future Flink run cannot resume from stale
#      Kafka offsets.
#   4. Deletes and recreates the input/output Kafka topics so offsets restart
#      at 0 (matches what reset-spark-bench.sh does on the Spark side).
#
# What it does NOT touch:
#   - EKS cluster, node groups, VPC, subnets, security groups
#   - Strimzi Kafka cluster or its EBS PVCs
#   - efs-sc StorageClass, the EFS filesystem, or the *-checkpoint-pvc PVCs
#     themselves (only their contents are wiped)
#   - Theodolite Helm release / operator / Prometheus / Grafana
#
# Usage:
#   ./teardown-flink.sh                              # default execution name
#   ./teardown-flink.sh shufflebench-6w-flink-stateful-sel1000-ss08192 # specific execution
#
# After this finishes you can immediately:
#   ./reset-spark-bench.sh shufflebench-7w-spark-rtm-tws-sel1000-ss08192
#   kubectl apply -f ../evaluation/latency-cost/experiments/stateful/7w/spark-rtm-tws-sel1000-ss08192/execution.yaml
set -euo pipefail

EXEC="${1:-shufflebench-6w-flink-stateful-sel1000-ss08192}"
FLINK_DIR="${FLINK_DIR:-shuffle-flink}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
K8S_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

echo "### Stop execution + Flink resources"
kubectl delete execution "$EXEC" --ignore-not-found=true
kubectl delete statefulset shuffle-load-generator --ignore-not-found=true
kubectl delete deployment flink-jobmanager flink-taskmanager shuffle-latency-exporter --ignore-not-found=true
kubectl delete service flink-jobmanager flink-jobmanager-rest shuffle-latency-exporter --ignore-not-found=true
kubectl delete configmap flink-config --ignore-not-found=true
kubectl wait --for=delete pod -l app=flink,component=jobmanager  --timeout=120s 2>/dev/null || true
kubectl wait --for=delete pod -l app=flink,component=taskmanager --timeout=120s 2>/dev/null || true
kubectl wait --for=delete pod -l app=shuffle-load-generator      --timeout=120s 2>/dev/null || true
kubectl wait --for=delete pod -l app=shuffle-latency-exporter    --timeout=120s 2>/dev/null || true

echo "### Clean Flink checkpoint on EFS PVC flink-checkpoint-pvc"
kubectl delete pod flink-checkpoint-cleaner --ignore-not-found=true
cat <<'EOF' | kubectl apply -f -
apiVersion: v1
kind: Pod
metadata:
  name: flink-checkpoint-cleaner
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
          find /mnt/flink -maxdepth 2 -mindepth 1 -print | head -100 || true
          rm -rf /mnt/flink/* /mnt/flink/.??*
          echo 'After cleanup:'
          find /mnt/flink -maxdepth 2 -mindepth 1 -print | head -100 || true
      volumeMounts:
        - name: cp
          mountPath: /mnt/flink
  volumes:
    - name: cp
      persistentVolumeClaim:
        claimName: flink-checkpoint-pvc
EOF
kubectl wait --for=condition=Ready pod/flink-checkpoint-cleaner --timeout=120s || true
sleep 5
kubectl logs flink-checkpoint-cleaner || true
kubectl delete pod flink-checkpoint-cleaner --ignore-not-found=true

echo "### Reset Kafka benchmark input/output topics"
kubectl delete kafkatopic input output --ignore-not-found=true
sleep 15
# Recreate from the Flink manifests (any framework's input/output-topic.yaml works,
# they declare the same topics). Override with FLINK_DIR=... if needed.
if [[ -f "${K8S_DIR}/${FLINK_DIR}/input-topic.yaml" ]]; then
  kubectl apply -f "${K8S_DIR}/${FLINK_DIR}/input-topic.yaml"
  kubectl apply -f "${K8S_DIR}/${FLINK_DIR}/output-topic.yaml"
else
  echo "WARN: ${K8S_DIR}/${FLINK_DIR}/input-topic.yaml not found — skipping topic recreate."
  echo "      Re-create them from your chosen framework's manifests before running the next execution."
fi
sleep 10
kubectl get kafkatopic input output 2>/dev/null || true

cat <<EOF

### Done.
Cluster is now clean and ready for the next framework. Typical next steps:

  # If the next run is Spark:
  ${SCRIPT_DIR}/reset-spark-bench.sh shufflebench-7w-spark-rtm-tws-sel1000-ss08192
  kubectl apply -f ../evaluation/latency-cost/experiments/stateful/7w/spark-rtm-tws-sel1000-ss08192/execution.yaml

  # If the next run is Kafka Streams:
  kubectl apply -f ../evaluation/latency-cost/experiments/stateful/5w/kstreams-2t-eos-sel1000-ss08192/execution.yaml

Sanity-check Kafka topic offsets are back at 0:
  BROKER=\$(kubectl get pod -l strimzi.io/cluster=theodolite-kafka,strimzi.io/component-type=kafka -o jsonpath='{.items[0].metadata.name}')
  for t in input output; do
    kubectl exec "\$BROKER" -c kafka -- /opt/kafka/bin/kafka-get-offsets.sh \\
      --bootstrap-server theodolite-kafka-kafka-bootstrap:9092 --topic "\$t" --time -1
  done
EOF

