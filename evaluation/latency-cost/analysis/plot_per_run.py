#!/usr/bin/env python3
"""Per-execution grid: performance and infrastructure over time, one column per repetition.

One figure per run folder (one system, one worker count, one load). Rows, sharing the time axis
(seconds since the repetition started; the 600-1200 s measurement window is shaded):
  1. input and output throughput (records/s)
  2. latency p50 and p99 over 10 s windows (log scale; the histogram ceiling of 10 s is marked)
  3. consumer lag of the input topic, plus the intermediate topic where the system has one
  4. worker CPU (cores, summed over all worker pods)
  5. CPU throttling of the worker pods (mean fraction of throttled periods)
  6. worker memory (GiB, mean per worker node)
  7. worker network (MB/s, summed over worker nodes, RX and TX)
  8. broker network (MB/s, summed over broker nodes, RX and TX)
  9. broker CPU (cores, summed over broker nodes)
Each column title gives the SLO-test verdict and the values the paper reports for that repetition:
p50/p99 over the last 600 s (as plot_cost_delay_scatter.steady_state_stats), worker and broker cores
over 600-1200 s (as resource_summary.py), and the startup drain time (as drain_time.py).

Usage:
  plot_per_run.py <run-folder> [<run-folder> ...] --out-dir DIR [--format pdf|png]
                  [--broker-vcpus 8] [--index index.md]
"""
import argparse
import csv
import glob
import math
import os
import re
import statistics
from collections import defaultdict

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402
from matplotlib.ticker import FuncFormatter  # noqa: E402

import plot_cost_delay_scatter as pcd  # noqa: E402
from drain_time import drain, read_lag  # noqa: E402

WINDOW = (600, 1200)
CEILING_S = 10.0
C = {"in": "#2563eb", "out": "#ea580c", "p50": "#2563eb", "p99": "#dc2626", "lag": "#7c3aed",
     "lag2": "#a3a3a3", "cpu": "#059669", "thr": "#b45309", "mem": "#0891b2", "rx": "#2563eb",
     "tx": "#ea580c", "bcpu": "#4b5563"}


def read_simple(path):
    """[(unix ts, value)] from a labels,timestamp,value CSV (one series)."""
    out = []
    with open(path, newline="") as f:
        rd = csv.reader(f)
        next(rd, None)
        for row in rd:
            try:
                v = float(row[2])
                out.append((int(float(row[1])), v))
            except (ValueError, IndexError):
                continue
    return out


def read_wide(path):
    """{unix ts: [value per series]} from a per-series dump (time_s, timestamp, value triples)."""
    by_ts = defaultdict(list)
    if not os.path.exists(path):
        return by_ts
    with open(path) as f:
        lines = [ln for ln in f if not ln.startswith("#")]
    rd = csv.reader(lines)
    header = next(rd, [])
    for row in rd:
        for i in range(0, len(header), 3):
            try:
                ts, v = int(float(row[i + 1])), float(row[i + 2])
            except (ValueError, IndexError):
                continue
            if math.isfinite(v):
                by_ts[ts].append(v)
    return by_ts


def agg(by_ts, start, how):
    pts = sorted(by_ts.items())
    f = {"sum": sum, "mean": statistics.mean}[how]
    return [t - start for t, _ in pts], [f(v) for _, v in pts]


def rep_windows(folder):
    """{rep: (start_epoch, end_epoch, metrics dir)} from results-extra/*/experiments.txt."""
    out = {}
    for exp in glob.glob(os.path.join(folder, "results-extra", "*", "experiments.txt")):
        base = os.path.dirname(exp)
        for line in open(exp):
            if line.startswith("#") or not line.strip():
                continue
            load, res, rep, t0, t1 = line.split()[:5]
            out[int(rep)] = (int(t0), int(t1), os.path.join(base, f"load{load}_res{res}_rep{rep}"))
    return out


def metric_file(folder, metric, rep):
    files = glob.glob(os.path.join(folder, f"exp0_*_generic_{metric}_{rep}.csv"))
    return sorted(files)[0] if files else None


