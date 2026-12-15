#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# efs-setup.sh — Create an EFS filesystem for the EKS cluster and deploy
#                the Kubernetes StorageClass so PVCs can use it.
#
# Usage:
#   ./efs-setup.sh <cluster-name> [region]
#
# Example:
#   ./efs-setup.sh my-shufflebench-cluster
#   ./efs-setup.sh my-shufflebench-cluster us-east-1
#
# Prerequisites:
#   - aws CLI v2 configured with sufficient permissions
#   - kubectl configured to talk to the target cluster
#   - EFS CSI driver addon (installed automatically if missing)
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
# Owner tags on the EFS resources (optional; set OWNER_EMAIL and OWNER_NAME).
OWNER_EMAIL="${OWNER_EMAIL:-owner@example.com}"
OWNER_NAME="${OWNER_NAME:-Your Name}"

echo "============================================"
echo " EFS Setup for cluster: ${CLUSTER_NAME}"
echo " Region:                ${REGION}"
echo "============================================"

# ── 0. Ensure the EFS CSI driver addon is installed ──────────────────────
#    eksctl sometimes silently skips addon installation; this is a safety net.
echo ""
echo ">>> Checking EFS CSI driver addon …"
EFS_ADDON_STATUS=$(aws eks describe-addon \
  --cluster-name "${CLUSTER_NAME}" \
  --addon-name aws-efs-csi-driver \
  --region "${REGION}" \
  --query "addon.status" \
  --output text 2>/dev/null || echo "NOT_FOUND")

if [[ "${EFS_ADDON_STATUS}" == "NOT_FOUND" ]]; then
  echo "    EFS CSI driver addon not found — installing …"
  aws eks create-addon \
    --cluster-name "${CLUSTER_NAME}" \
    --addon-name aws-efs-csi-driver \
    --resolve-conflicts OVERWRITE \
    --region "${REGION}" > /dev/null
  echo "    Waiting for addon to become active …"
  aws eks wait addon-active \
    --cluster-name "${CLUSTER_NAME}" \
    --addon-name aws-efs-csi-driver \
    --region "${REGION}"
  echo "    EFS CSI driver addon is now ACTIVE."
elif [[ "${EFS_ADDON_STATUS}" == "ACTIVE" ]]; then
  echo "    EFS CSI driver addon is already ACTIVE."
else
  echo "    EFS CSI driver addon status: ${EFS_ADDON_STATUS}"
  echo "    Waiting for addon to become active …"
  aws eks wait addon-active \
    --cluster-name "${CLUSTER_NAME}" \
    --addon-name aws-efs-csi-driver \
    --region "${REGION}"
  echo "    EFS CSI driver addon is now ACTIVE."
fi

# ── 1. Discover VPC from the EKS cluster ─────────────────────────────────
echo ""
echo ">>> Discovering VPC …"
VPC_ID=$(aws eks describe-cluster \
  --name "${CLUSTER_NAME}" \
  --region "${REGION}" \
  --query "cluster.resourcesVpcConfig.vpcId" \
  --output text)
echo "    VPC ID: ${VPC_ID}"

# ── 2. Discover subnets (only the ones EKS actually uses) ────────────────
#    CHANGED: uses describe-cluster .subnetIds instead of all VPC subnets.
#    This avoids creating mount targets in subnets that have no EKS nodes.
echo ""
echo ">>> Discovering EKS subnets …"
SUBNET_IDS=$(aws eks describe-cluster \
  --name "${CLUSTER_NAME}" \
  --region "${REGION}" \
  --query "cluster.resourcesVpcConfig.subnetIds" \
  --output text)
echo "    Subnets: ${SUBNET_IDS}"

# ── 3. Security group — allow NFS from the VPC CIDR ──────────────────────
echo ""
echo ">>> Creating security group for NFS …"
EXISTING_SG=$(aws ec2 describe-security-groups \
  --filters "Name=group-name,Values=${SG_NAME}" "Name=vpc-id,Values=${VPC_ID}" \
  --region "${REGION}" \
  --query "SecurityGroups[0].GroupId" \
  --output text 2>/dev/null || true)

if [[ "${EXISTING_SG}" != "None" && -n "${EXISTING_SG}" ]]; then
  SG_ID="${EXISTING_SG}"
  echo "    Reusing existing security group: ${SG_ID}"
else
  SG_ID=$(aws ec2 create-security-group \
    --group-name "${SG_NAME}" \
    --description "Allow NFS from VPC for EFS (${CLUSTER_NAME})" \
    --vpc-id "${VPC_ID}" \
    --region "${REGION}" \
    --tag-specifications "ResourceType=security-group,Tags=[{Key=Name,Value=${SG_NAME}},{Key=Cluster,Value=${CLUSTER_NAME}},{Key=ManagedBy,Value=efs-setup.sh},{Key=dt_owner_email,Value=${OWNER_EMAIL}},{Key=owner,Value=${OWNER_NAME}}]" \
    --query "GroupId" \
    --output text)
  echo "    Created security group: ${SG_ID}"

  VPC_CIDR=$(aws ec2 describe-vpcs \
    --vpc-ids "${VPC_ID}" \
    --region "${REGION}" \
    --query "Vpcs[0].CidrBlock" \
    --output text)
  aws ec2 authorize-security-group-ingress \
    --group-id "${SG_ID}" \
    --protocol tcp \
    --port 2049 \
    --cidr "${VPC_CIDR}" \
    --region "${REGION}" > /dev/null
  echo "    Allowed inbound TCP 2049 from VPC CIDR: ${VPC_CIDR}"
fi

