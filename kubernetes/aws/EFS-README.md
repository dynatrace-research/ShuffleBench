# EFS Storage for Flink & Spark Checkpoints on EKS

## Architecture

```
┌─────────────────────────────────────────────────────────┐
│  EKS Cluster                                            │
│                                                         │
│  ┌──────────────┐  ┌──────────────┐  ┌──────────────┐   │
│  │  JobManager  │  │ TaskManager1 │  │ TaskManager2 │   │
│  │  /mnt/flink  │  │ /mnt/flink   │  │ /mnt/flink   │   │
│  └──────┬───────┘  └──────┬───────┘  └──────┬───────┘   │
│         │                 │                 │           │
│         └─────────────────┼─────────────────┘           │
│                           │  PVC (ReadWriteMany)        │
│                           │                             │
│  ┌────────────────────────┴────────────────────────┐    │
│  │  EFS CSI Driver  →  StorageClass (efs-sc)       │    │
│  └────────────────────────┬────────────────────────┘    │
└───────────────────────────┼─────────────────────────────┘
                            │  NFS over TLS (port 2049)
                   ┌────────┴────────┐
                   │  AWS EFS        │
                   │  (encrypted,    │
                   │   elastic,      │
                   │   auto-backup)  │
                   └─────────────────┘
```

```mermaid
graph TD
    A[EKS Cluster] --> B[EFS CSI Driver Addon<br/>uses node-level IAM]

    B --> C["StorageClass (efs-sc)<br/>provisioningMode: efs-ap<br/>reclaimPolicy: Retain"]

    C -->|PVC created → CSI driver<br/>auto-creates PV + Access Point| E[PersistentVolumeClaim<br/>ReadWriteMany]
    E -.->|auto-created| D[PersistentVolume<br/>auto-managed by CSI]
    D --> AP[EFS Access Point<br/>/dynamic-provisioning/pvc-xxx/<br/>uid:9999 gid:9999]

    E --> F["Pod A — JobManager<br/>/mnt/flink (R/W)"]
    E --> G["Pod B — TaskManager 1<br/>/mnt/flink (R/W)"]
    E --> H["Pod C — TaskManager N<br/>/mnt/flink (R/W)"]

    AP --> FS[AWS EFS FileSystem<br/>encrypted at rest + in transit<br/>automatic backups enabled]
    FS --> I[Mount Target AZ-1]
    FS --> J[Mount Target AZ-2]
    I --> K[VPC Subnet-1]
    J --> L[VPC Subnet-2]
    SG[Security Group<br/>TCP 2049 from VPC CIDR] --> I
    SG --> J

    style C fill:#2d6,color:#fff
    style AP fill:#f90,color:#fff
    style D fill:#999,color:#fff,stroke-dasharray: 5 5
```

## Quick Start

### 1. Create the EKS cluster

```bash
eksctl create cluster -f cluster.yaml
```

This installs:
- **EFS CSI driver** — as a managed EKS addon
- **VPC DNS settings** — eksctl automatically enables `enableDnsHostnames`
  and `enableDnsSupport` (both required for EFS mount target DNS resolution)
- **Node IAM policies** — `efs: true` on every node group provides EFS
  permissions to the CSI driver
- **OIDC provider** — enabled for future use (e.g., IRSA for multi-tenant
  clusters); not required by the current EFS setup

### 2. Create the EFS filesystem and Kubernetes StorageClass

```bash
cd aws && ./efs-setup.sh
#   or with explicit args:
# ./efs-setup.sh my-shufflebench-cluster us-east-1
```

The script:
1. Discovers the cluster's VPC and **EKS subnets**
2. Creates a **security group** allowing NFS (TCP 2049) from the **VPC CIDR**
3. Creates an **encrypted EFS filesystem** with **automatic backups** and
   lifecycle policies
4. Creates **mount targets** in every EKS subnet
5. Deploys the `efs-sc` **StorageClass** in Kubernetes

### 3. Create the checkpoint PVCs

