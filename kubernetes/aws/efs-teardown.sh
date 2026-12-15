#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# efs-teardown.sh — Delete the EFS filesystem and all associated AWS
#                   resources.  Run this BEFORE `eksctl delete cluster`.
#
# Usage:
#   ./efs-teardown.sh <cluster-name> [region]
#
# Example:
#   ./efs-teardown.sh my-shufflebench-cluster
#
# Order of operations (important!):
#   1. Delete K8s pods              → unmounts volumes
#   2. Delete K8s PVCs              → wait for full release, frees access points
#   3. Delete K8s StorageClass      → removes provisioner config
#   4. Delete EFS access points     → catches any retained access points
#   5. Delete EFS mount targets     → detaches from subnets
#   6. Delete EFS filesystem        → removes the storage
#   7. Delete NFS security group    → removes the firewall rule
#   8. NOW safe to `eksctl delete cluster …`
# ---------------------------------------------------------------------------
set -euo pipefail

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <cluster-name> [region]" >&2
  echo "Example: $0 my-shufflebench-cluster" >&2
  exit 1
fi

CLUSTER_NAME="$1"
REGION="${2:-us-east-1}"
EFS_NAME="${CLUSTER_NAME}-checkpoints"   # shared by Flink + Spark
SG_NAME="${CLUSTER_NAME}-efs-nfs-sg"

echo "============================================"
echo " EFS Teardown for cluster: ${CLUSTER_NAME}"
echo " Region:                   ${REGION}"
echo "============================================"

# ── 1. Clean up Kubernetes resources ─────────────────────────────────────
echo ""
echo ">>> Deleting Kubernetes resources …"
kubectl delete pod efs-writer efs-reader --ignore-not-found=true 2>/dev/null || true
kubectl delete pvc flink-checkpoint-pvc --ignore-not-found=true 2>/dev/null || true
kubectl delete pvc spark-checkpoint-pvc --ignore-not-found=true 2>/dev/null || true
kubectl delete pvc efs-example-pvc      --ignore-not-found=true 2>/dev/null || true
echo "    Waiting for PVCs to be fully released …"
kubectl wait --for=delete pvc/flink-checkpoint-pvc --timeout=60s 2>/dev/null || true
kubectl wait --for=delete pvc/spark-checkpoint-pvc --timeout=60s 2>/dev/null || true
kubectl wait --for=delete pvc/efs-example-pvc      --timeout=60s 2>/dev/null || true
kubectl delete storageclass efs-sc --ignore-not-found=true 2>/dev/null || true
echo "    Kubernetes resources deleted."

# ── 2. Find EFS filesystem by tag ────────────────────────────────────────
echo ""
echo ">>> Looking up EFS filesystem …"
FS_ID=$(aws efs describe-file-systems \
  --region "${REGION}" \
  --query "FileSystems[?Tags[?Key=='Name'&&Value=='${EFS_NAME}']].FileSystemId" \
  --output text 2>/dev/null || true)

if [[ -z "${FS_ID}" || "${FS_ID}" == "None" ]]; then
  echo "    No EFS filesystem found with Name=${EFS_NAME}. Nothing to do."
else
  echo "    Found filesystem: ${FS_ID}"

  # ── 3. Delete all access points ──────────────────────────────────────
  echo ""
  echo ">>> Deleting access points …"
  AP_IDS=$(aws efs describe-access-points \
    --file-system-id "${FS_ID}" \
    --region "${REGION}" \
    --query "AccessPoints[*].AccessPointId" \
    --output text 2>/dev/null || true)

  for AP_ID in ${AP_IDS}; do
    if [[ -n "${AP_ID}" && "${AP_ID}" != "None" ]]; then
      aws efs delete-access-point \
        --access-point-id "${AP_ID}" \
        --region "${REGION}"
      echo "    Deleted access point: ${AP_ID}"
    fi
  done

  # ── 4. Delete mount targets ───────────────────────────────────────────
  echo ""
  echo ">>> Deleting mount targets …"
  MT_IDS=$(aws efs describe-mount-targets \
    --file-system-id "${FS_ID}" \
    --region "${REGION}" \
    --query "MountTargets[*].MountTargetId" \
    --output text 2>/dev/null || true)

  for MT_ID in ${MT_IDS}; do
    if [[ -n "${MT_ID}" && "${MT_ID}" != "None" ]]; then
      aws efs delete-mount-target \
        --mount-target-id "${MT_ID}" \
        --region "${REGION}"
      echo "    Deleting mount target: ${MT_ID}"
    fi
  done

  # Wait for all mount targets to be deleted (required before deleting FS)
  if [[ -n "${MT_IDS}" && "${MT_IDS}" != "None" ]]; then
    echo "    Waiting for mount targets to be deleted …"
    for i in $(seq 1 60); do
      REMAINING=$(aws efs describe-mount-targets \
        --file-system-id "${FS_ID}" \
        --region "${REGION}" \
        --query "MountTargets[*].MountTargetId" \
        --output text 2>/dev/null || true)
      if [[ -z "${REMAINING}" || "${REMAINING}" == "None" ]]; then
        echo "    All mount targets deleted."
        break
      fi
      sleep 5
    done
  fi

  # ── 5. Delete the EFS filesystem ──────────────────────────────────────
  echo ""
  echo ">>> Deleting EFS filesystem ${FS_ID} …"
  aws efs delete-file-system \
    --file-system-id "${FS_ID}" \
    --region "${REGION}"
  echo "    Filesystem deleted."
fi

# ── 6. Delete the NFS security group ─────────────────────────────────────
echo ""
echo ">>> Deleting NFS security group …"
VPC_ID=$(aws eks describe-cluster \
  --name "${CLUSTER_NAME}" \
  --region "${REGION}" \
  --query "cluster.resourcesVpcConfig.vpcId" \
  --output text 2>/dev/null || true)

if [[ -n "${VPC_ID}" && "${VPC_ID}" != "None" ]]; then
  SG_ID=$(aws ec2 describe-security-groups \
    --filters "Name=group-name,Values=${SG_NAME}" "Name=vpc-id,Values=${VPC_ID}" \
    --region "${REGION}" \
    --query "SecurityGroups[0].GroupId" \
    --output text 2>/dev/null || true)

  if [[ -n "${SG_ID}" && "${SG_ID}" != "None" ]]; then
    aws ec2 delete-security-group \
      --group-id "${SG_ID}" \
      --region "${REGION}"
    echo "    Deleted security group: ${SG_ID}"
  else
    echo "    Security group ${SG_NAME} not found."
  fi
else
  echo "    Could not determine VPC (cluster may already be deleted)."
  echo "    Manually check for orphaned security group: ${SG_NAME}"
fi

# ── Done ──────────────────────────────────────────────────────────────────
echo ""
echo "============================================"
echo " EFS teardown complete!"
echo ""
echo " You may now safely delete the EKS cluster:"
echo "   eksctl delete cluster -f ../cluster.yaml"
echo "============================================"