# ── 4. Create encrypted EFS filesystem with automatic backups ─────────────
#    CHANGED: added --backup flag for automatic daily backups via AWS Backup.
echo ""
echo ">>> Creating EFS filesystem …"
EXISTING_FS=$(aws efs describe-file-systems \
  --region "${REGION}" \
  --query "FileSystems[?Tags[?Key=='Name'&&Value=='${EFS_NAME}']].FileSystemId" \
  --output text 2>/dev/null || true)

if [[ -n "${EXISTING_FS}" && "${EXISTING_FS}" != "None" ]]; then
  FS_ID="${EXISTING_FS}"
  echo "    Reusing existing filesystem: ${FS_ID}"
  # Make sure a reused filesystem carries the owner tags too.
  aws efs tag-resource \
    --resource-id "${FS_ID}" \
    --tags "Key=dt_owner_email,Value=${OWNER_EMAIL}" "Key=owner,Value=${OWNER_NAME}" \
    --region "${REGION}"
else
  FS_ID=$(aws efs create-file-system \
    --encrypted \
    --backup \
    --performance-mode generalPurpose \
    --throughput-mode elastic \
    --tags \
      "Key=Name,Value=${EFS_NAME}" \
      "Key=Cluster,Value=${CLUSTER_NAME}" \
      "Key=ManagedBy,Value=efs-setup.sh" \
      "Key=dt_owner_email,Value=${OWNER_EMAIL}" \
      "Key=owner,Value=${OWNER_NAME}" \
    --region "${REGION}" \
    --query "FileSystemId" \
    --output text)
  echo "    Created filesystem: ${FS_ID}"
  echo "    Automatic backups: enabled (AWS Backup, daily)"
fi

# Wait until the filesystem is available
echo "    Waiting for filesystem to become available …"
for i in $(seq 1 30); do
  STATE=$(aws efs describe-file-systems \
    --file-system-id "${FS_ID}" \
    --region "${REGION}" \
    --query "FileSystems[0].LifeCycleState" \
    --output text)
  if [[ "${STATE}" == "available" ]]; then
    echo "    Filesystem is available."
    break
  fi
  sleep 2
done

# Lifecycle policies — move cold data to cheaper tiers automatically
# (idempotent — safe to run on both new and existing filesystems)
aws efs put-lifecycle-configuration \
  --file-system-id "${FS_ID}" \
  --lifecycle-policies \
    "TransitionToIA=AFTER_30_DAYS" \
    "TransitionToArchive=AFTER_90_DAYS" \
    "TransitionToPrimaryStorageClass=AFTER_1_ACCESS" \
  --region "${REGION}" > /dev/null
echo "    Lifecycle policies set (IA after 30 d, Archive after 90 d)"

# ── 5. Create mount targets (one per EKS subnet) ─────────────────────────
echo ""
echo ">>> Creating mount targets …"
for SUBNET_ID in ${SUBNET_IDS}; do
  # Check if a mount target already exists in this subnet
  EXISTING_MT=$(aws efs describe-mount-targets \
    --file-system-id "${FS_ID}" \
    --region "${REGION}" \
    --query "MountTargets[?SubnetId=='${SUBNET_ID}'].MountTargetId" \
    --output text 2>/dev/null || true)

  if [[ -n "${EXISTING_MT}" && "${EXISTING_MT}" != "None" ]]; then
    echo "    Subnet ${SUBNET_ID}: mount target already exists (${EXISTING_MT})"
  else
    MT_ID=$(aws efs create-mount-target \
      --file-system-id "${FS_ID}" \
      --subnet-id "${SUBNET_ID}" \
      --security-groups "${SG_ID}" \
      --region "${REGION}" \
      --query "MountTargetId" \
      --output text 2>/dev/null || true)
    if [[ -n "${MT_ID}" && "${MT_ID}" != "None" ]]; then
      echo "    Subnet ${SUBNET_ID}: created mount target ${MT_ID}"
    else
      echo "    Subnet ${SUBNET_ID}: skipped (may conflict with existing AZ target)"
    fi
  fi
done

# Wait for mount targets to become available
echo "    Waiting for all mount targets to become available …"
for i in $(seq 1 60); do
  NOT_READY=$(aws efs describe-mount-targets \
    --file-system-id "${FS_ID}" \
    --region "${REGION}" \
    --query "MountTargets[?LifeCycleState!='available'].MountTargetId" \
    --output text)
  if [[ -z "${NOT_READY}" || "${NOT_READY}" == "None" ]]; then
    echo "    All mount targets are available."
    break
  fi
  sleep 5
done

# ── 6. Deploy Kubernetes StorageClass ─────────────────────────────────────
echo ""
echo ">>> Deploying Kubernetes StorageClass (efs-sc) …"
cat <<EOF | kubectl apply -f -
kind: StorageClass
apiVersion: storage.k8s.io/v1
metadata:
  name: efs-sc
provisioner: efs.csi.aws.com
reclaimPolicy: Retain
volumeBindingMode: Immediate       # PV created as soon as PVC is applied
allowVolumeExpansion: true         # allows future PVC resize (no-op for EFS, but safe)
parameters:
  provisioningMode: efs-ap
  fileSystemId: "${FS_ID}"
  directoryPerms: "700"
  uid: "9999"
  gid: "9999"
  basePath: "/dynamic-provisioning"
mountOptions:
  - tls
EOF
echo "    StorageClass 'efs-sc' applied."

# ── Done ──────────────────────────────────────────────────────────────────
echo ""
echo "============================================"
echo " EFS setup complete!"
echo ""
echo " Filesystem ID : ${FS_ID}"
echo " Security Group: ${SG_ID}"
echo " Backups       : enabled (AWS Backup)"
echo " StorageClass  : efs-sc"
echo ""
echo " Next steps:"
echo "   kubectl apply -f flink-checkpoint-pvc.yaml"
echo "   kubectl apply -f efs-example-two-pods.yaml   # optional test"
echo "============================================"