```bash
kubectl apply -f flink-checkpoint-pvc.yaml
kubectl apply -f spark-checkpoint-pvc.yaml
```

### 4. (Optional) Verify with the two-pod example

```bash
# wait a couple of seconds for the StorageClass to be ready
kubectl apply -f efs-example-two-pods.yaml

# Wait for pods to start
kubectl get pods -l purpose=efs-demo -w

# Check the reader can see what the writer writes:
kubectl logs efs-reader

# Clean up
kubectl delete -f efs-example-two-pods.yaml
```

### 5. Deploy the Flink benchmark

The `jobmanager-deployment.yaml` and `taskmanager-deployment.yaml` already
mount the `flink-checkpoint-pvc` at `/mnt/flink`.  Rebuild the Theodolite
ConfigMap so the benchmark uses the updated manifests:

```bash
cd .. # back to shufflebench/kubernetes/
kubectl delete configmap shufflebench-resources-flink --ignore-not-found=true
kubectl create configmap shufflebench-resources-flink --from-file ./shuffle-flink/
kubectl apply -f theodolite-benchmark-flink.yaml
```

## Cleanup (correct order!)

> **EFS must be deleted BEFORE the EKS cluster**, otherwise the VPC/subnets
> vanish and orphaned mount targets / security groups are left behind.

```bash
# Step 1 — Delete EFS and associated AWS resources
cd aws && ./efs-teardown.sh

# Step 2 — Delete the EKS cluster
cd .. && eksctl delete cluster -f cluster.yaml
```

### What `efs-teardown.sh` does

| Order | Resource              | Why this order?                                             |
|------:|-----------------------|-------------------------------------------------------------|
|     1 | K8s Pods              | Unmounts volumes so PVCs can be released                    |
|     2 | K8s PVCs              | `kubectl wait --for=delete` ensures full release            |
|     3 | K8s StorageClass      | Removes the provisioner config                              |
|     4 | EFS access points     | Catches any leftover access points (Retain policy)          |
|     5 | Mount targets         | Must be gone before the filesystem                          |
|     6 | EFS filesystem        | Can only be deleted after mount targets                     |
|     7 | Security group        | Can only be deleted after mount targets                     |

## Best Practices Applied

### Security
- **Encryption at rest** — `--encrypted` flag on EFS creation
- **Encryption in transit** — `tls` mount option in the StorageClass
- **Node-level IAM** — `efs: true` on all node groups grants EFS permissions
  to the CSI driver. For multi-tenant production clusters, consider adding
  IRSA via `eksctl create iamserviceaccount` for finer-grained access control
- **NFS restricted to VPC CIDR** — the security group only allows port 2049
  from inside the VPC, not from the internet
- **VPC DNS** — eksctl automatically enables `enableDnsHostnames` and
  `enableDnsSupport` on the VPC it creates. If you ever switch to a
  pre-existing VPC, verify both are enabled
- **Pod security** — example pods use `runAsNonRoot`, `runAsUser: 9999`,
  and `allowPrivilegeEscalation: false`

### Cost
- **Elastic throughput** — pay only for what you use (no provisioned IOPS)
- **Lifecycle policies** — cold data moves to Infrequent Access (30 days)
  then Archive (90 days); moves back on first access
- **Dynamic provisioning with access points** — each PVC gets an isolated
  directory; no manual PV management needed

### Reliability
- **Automatic backups** — `--backup` flag enables daily backups via AWS
  Backup with 35-day retention
- **`reclaimPolicy: Retain`** — checkpoint data survives PVC deletion,
  supporting fault recovery across benchmark restarts
- **Mount targets in every EKS subnet** — ensures pods on any node can
  reach EFS
- **Access points per PVC** — isolates directory trees between workloads
- **Idempotent scripts** — re-running setup/teardown is safe; they detect
  existing resources and skip creation
- **Deterministic teardown** — uses `kubectl wait --for=delete` instead of
  arbitrary sleeps to ensure PVCs are fully released before AWS cleanup

### Storage
- **`volumeBindingMode: Immediate`** — PV is created the moment PVC is
  applied, no need to wait for a pod to be scheduled
