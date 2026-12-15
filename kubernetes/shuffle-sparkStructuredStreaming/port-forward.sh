#!/bin/bash

echo "Setting up port forwarding for Spark Web UIs..."
echo "Spark Master UI will be available at: http://localhost:8080"
echo "Spark Driver UI will be available at: http://localhost:4040"
echo ""
echo "Press Ctrl+C to stop port forwarding"
echo ""

# Port forward to the spark-master service
kubectl port-forward service/spark-master 8080:8080 4040:4040