def window_mean(ts, vs):
    w = [v for t, v in zip(ts, vs) if WINDOW[0] <= t <= WINDOW[1]]
    return statistics.mean(w) if w else float("nan")


def plot_run(folder, out_dir, fmt, broker_vcpus):
    name = os.path.basename(folder.rstrip("/"))
    reps = rep_windows(folder)
    if not reps:
        print(f"skip {name}: no results-extra/experiments.txt")
        return None
    rep_ids = sorted(reps)
    rows = ["Throughput\n(records/s)", "Latency\n(10 s windows)", "Consumer lag\n(records)",
            "Worker CPU\n(cores, all)", "Worker CPU\nthrottled", "Worker memory\n(GiB/node)",
            "Worker net.\n(MB/s, all)", "Broker net.\n(MB/s, all)", "Broker CPU\n(cores, all)"]
    fig, axes = plt.subplots(len(rows), len(rep_ids), figsize=(4.2 * len(rep_ids), 1.55 * len(rows)),
                             sharex=True, sharey="row", squeeze=False)
    summary = []
    for c, rep in enumerate(rep_ids):
        t0, _t1, mdir = reps[rep]
        ax = axes[:, c]

        def simple(metric, scale=1.0):
            p = metric_file(folder, metric, rep)
            s = read_simple(p) if p else []
            return [t - t0 for t, _ in s], [v * scale for _, v in s]

        # 1 throughput
        for m, col, lab in (("input_throughput", C["in"], "input"), ("output_throughput", C["out"], "output")):
            x, y = simple(m)
            ax[0].plot(x, y, color=col, lw=1, label=lab)
        # 2 latency (seconds in the files)
        for m, col, lab in (("latency_p50", C["p50"], "p50"), ("latency_p99", C["p99"], "p99")):
            x, y = simple(m)
            pos = [(a, b) for a, b in zip(x, y) if b > 0]
            ax[1].plot([a for a, _ in pos], [b for _, b in pos], color=col, lw=1, label=lab)
        ax[1].axhline(CEILING_S, color="#737373", lw=0.8, ls=":")
        ax[1].set_yscale("log")
        ax[1].set_ylim(0.001, 20)
        # 3 lag
        lag_path = metric_file(folder, "consumer_lag", rep)
        lag = read_lag(lag_path) if lag_path else []
        x, y = simple("consumer_lag")
        ax[2].plot(x, y, color=C["lag"], lw=1, label="input topic")
        x2, y2 = simple("lagTrend_shuffle")
        if y2 and max(y2) > 0:
            ax[2].plot(x2, y2, color=C["lag2"], lw=1, label="intermediate topic")
        # 4-9 infrastructure
        tc, vc = agg(read_wide(os.path.join(mdir, "pod_cpu_sut_cores.csv")), t0, "sum")
        ax[3].plot(tc, vc, color=C["cpu"], lw=1)
        tt, vt = agg(read_wide(os.path.join(mdir, "pod_cpu_throttled_sut_ratio.csv")), t0, "mean")
        ax[4].plot(tt, vt, color=C["thr"], lw=1)
        tm, vm = agg(read_wide(os.path.join(mdir, "node_memory_sut_bytes.csv")), t0, "mean")
        ax[5].plot(tm, [v / 2**30 for v in vm], color=C["mem"], lw=1)
        for r, role in ((6, "sut"), (7, "kafka")):
            for d, col in (("rx", C["rx"]), ("tx", C["tx"])):
                tn, vn = agg(read_wide(os.path.join(mdir, f"node_network_{d}_{role}_bps.csv")), t0, "sum")
                ax[r].plot(tn, [v / 1e6 for v in vn], color=col, lw=1, label=d.upper())
        kp = read_wide(os.path.join(mdir, "node_cpu_kafka_pct.csv"))
        tb, vb = agg({t: [p / 100 * broker_vcpus for p in v] for t, v in kp.items()}, t0, "sum")
        ax[8].plot(tb, vb, color=C["bcpu"], lw=1)

        # column title: the numbers the paper uses for this repetition
        st = pcd.steady_state_stats(folder, rep, tags=("p50", "p99")) or {}
        failed = pcd.rep_failed(folder, rep)
        dr = drain(lag, 300, WINDOW, 2.0, 100_000) if lag else None
        drain_s = "" if not dr or dr[3] is None else f"{dr[3]} s"
        cores, bcores = window_mean(tc, vc), window_mean(tb, vb)
        ms = lambda v: "n/a" if v is None else (f"\u2265{CEILING_S:g} s" if v >= CEILING_S * 1000 - 1 else f"{v:.0f} ms")  # noqa: E731
        title = (f"Rep {rep}: SLO test {'FAILED' if failed else 'passed'}\n"
                 f"p50 {ms(st.get('p50'))}, p99 {ms(st.get('p99'))} (600 s window)\n"
                 f"workers {cores:.1f} cores, brokers {bcores:.1f}; drain {drain_s or 'n/a'}")
        ax[0].set_title(title, fontsize=8.5, color="#b91c1c" if failed else "#111827")
        summary.append((rep, failed, st.get("p50"), st.get("p99"), cores, bcores, drain_s))
        for a in ax:
            a.axvspan(*WINDOW, color="#e5e7eb", zorder=0, lw=0)
            a.grid(axis="y", color="#e5e7eb", lw=0.5)
            a.set_xlim(0, 1200)
            for s in ("top", "right"):
                a.spines[s].set_visible(False)
        ax[-1].set_xlabel("Seconds since start")
    for r, lab in enumerate(rows):
        axes[r, 0].set_ylabel(lab, fontsize=8.5)
    big = FuncFormatter(lambda v, _: f"{v / 1e6:g}M" if abs(v) >= 1e6 else (f"{v / 1e3:g}k" if abs(v) >= 1e3 else f"{v:g}"))
    for r in (0, 2):
        axes[r, 0].yaxis.set_major_formatter(big)
    axes[1, 0].yaxis.set_major_formatter(FuncFormatter(lambda v, _: f"{v * 1000:g} ms" if v < 1 else f"{v:g} s"))
    for r in (0, 1, 2, 6, 7):
        axes[r, -1].legend(loc="upper right", fontsize=7, frameon=False)
    for r in (3, 8):
        axes[r, 0].set_ylim(bottom=0)
    axes[4, 0].set_ylim(0, 1)
    fig.suptitle(f"{name}   (shaded: 600-1200 s measurement window)", fontsize=11)
    fig.tight_layout(rect=(0, 0, 1, 0.985))
    os.makedirs(out_dir, exist_ok=True)
    path = os.path.join(out_dir, f"{name}.{fmt}")
    fig.savefig(path, dpi=130 if fmt == "png" else None)
    plt.close(fig)
    print(f"wrote {path}")
    return name, path, summary


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("runs", nargs="+")
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--format", choices=("pdf", "png"), default="pdf")
    ap.add_argument("--broker-vcpus", type=int, default=8, help="vCPUs per broker node (m6in.2xlarge: 8)")
    ap.add_argument("--index", help="also write a Markdown index of the figures to this file")
    args = ap.parse_args()
    done = [r for r in (plot_run(f, args.out_dir, args.format, args.broker_vcpus) for f in sorted(args.runs)) if r]
    if args.index:
        with open(args.index, "w") as f:
            f.write("| Run | Rep | SLO test | p50 (ms) | p99 (ms) | Worker cores | Broker cores | Drain |\n")
            f.write("|---|---|---|---|---|---|---|---|\n")
            for name, path, summary in done:
                rel = os.path.relpath(path, os.path.dirname(os.path.abspath(args.index)))
                for rep, failed, p50, p99, cores, bcores, drain_s in summary:
                    fmt = lambda v: "" if v is None or v != v else f"{v:.0f}"  # noqa: E731
                    f.write(f"| [{name}]({rel}) | {rep} | {'failed' if failed else 'passed'} | {fmt(p50)} | "
                            f"{fmt(p99)} | {cores:.1f} | {bcores:.1f} | {drain_s} |\n")


if __name__ == "__main__":
    main()
