#!/usr/bin/env python3
"""Worker CPU against the number of workers (stateful study, paper figure).

One marker per repetition (sum of worker pod cores, mean over 600-1200 s, as
resource_summary.py) and a line through the medians of the repetitions. Runs with a
repetition that failed the SLO test are left out, as --drop-failed in
plot_cost_delay_scatter.py. Colors and markers match Figure stateful-cdp.

Usage: plot_cpu_workers.py --output fig.pdf [--campaign stateful] [--width 3.33]
"""
import argparse
import statistics

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402

import plot_cost_delay_scatter as pcd  # noqa: E402
from resource_summary import run_reps  # noqa: E402

ORDER = ["Flink", "Kafka Streams", "Spark-RTM", "Spark micro-batch"]


def collect(runs):
    """Return {label: [(workers, [cores per rep])]} for runs whose repetitions all passed."""
    out = {}
    for label, directory, workers, _load in runs:
        reps = pcd.find_reps(directory)
        if not reps or any(pcd.rep_failed(directory, r) for r in reps):
            continue
        cores = [r[0] for r in run_reps(directory)]
        if cores:
            out.setdefault(label, []).append((workers, cores))
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--campaign", choices=sorted(pcd.CAMPAIGNS), default="stateful")
    ap.add_argument("--width", type=float, default=3.33)
    ap.add_argument("--height", type=float, default=1.55)
    ap.add_argument("--font-size", type=float, default=7.2)
    ap.add_argument("--marker-scale", type=float, default=0.45)
    ap.add_argument("--ymax", type=float, default=10.0)
    ap.add_argument("--output", required=True)
    args = ap.parse_args()

    plt.rcParams["font.size"] = args.font_size
    data = collect(pcd.CAMPAIGNS[args.campaign][0])
    fig, ax = plt.subplots(figsize=(args.width, args.height))
    for label in ORDER:
        if label not in data:
            continue
        pts = sorted(data[label])
        color = pcd.FRAMEWORK_COLORS[label]
        m = pcd.FRAMEWORK_MARKERS[label]
        area = pcd.MARKER_AREA[m] * args.marker_scale
        xs = [w for w, c in pts for _ in c]
        ys = [v for _w, c in pts for v in c]
        ax.scatter(xs, ys, s=area, marker=m, color=color, alpha=pcd.POINT_ALPHA,
                   edgecolors="white", linewidths=0.5, zorder=3)
        ax.plot([w for w, _c in pts], [statistics.median(c) for _w, c in pts],
                color=color, lw=1.2, zorder=2, marker=m, markersize=0, label=label)
        ax.annotate(label, (pts[-1][0], statistics.median(pts[-1][1])), xytext=(6, 0),
                    textcoords="offset points", va="center", ha="left", color="#333333")
        print(label, " ".join(f"{w}w {statistics.median(c):.1f}" for w, c in pts))
    ax.set_xlim(3.5, 12.4)
    ax.set_xticks(range(4, 13))
    ax.set_ylim(0, args.ymax)
    ax.set_yticks(range(0, int(args.ymax) + 1, 2))
    ax.set_xlabel("Workers $W$")
    ax.set_ylabel("CPU, all workers (cores)")
    ax.grid(axis="y", color="#dddddd", lw=0.5)
    ax.set_axisbelow(True)
    for s in ("top", "right"):
        ax.spines[s].set_visible(False)
    fig.subplots_adjust(left=0.12, right=0.72, bottom=0.25, top=0.96)  # labels at the right
    fig.savefig(args.output)
    if args.output.endswith(".pdf"):
        fig.savefig(args.output[:-4] + ".png", dpi=200)


if __name__ == "__main__":
    main()
