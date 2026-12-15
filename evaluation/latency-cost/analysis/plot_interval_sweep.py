#!/usr/bin/env python3
"""Interval sweep: latency vs. the shared checkpoint/commit interval (2 / 5 / 10 / 30 s).

The interval is Spark's RTM trigger, Flink's checkpoint interval and Kafka Streams'
commit interval (one shared value per run). Each system runs at its provisioning
point at 500k records/s. Two panels share the x-axis: p50 (left) and p99 (right).
A marker is the median of the three repetitions; the whisker spans min to max.
Latency per repetition = last value of the *_latency_pXX_total_<rep>.csv series,
i.e. the rolling 600 s window over the second half of the 1200 s run (the same
definition as plot_cost_delay_scatter.py).

    python3 plot_interval_sweep.py --output fig/interval_sweep.pdf
"""
import argparse
import csv
import glob
import math
import statistics

import matplotlib.pyplot as plt
from matplotlib.ticker import FixedLocator, NullLocator

from plot_style import INK, MUTED, LATENCY_FORMATTER, CEILING_MS, style_axes

from data_paths import STATEFUL  # noqa: E402
R = f"{STATEFUL}/500k"

# (label, workers, colour, marker, {interval_s: folder}) -- colours/markers as in
# plot_cost_delay_scatter.py. Spark's 2 s point is the 2026-11-18 7w run, as in the
# cost-latency figure (the 7w reruns are discussed in the text).
SERIES = [
    ("Flink", 6, "#007BFF", "o", {
        2: f"{R}/shufflebench-6w-flink-stateful-sel1000-ss08192",
        5: f"{R}/shufflebench-6w-flink-stateful-int5s-sel1000-ss08192",
        10: f"{R}/shufflebench-6w-flink-stateful-int10s-sel1000-ss08192",
        30: f"{R}/shufflebench-6w-flink-stateful-int30s-sel1000-ss08192"}),
    ("Kafka Streams", 5, "#28A745", "s", {
        2: f"{R}/shufflebench-5w-kstreams-2t-eos-sel1000-ss08192",
        5: f"{R}/shufflebench-5w-kstreams-2t-eos-int5s-sel1000-ss08192",
        10: f"{R}/shufflebench-5w-kstreams-2t-eos-int10s-sel1000-ss08192",
        30: f"{R}/shufflebench-5w-kstreams-2t-eos-int30s-sel1000-ss08192"}),
    ("Spark-RTM", 7, "#FF8C00", "^", {
        2: f"{R}/shufflebench-7w-spark-rtm-tws-sel1000-ss08192",
        5: f"{R}/shufflebench-7w-spark-rtm-tws-int5s-sel1000-ss08192",
        10: f"{R}/shufflebench-7w-spark-rtm-tws-int10s-sel1000-ss08192",
        30: f"{R}/shufflebench-7w-spark-rtm-tws-int30s-sel1000-ss08192"}),
]
# Main view: exactly-once state for all three (above). Second view
# (--guarantee alos): at-least-once state where the engine allows it; Spark unchanged.
SERIES_ALOS = [
    ("Flink", 6, "#007BFF", "o", {
        2: f"{R}/shufflebench-6w-flink-stateful-alos-sel1000-ss08192",
        5: f"{R}/shufflebench-6w-flink-stateful-alos-int5s-sel1000-ss08192",
        10: f"{R}/shufflebench-6w-flink-stateful-alos-int10s-sel1000-ss08192",
        30: f"{R}/shufflebench-6w-flink-stateful-alos-int30s-sel1000-ss08192"}),
    ("Kafka Streams", 5, "#28A745", "s", {
        2: f"{R}/shufflebench-5w-kstreams-stateful-rdbparity-2t-sel1000-ss08192",
        5: f"{R}/shufflebench-5w-kstreams-2t-int5s-sel1000-ss08192",
        10: f"{R}/shufflebench-5w-kstreams-2t-int10s-sel1000-ss08192",
        30: f"{R}/shufflebench-5w-kstreams-2t-int30s-sel1000-ss08192"}),
    SERIES[2],
]
INTERVALS = [2, 5, 10, 30]


