#!/usr/bin/env python3
"""
Capture the full end-to-end latency histogram of a run directly from Prometheus.

Why this exists
---------------
Theodolite's SLO CSV writer keeps only a SINGLE series per SLO, so the
`latency_raw_total` SLO collapses to the `{le=+Inf}` bucket and cannot carry the
per-bucket distribution. We therefore query Prometheus directly (exactly like
scripts/dump-per-series-metrics.sh does for per-node metrics) and dump every
`le` bucket of `shufflebench_latency_seconds_bucket`.

What it computes
----------------
An INSTANT query of

    sum(rate(shufflebench_latency_seconds_bucket[<window>])) by (le)

evaluated at the END of the run returns the cumulative-count distribution over
the last `<window>` seconds. With the default 600 s window on a 20-min run this
is exactly the paper's "second half" steady-state slice, so the reconstructed
distribution matches the percentiles in steady_state_latency.py.

The output is a tidy CSV (le_seconds, cumulative_count) that
plot_latency_distribution.py turns into a CDF / histogram / violin.

Usage
-----
  # Derive the run window from a result directory (uses the last timestamp of a
  # *_total_<rep>.csv file) and dump buckets next to it:
  python capture_latency_histogram.py \
      --directory results/2M/sparkRTM_16w_1000_no-efs --label no-efs

  # Explicit end epoch + custom output:
  python capture_latency_histogram.py --end 1787823921 --output foo.csv

Requires kubectl access to the cluster running Prometheus.
"""

import argparse
import csv
import glob
import json
import os
import subprocess
import sys
import urllib.parse

METRIC = "shufflebench_latency_seconds_bucket"
DEFAULT_WINDOW = 600  # seconds; matches the paper's second-half slice on 20-min runs
DEFAULT_PROM_POD = "prometheus-theodolite-kube-prometheus-prometheus-0"
DEFAULT_PROM_CONTAINER = "prometheus"


def run_end_timestamp(directory):
    """Last timestamp written by Theodolite for this run (its steady-state end)."""
    patterns = [
        os.path.join(directory, "*_latency_p99_total_1.csv"),
        os.path.join(directory, "*_latency_p50_total_1.csv"),
        os.path.join(directory, "*_generic_consumer_lag_1.csv"),
    ]
    for pat in patterns:
        for fp in sorted(glob.glob(pat)):
            rows = [l.strip().split(",") for l in open(fp)
                    if l.strip() and not l.startswith("labels")]
            if rows:
                return int(rows[-1][1])
    raise SystemExit(f"Could not derive run end timestamp from {directory!r}")


def prom_instant_query(query, at_ts, prom_pod, prom_container):
    encoded = urllib.parse.quote(query, safe="")
    url = (f"http://localhost:9090/api/v1/query?query={encoded}&time={at_ts}")
    out = subprocess.run(
        ["kubectl", "exec", prom_pod, "-c", prom_container, "--",
         "wget", "-qO-", url],
        capture_output=True, text=True, timeout=60,
    )
    if out.returncode != 0:
        sys.stderr.write(out.stderr)
        raise SystemExit(f"Prometheus query failed (rc={out.returncode})")
    doc = json.loads(out.stdout)
    if doc.get("status") != "success":
        raise SystemExit(f"Prometheus returned status={doc.get('status')}: {doc}")
    return doc["data"]["result"]


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--directory", help="Run result directory (to derive --end).")
    ap.add_argument("--end", type=int,
                    help="Run end epoch seconds (overrides --directory).")
    ap.add_argument("--window", type=int, default=DEFAULT_WINDOW,
                    help=f"Rate window in seconds (default {DEFAULT_WINDOW}).")
    ap.add_argument("--label", default="run",
                    help="Human label, used only in the log line.")
    ap.add_argument("--output",
                    help="Output CSV (default: <directory>/latency_histogram_buckets.csv).")
    ap.add_argument("--prom-pod", default=DEFAULT_PROM_POD)
    ap.add_argument("--prom-container", default=DEFAULT_PROM_CONTAINER)
    args = ap.parse_args()

    if args.end is None:
        if not args.directory:
            ap.error("provide --directory or --end")
        args.end = run_end_timestamp(args.directory)

    output = args.output
    if not output:
        if not args.directory:
            ap.error("provide --output when --directory is not given")
        output = os.path.join(args.directory, "latency_histogram_buckets.csv")

    query = f"sum(rate({METRIC}[{args.window}s])) by (le)"
    result = prom_instant_query(query, args.end, args.prom_pod, args.prom_container)
    if not result:
        raise SystemExit(
            "No buckets returned. The run's data may have aged out of Prometheus; "
            "capture right after the run finishes.")

    rows = sorted(((float(x["metric"]["le"]), float(x["value"][1]))
                   for x in result), key=lambda z: z[0])
    with open(output, "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["le_seconds", "cumulative_count"])
        for le, c in rows:
            w.writerow([le, c])

    total = rows[-1][1]
    print(f"[{args.label}] wrote {output}: {len(rows)} buckets, "
          f"total count={total:.1f}, window={args.window}s ending @ {args.end}")


if __name__ == "__main__":
    main()
