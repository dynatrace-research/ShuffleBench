# Spark Structured Streaming - Port Forwarding

## Accessing Spark Web UIs

### Quick Start

Run the port forwarding script:
```bash
chmod +x port-forward.sh
./port-forward.sh
```

### Manual Port Forwarding

To access the Spark Master and Driver UIs:

```bash
# Forward both Master UI (8080) and Driver UI (4040)
kubectl port-forward service/spark-master 8080:8080 4040:4040
```

Or forward them separately in different terminals:

```bash
# Terminal 1: Spark Master UI (from spark-master container)
kubectl port-forward service/spark-master 8080:8080

# Terminal 2: Spark Driver UI (from spark-submit container)
kubectl port-forward service/spark-master 4040:4040
```

### Accessing the UIs

- **Spark Master UI**: http://localhost:8080 (shows cluster status, workers)
- **Spark Driver UI**: http://localhost:4040 (shows application details, jobs, stages)

### Port Forward to Specific Pod Container (Alternative)

If you prefer to port-forward directly to specific containers in the pod:

```bash
# Get the pod name
kubectl get pods -l component=spark-master

# Port forward to spark-master container
kubectl port-forward <pod-name> 8080:8080

# Port forward to spark-submit container
kubectl port-forward <pod-name> 4040:4040
```

**Note**: The service `spark-master` routes traffic to the appropriate containers:
- Port 8080 → `spark-master` container (Master UI)
- Port 4040 → `spark-submit` container (Driver UI)
- Port 7077 → `spark-master` container (Spark protocol)