def last_value_ms(path):
    v = None
    with open(path) as f:
        for row in csv.DictReader(f):
            try:
                x = float(row["value"])
            except (ValueError, KeyError):
                continue
            if math.isfinite(x):
                v = x
    return None if v is None else v * 1000.0


def rep_values(folder, pct):
    vals = []
    for rep in (1, 2, 3):
        files = glob.glob(f"{folder}/*_latency_{pct}_total_{rep}.csv")
        if files:
            v = last_value_ms(files[0])
            if v is not None:
                vals.append(min(v, CEILING_MS))
    return vals


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--output", default="interval_sweep.pdf")
    ap.add_argument("--width", type=float, default=3.5)
    ap.add_argument("--height", type=float, default=1.9)
    ap.add_argument("--ymin", type=float, default=8)
    ap.add_argument("--ymax", type=float, default=30000)
    ap.add_argument("--guarantee", choices=["eos", "alos"], default="eos",
                    help="eos (main view, exactly-once state) or alos (second view).")
    args = ap.parse_args()
    series = SERIES if args.guarantee == "eos" else SERIES_ALOS

    fig, axes = plt.subplots(1, 2, figsize=(args.width, args.height), sharex=True)
    offsets = {"Flink": 0.94, "Kafka Streams": 1.0, "Spark-RTM": 1.06}  # dodge on log x
    for ax, pct, title in zip(axes, ("p50", "p99"), ("p50 latency", "p99 latency")):
        style_axes(ax, grid_axis="y")
        for label, w, color, marker, runs in series:
            xs, meds, lo, hi = [], [], [], []
            for iv in INTERVALS:
                vals = rep_values(runs[iv], pct)
                if not vals:
                    print(f"WARN: no {pct} data for {label} at {iv} s ({runs[iv]})")
                    continue
                m = statistics.median(vals)
                xs.append(iv * offsets[label]); meds.append(m)
                lo.append(m - min(vals)); hi.append(max(vals) - m)
                print(f"{pct} {label:13s} {iv:>2d} s  median {m:7.1f} ms  reps "
                      + ", ".join(f"{v:.0f}" for v in vals))
            ax.plot(xs, meds, color=color, lw=1.5, zorder=3)
            ax.errorbar(xs, meds, yerr=[lo, hi], fmt="none", ecolor=color, elinewidth=1,
                        capsize=2, zorder=3)
            ax.scatter(xs, meds, marker=marker, s=28, color=color, edgecolor="white",
                       linewidth=0.8, zorder=4, label=f"{label} ({w}w)")
            # Medians at the histogram ceiling are lower bounds: mark them with an arrow.
            for x, m in zip(xs, meds):
                if m >= 0.99 * CEILING_MS:
                    ax.annotate("", xy=(x, m * 1.45), xytext=(x, m * 1.05),
                                arrowprops=dict(arrowstyle="->", color=color, lw=1), zorder=5)
        ax.set_xscale("log")
        ax.set_yscale("log")
        ax.set_ylim(args.ymin, args.ymax)
        ax.yaxis.set_major_formatter(LATENCY_FORMATTER)
        ax.xaxis.set_major_locator(FixedLocator(INTERVALS))
        ax.xaxis.set_minor_locator(NullLocator())
        ax.set_xticklabels([f"{i} s" for i in INTERVALS])
        ax.set_xlim(1.6, 38)
        ax.set_title(title, fontsize=8, color=INK, pad=3)
        ax.tick_params(labelsize=7)
    axes[0].set_ylabel("latency", fontsize=8, color=INK)
    fig.supxlabel("checkpoint / commit interval (Spark RTM trigger)", fontsize=8,
                  color=INK, y=0.0)
    handles, labels = axes[0].get_legend_handles_labels()
    fig.legend(handles, labels, loc="upper center", ncol=3, frameon=False, fontsize=7,
               bbox_to_anchor=(0.5, 1.0), handletextpad=0.2, columnspacing=0.8,
               labelcolor=MUTED)
    fig.subplots_adjust(left=0.17, right=0.98, bottom=0.2, top=0.8, wspace=0.35)
    fig.savefig(args.output, bbox_inches="tight")
    print(f"Wrote {args.output}")


if __name__ == "__main__":
    main()
