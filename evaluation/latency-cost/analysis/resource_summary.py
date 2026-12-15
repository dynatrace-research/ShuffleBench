#!/usr/bin/env python3
"""Per-repetition resource summary of fetched runs (paper Tables 3-5).

For every run folder given, reads the per-series dumps in
results-extra/<run>/load*_rep*/ and prints, per repetition, the mean over the
second half of the 1200 s execution (600-1200 s, as the latency window) of:
  - SUT cores: sum over worker pods of pod_cpu_sut_cores
  - broker CPU: mean node CPU % of the Kafka nodes, and the equivalent cores
    (x 8 vCPU per m6in.2xlarge x number of broker nodes)
  - broker network rx/tx in MB/s (sum over broker nodes)

Usage: resource_summary.py <run-folder> [<run-folder> ...] [--brief]
  --brief  one line per run: SUT cores and broker cores per repetition
"""
import csv
import glob
import os
import statistics as st
import sys


def series(path, lo=600, hi=1200):
    rows = [r for r in open(path) if not r.startswith("#")]
    rd = csv.reader(rows)
    hdr = next(rd)
    data = list(rd)
    out = []
    for i in range(0, len(hdr), 3):
        vals = []
        for r in data:
            try:
                t, v = float(r[i]), float(r[i + 2])
            except (ValueError, IndexError):
                continue
            if lo <= t <= hi:
                vals.append(v)
        if vals:
            out.append(st.mean(vals))
    return out


def run_reps(run):
    for rp in sorted(glob.glob(f"{run}/results-extra/*/load*_rep*")):
        cpu = series(f"{rp}/pod_cpu_sut_cores.csv")
        kpct = series(f"{rp}/node_cpu_kafka_pct.csv")
        krx = series(f"{rp}/node_network_rx_kafka_bps.csv")
        ktx = series(f"{rp}/node_network_tx_kafka_bps.csv")
        yield (sum(cpu), len(cpu), st.mean(kpct), len(kpct), sum(krx) / 1e6, sum(ktx) / 1e6)


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    brief = "--brief" in sys.argv
    for run in args:
        name = os.path.basename(run.rstrip("/")).replace("shufflebench-", "")
        name = name.replace("-sel1000-ss08192", "").replace("-sel1000-ss00032", "")
        reps = list(run_reps(run))
        if brief:
            sut = " ".join(f"{r[0]:.2f}" for r in reps)
            brk = " ".join(f"{r[2] / 100 * 8 * r[3]:.2f}" for r in reps)
            print(f"{name:40} SUT cores: {sut:22} broker cores: {brk}")
            continue
        for r in reps:
            print(f"{name:40} SUT cores={r[0]:5.2f} ({r[1]} pods)  broker CPU={r[2]:5.1f}% "
                  f"avg of {r[3]} (= {r[2] / 100 * 8 * r[3]:4.2f} cores)  broker net "
                  f"rx={r[4]:6.0f} MB/s tx={r[5]:6.0f} MB/s")


if __name__ == "__main__":
    main()