- **`allowVolumeExpansion: true`** — Kubernetes won't reject a PVC resize
  request (EFS is elastic, so this is a no-op but a safe default)

### Ownership
- **uid/gid 9999** on the StorageClass matches the Flink container user
  (`_flink_`), so no permission errors when writing checkpoints
- **directoryPerms 700** — only the owning user can read/write

## Files

| File | Purpose |
|------|---------|
| `cluster.yaml` | EKS cluster definition with EFS CSI addon |
| `aws/efs-setup.sh` | Creates EFS filesystem + StorageClass |
| `aws/efs-teardown.sh` | Deletes EFS filesystem + AWS resources |
| `aws/efs-storage-class.yaml` | StorageClass template (reference) |
| `aws/flink-checkpoint-pvc.yaml` | PVC for Flink checkpoints |
| `aws/spark-checkpoint-pvc.yaml` | PVC for Spark checkpoints |
| `aws/efs-example-two-pods.yaml` | Two-pod read/write demo (hardened) |
| `shuffle-flink/jobmanager-deployment.yaml` | JM with EFS volume mount |
| `shuffle-flink/taskmanager-deployment.yaml` | TM with EFS volume mount |
| `shuffle-sparkStructuredStreaming/spark-master-deployment.yaml` | Spark master/driver/offset-committer with EFS volume mount |
| `shuffle-sparkStructuredStreaming/spark-worker-deployment.yaml` | Spark worker with EFS volume mount |

## Troubleshooting

```bash
# Is the EFS CSI driver running?
kubectl get pods -n kube-system -l app.kubernetes.io/name=aws-efs-csi-driver

# Is the StorageClass configured?
kubectl get storageclass efs-sc -o yaml

# Is the PVC bound?
kubectl get pvc flink-checkpoint-pvc

# EFS CSI driver logs (if PVC stays Pending):
kubectl logs -n kube-system -l app=efs-csi-controller -c csi-provisioner --tail=50

# Check mount targets exist and are 'available':
FS_ID=$(kubectl get sc efs-sc -o jsonpath='{.parameters.fileSystemId}')
aws efs describe-mount-targets --file-system-id "$FS_ID" --region us-east-1

# Verify VPC DNS is enabled (required for EFS):
VPC_ID=$(aws eks describe-cluster --name my-shufflebench-cluster \
  --query 'cluster.resourcesVpcConfig.vpcId' --output text)
aws ec2 describe-vpc-attribute --vpc-id "$VPC_ID" --attribute enableDnsHostnames
aws ec2 describe-vpc-attribute --vpc-id "$VPC_ID" --attribute enableDnsSupport

# Pods stuck in ContainerCreating with mount timeout:
# → Check NFS connectivity from a node to the EFS mount target:
kubectl run efs-debug --rm -it --image=busybox:1.36 --restart=Never -- \
  sh -c "nc -zv -w5 <FS_ID>.efs.us-east-1.amazonaws.com 2049 2>&1; echo EXIT:\$?"
# If "Connection timed out" → security group is blocking NFS traffic.
# Verify the EFS SG allows TCP 2049 from the VPC CIDR.

# Pods stuck in ContainerCreating with "not authorized" errors:
# → The EFS CSI driver has a broken IRSA annotation. Remove it:
kubectl annotate serviceaccount -n kube-system efs-csi-controller-sa \
  eks.amazonaws.com/role-arn-
kubectl annotate serviceaccount -n kube-system efs-csi-node-sa \
  eks.amazonaws.com/role-arn- 2>/dev/null || true
kubectl rollout restart deployment -n kube-system efs-csi-controller
kubectl rollout restart daemonset -n kube-system efs-csi-node

# Pods stuck in Pending with "PVC not found":
# → You forgot to create the PVC before running the Theodolite execution.
#   The PVC is NOT managed by Theodolite — it must exist beforehand.
kubectl get pvc flink-checkpoint-pvc   # should show "Bound"
# If missing:
kubectl apply -f aws/flink-checkpoint-pvc.yaml

```