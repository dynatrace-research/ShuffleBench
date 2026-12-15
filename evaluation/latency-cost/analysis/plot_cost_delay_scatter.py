#!/usr/bin/env python3
"""
Cost--delay scatter: worker count (cost) vs. tail latency (p99), single panel.

Each framework/load run is a single dot at (worker count, steady-state p99),
using the SECOND HALF of the reported repetition (repetition 1, the value in
tab:cost-delay). Both loads (1M and 2M) share one plot area: colour encodes the
framework, marker shape encodes the load. Optional error bars show the
window-to-window spread (p25--p75) of the per-window p99 during the steady-state
window -- i.e. how stable the tail is, NOT a confidence interval or a latency
distribution. The gray hyperbolas are iso-cost-delay curves (workers x latency =
--cdp-anchor, doubling per level; solid at the bottom, looser and lighter going up), so a
dot above a curve has a higher cost-delay product.

Usage:
  python plot_cost_delay_scatter.py --output cost_delay_scatter.pdf
  python plot_cost_delay_scatter.py --no-error-bars --output cd.pdf
  python plot_cost_delay_scatter.py --metric p50 --output cd_p50.pdf
"""

import argparse
import bisect
import glob
import math
import os
import re
import sys
import statistics

import matplotlib.pyplot as plt
from matplotlib.colors import to_rgba
from matplotlib.ticker import FuncFormatter, MaxNLocator
 
from stabilization_time import find_latency_file, load_series
from capacity import rep_failed
from plot_style import (
    CEILING_MS, FAIL, FAIL_KEY,
    INK, MUTED, SURFACE, LATENCY_FORMATTER, CDP_ZORDER, fmt_cdp, draw_box, draw_rep_dots, style_axes,
)
from steady_state_latency import SECOND_HALF_FRACTION, REPORTED_REP

from data_paths import STATEFUL as RESULTS, STATELESS as STATELESS43_RESULTS  # noqa: E402

# (label, directory, workers, load)
PAPER_RUNS = [
    # Flink on image g76f54b74-nojar. 4w and 5w failed; --drop-failed leaves them out.
    ("Flink", f"{RESULTS}/500k/shufflebench-4w-flink-stateful-sel1000-ss08192", 4, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-5w-flink-stateful-sel1000-ss08192", 5, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-6w-flink-stateful-sel1000-ss08192", 6, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-7w-flink-stateful-sel1000-ss08192", 7, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-8w-flink-stateful-sel1000-ss08192", 8, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-9w-flink-stateful-sel1000-ss08192", 9, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-10w-flink-stateful-sel1000-ss08192", 10, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-11w-flink-stateful-sel1000-ss08192", 11, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-12w-flink-stateful-sel1000-ss08192", 12, "500k"),
    # Spark-RTM = native stateful RTM on Spark 4.3 (spark-rtm-tws, image spark4.3.0-v5).
    # 6w failed the SLO test (repetition 1 started cleanly; a genuine SLO-test fail).
    # 7w: the 2026-11-18 run. Three reruns exist (-rerun, -rerun2, -rerun3): p50 >= 10 s
    # (startup backlog never drained), ~266 ms and ~213 ms; report the spread in the text.
    ("Spark-RTM", f"{RESULTS}/500k/shufflebench-6w-spark-rtm-tws-sel1000-ss08192", 6, "500k"),
    ("Spark-RTM", f"{RESULTS}/500k/shufflebench-7w-spark-rtm-tws-sel1000-ss08192", 7, "500k"),
    ("Spark-RTM", f"{RESULTS}/500k/shufflebench-8w-spark-rtm-tws-sel1000-ss08192", 8, "500k"),
    ("Spark-RTM", f"{RESULTS}/500k/shufflebench-9w-spark-rtm-tws-sel1000-ss08192", 9, "500k"),
    ("Spark-RTM", f"{RESULTS}/500k/shufflebench-10w-spark-rtm-tws-sel1000-ss08192", 10, "500k"),
    ("Spark-RTM", f"{RESULTS}/500k/shufflebench-11w-spark-rtm-tws-sel1000-ss08192", 11, "500k"),
    ("Spark-RTM", f"{RESULTS}/500k/shufflebench-12w-spark-rtm-tws-sel1000-ss08192", 12, "500k"),
    # Spark micro-batch (spark-mb-tws, 200 ms trigger, image spark4.3.0-v5). 4w failed.
    ("Spark micro-batch", f"{RESULTS}/500k/shufflebench-4w-spark-mb-tws-sel1000-ss08192", 4, "500k"),
    ("Spark micro-batch", f"{RESULTS}/500k/shufflebench-5w-spark-mb-tws-sel1000-ss08192", 5, "500k"),
    ("Spark micro-batch", f"{RESULTS}/500k/shufflebench-6w-spark-mb-tws-sel1000-ss08192", 6, "500k"),
    ("Spark micro-batch", f"{RESULTS}/500k/shufflebench-7w-spark-mb-tws-sel1000-ss08192", 7, "500k"),
    ("Spark micro-batch", f"{RESULTS}/500k/shufflebench-8w-spark-mb-tws-sel1000-ss08192", 8, "500k"),
    ("Spark micro-batch", f"{RESULTS}/500k/shufflebench-9w-spark-mb-tws-sel1000-ss08192", 9, "500k"),
    ("Spark micro-batch", f"{RESULTS}/500k/shufflebench-10w-spark-mb-tws-sel1000-ss08192", 10, "500k"),
    ("Spark micro-batch", f"{RESULTS}/500k/shufflebench-11w-spark-mb-tws-sel1000-ss08192", 11, "500k"),
    ("Spark micro-batch", f"{RESULTS}/500k/shufflebench-12w-spark-mb-tws-sel1000-ss08192", 12, "500k"),
    # Design (c) prototype (Spark 4.1.1), replaced by spark-rtm-tws above:
    # ("Spark-RTM", f"{RESULTS}/500k/shufflebench-4w-spark-rtm-shuffle-rocksdb-sel1000-ss08192", 4, "500k"),
    # ("Spark-RTM", f"{RESULTS}/500k/shufflebench-5w-spark-rtm-shuffle-rocksdb-sel1000-ss08192", 5, "500k"),
    # ("Spark-RTM", f"{RESULTS}/500k/shufflebench-6w-spark-rtm-shuffle-rocksdb-sel1000-ss08192", 6, "500k"),
    # ("Spark-RTM", f"{RESULTS}/500k/shufflebench-7w-spark-rtm-shuffle-rocksdb-sel1000-ss08192", 7, "500k"),
    # ("Spark-RTM", f"{RESULTS}/500k/shufflebench-8w-spark-rtm-shuffle-rocksdb-sel1000-ss08192", 8, "500k"),
    # ("Spark-RTM", f"{RESULTS}/500k/shufflebench-9w-spark-rtm-shuffle-rocksdb-sel1000-ss08192", 9, "500k"),
    # Kafka Streams, main view = exactly-once state (exactly_once_v2);
    # its at-least-once runs are in KSTREAMS_ALOS_RUNS (second view).
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-4w-kstreams-2t-eos-sel1000-ss08192", 4, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-5w-kstreams-2t-eos-sel1000-ss08192", 5, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-6w-kstreams-2t-eos-sel1000-ss08192", 6, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-7w-kstreams-2t-eos-sel1000-ss08192", 7, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-8w-kstreams-2t-eos-sel1000-ss08192", 8, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-9w-kstreams-2t-eos-sel1000-ss08192", 9, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-10w-kstreams-2t-eos-sel1000-ss08192", 10, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-11w-kstreams-2t-eos-sel1000-ss08192", 11, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-12w-kstreams-2t-eos-sel1000-ss08192", 12, "500k"),
    # Previous Kafka Streams data (RocksDB defaults, 1 stream thread), replaced above:
    # ("Kafka Streams", f"{RESULTS}/500k/shufflebench-7w-kstreams-stateful-sel1000-ss08192", 7, "500k"),
    # ("Kafka Streams", f"{RESULTS}/500k/shufflebench-8w-kstreams-stateful-sel1000-ss08192", 8, "500k"),
    # ("Kafka Streams", f"{RESULTS}/500k/shufflebench-9w-kstreams-stateful-sel1000-ss08192", 9, "500k"),
    # ("Kafka Streams", f"{RESULTS}/500k/shufflebench-10w-kstreams-stateful-sel1000-ss08192", 10, "500k"),
    # ("Kafka Streams", f"{RESULTS}/500k/shufflebench-11w-kstreams-stateful-sel1000-ss08192", 11, "500k"),
    # ("Kafka Streams", f"{RESULTS}/500k/shufflebench-12w-kstreams-stateful-sel1000-ss08192", 12, "500k"),

]

# Stateless (filter) study on Spark 4.3 (stateless study):
# the `-f10m` runs (4.1.1 consumer fetch sizes for all three systems). Same harness and
# file layout as the stateful study, so the same windowing. Collected from the folders,
# failed runs included (--drop-failed leaves them out); partial runs live in _partial/.
STATELESS43_LABELS = [("flink-filter", "Flink"), ("kstreams-filter", "Kafka Streams"),
                      ("spark-rtm-filter", "Spark-RTM"), ("spark-mb-filter", "Spark micro-batch")]


def _stateless43_runs():
    runs = []
    for load in ("1M", "2M"):
        for d in sorted(glob.glob(f"{STATELESS43_RESULTS}/{load}/shufflebench-*-f10m-sel1000-ss00032")):
            m = re.match(r"shufflebench-(\d+)w-(.+)-(1m|2m)-f10m-", os.path.basename(d))
            label = next((l for prefix, l in STATELESS43_LABELS if m and m.group(2) == prefix), None)
            if label:
                runs.append((label, d, int(m.group(1)), load))
    return runs


# Second view: at-least-once state where the engine allows it.
KSTREAMS_ALOS_RUNS = [
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-4w-kstreams-stateful-rdbparity-2t-sel1000-ss08192", 4, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-5w-kstreams-stateful-rdbparity-2t-sel1000-ss08192", 5, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-6w-kstreams-stateful-rdbparity-2t-sel1000-ss08192", 6, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-7w-kstreams-stateful-rdbparity-2t-sel1000-ss08192", 7, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-8w-kstreams-stateful-rdbparity-2t-sel1000-ss08192", 8, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-9w-kstreams-stateful-rdbparity-2t-sel1000-ss08192", 9, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-10w-kstreams-stateful-rdbparity-2t-sel1000-ss08192", 10, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-11w-kstreams-stateful-rdbparity-2t-sel1000-ss08192", 11, "500k"),
    ("Kafka Streams", f"{RESULTS}/500k/shufflebench-12w-kstreams-stateful-rdbparity-2t-sel1000-ss08192", 12, "500k"),
]
FLINK_ALOS_RUNS = [
    ("Flink", f"{RESULTS}/500k/shufflebench-4w-flink-stateful-alos-sel1000-ss08192", 4, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-5w-flink-stateful-alos-sel1000-ss08192", 5, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-6w-flink-stateful-alos-sel1000-ss08192", 6, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-7w-flink-stateful-alos-sel1000-ss08192", 7, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-8w-flink-stateful-alos-sel1000-ss08192", 8, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-9w-flink-stateful-alos-sel1000-ss08192", 9, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-10w-flink-stateful-alos-sel1000-ss08192", 10, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-11w-flink-stateful-alos-sel1000-ss08192", 11, "500k"),
    ("Flink", f"{RESULTS}/500k/shufflebench-12w-flink-stateful-alos-sel1000-ss08192", 12, "500k"),
]
# Spark only offers exactly-once state, so the at-least-once view has Flink and Kafka Streams only.
PAPER_RUNS_ALOS = FLINK_ALOS_RUNS + KSTREAMS_ALOS_RUNS


CAMPAIGNS = {"stateful": (PAPER_RUNS, "the second half of a 1200 s execution"),
             "stateful-alos": (PAPER_RUNS_ALOS, "the second half of a 1200 s execution"),
             "stateless43": (_stateless43_runs(), "the second half of a 1200 s execution")}
# Points-only mode, stateless: 1M hollow, 2M filled.
HOLLOW_LOADS = {"1M"}

BOX_WIDTH = 0.26
REP_BOX_WIDTH = 0.10
REP_BOX_SLOT = 0.125  # x spacing between per-repetition boxes
REP_RUN_GAP = 0.12    # extra gap between runs sharing a worker count
BOX_SLOT = 0.34  # x spacing between side-by-side runs sharing a worker count

FRAMEWORK_COLORS = {
    "Flink": "#007BFF",
    "Kafka Streams": "#28A745",
    "Spark-RTM": "#FF8C00",
    "Spark-RTM2": "#FF8C00",
    "Spark micro-batch": "#17A2B8",  # same teal as the Spark-arms box plot
}

# Iso-CDP (cost-delay product = workers x latency in ms) reference lines. The anchor is the
# BOTTOM line (lowest, i.e. best, CDP); each level above doubles the value. The lines
# loosen and lighten as the CDP gets more expensive, like a gradient made of strokes.
DEFAULT_CDP_ANCHOR = 500.0
DEFAULT_CDP_LEVELS = 6
CDP_LINE_LADDER = [  # (line style, gray) from the anchor upwards
    ("-", "#7F858D"),
    ((0, (7, 1.5)), "#8E949B"),
    ((0, (5, 3)), "#9CA2A9"),
    ((0, (1.5, 3)), "#A9AEB5"),
    ((0, (1, 5)), "#B4B9BF"),
    ((0, (1, 8)), "#BDC2C8"),
]


def cdp_levels(anchor, n=DEFAULT_CDP_LEVELS):
    """[(CDP value, line style, gray)] from the anchor (bottom) up, doubling each level."""
    return [(anchor * 2 ** i, *CDP_LINE_LADDER[min(i, len(CDP_LINE_LADDER) - 1)])
            for i in range(n)]


def cdp_label(value):
    """Label for an iso-CDP line: its actual CDP value."""
    return f"CDP {fmt_cdp(value)}"


# Pareto front over (workers, latency): a configuration is a system at a worker
# count whose repetitions all passed the SLO test, its latency the median over
# repetitions. The front is the strict one (PARETO_MIN_GAIN = 0); a positive value
# makes a configuration with more workers join only if it lowers latency by at least
# that fraction (multiplicative epsilon-dominance). Every front point is labelled
# with its latency; its marker colour and shape name the system.
PARETO_MIN_GAIN = 0.0
# With a front drawn, repetitions of configurations off the front are faded.
DIM_ALPHA = 0.32
DIM_EDGE = "none"  # faded repetitions have no outline


# Upper bounds (ms) of the latency exporter's histogram buckets (Micrometer percentile
# histogram, 1 ms to 10 s; identical in every run's latency_histogram_buckets.csv).
# Percentiles are interpolated linearly inside a bucket, so two values in the same
# bucket are not distinguishable.
BUCKET_BOUNDS_MS = [
    1, 1.048576, 1.398101, 1.747626, 2.097151, 2.446676, 2.796201, 3.145726, 3.495251,
    3.844776, 4.194304, 5.592405, 6.990506, 8.388607, 9.786708, 11.184809, 12.58291,
    13.981011, 15.379112, 16.777216, 22.369621, 27.962026, 33.554431, 39.146836, 44.739241,
    50.331646, 55.924051, 61.516456, 67.108864, 89.478485, 111.848106, 134.217727,
    156.587348, 178.956969, 201.32659, 223.696211, 246.065832, 268.435456, 357.913941,
    447.392426, 536.870911, 626.349396, 715.827881, 805.306366, 894.784851, 984.263336,
    1073.741824, 1431.655765, 1789.569706, 2147.483647, 2505.397588, 2863.311529,
    3221.225470, 3579.139411, 3937.053352, 4294.967296, 5726.623061, 7158.278826,
    8589.934591, 10000.0]


def latency_bucket(lat_ms):
    """Index of the histogram bucket (lower, upper] that contains lat_ms."""
    return bisect.bisect_left(BUCKET_BOUNDS_MS, lat_ms - 1e-9)


def pareto_front(configs, min_gain=PARETO_MIN_GAIN, rule="bucket"):
    """[(label, workers, latency_ms)] -> the Pareto-optimal subset, by workers.

    rule "bucket" (paper): a configuration with more workers joins only if its latency
    lies in a lower histogram bucket than the last front point's, i.e. it is lower by
    more than the measurement resolution. rule "strict": any lower latency (with the
    optional multiplicative min_gain).
    """
    best_at = {}
    for label, workers, lat in configs:
        if workers not in best_at or lat < best_at[workers][2]:
            best_at[workers] = (label, workers, lat)
    front = []
    for workers in sorted(best_at):
        cand = best_at[workers]
        if not front:
            front.append(cand)
        elif rule == "bucket":
            if latency_bucket(cand[2]) < latency_bucket(front[-1][2]):
                front.append(cand)
        elif cand[2] < front[-1][2] * (1.0 - min_gain):
            front.append(cand)
    return front


def draw_pareto(ax, front, fontsize=7.5, x_right=None, place=None, decimals=None):
    """Staircase through the front and a label at each of its points."""
    if not front:
        return
    xs = [w for _l, w, _y in front]
    ys = [y for _l, _w, y in front]
    if x_right is not None:  # the last level holds for any larger worker count
        xs, ys = xs + [x_right], ys + [ys[-1]]
    ax.step(xs, ys, where="post", color=INK, linewidth=1.1, zorder=3.5)
    if place == "none":  # staircase only; the values are in a table
        return
    labelled = []
    for _label, workers, lat in front:
        ms = (f"{lat:.{decimals}f} ms" if decimals is not None
              else f"{lat:.0f} ms" if lat >= 10 else f"{lat:.1f} ms")
        # Left of the point, or below it when the previous label is so close (next
        # worker count, less than 1.5x the latency) that the two would touch.
        # place="above"/"below" forces the position (narrow panels).
        prev = labelled[-1] if labelled else None
        crowded = prev is not None and workers - prev[1] <= 1 and prev[2] < 1.5 * lat
        labelled.append((_label, workers, lat))
        pos = place or ("below" if crowded else "left")
        xytext, ha, va = {"left": ((-10, 0), "right", "center"),
                          "below": ((0, -10), "center", "top"),
                          "above": ((0, 10), "center", "bottom"),
                          "above-left": ((-5, 2), "right", "bottom"),
                          # Rotated 45 degrees, running down-left from the point: that
                          # corner is free, since the staircase leaves the point to the
                          # right and arrives from above, and a marker there would
                          # dominate the front point.
                          "diagonal": ((-5, -5), "right", "center")}[pos]
        ax.annotate(ms, (workers, lat), xytext=xytext, textcoords="offset points",
                    ha=ha, va=va, fontsize=fontsize, color=INK, zorder=6,
                    rotation=45 if pos == "diagonal" else 0, rotation_mode="anchor")


def front_mask(values, on_front):
    """Per repetition: True only for the median repetition of a front configuration."""
    if not on_front:
        return [False] * len(values)
    med = statistics.median(values)
    i = min(range(len(values)), key=lambda k: abs(values[k] - med))
    return [k == i for k in range(len(values))]


# Marker shape per framework (used by --p99-only).
FRAMEWORK_MARKERS = {
    "Flink": "o",
    "Kafka Streams": "s",
    "Spark-RTM": "^",
    "Spark micro-batch": "D",
}

# Marker area (pt^2) per shape: a triangle looks smaller than a circle of the same
# area (especially with the white ring), so it gets a bit more.
MARKER_AREA = {"o": 70, "s": 55, "^": 80, "D": 45}
POINT_ALPHA = 0.4  # fill opacity of --only / --p99-only dots, so overlaps stay visible

# Marker shape per load level.
LOAD_MARKERS = {"500k": "o", "1M": "s"}


def second_half_samples(directory, percentile, rep, fraction=SECOND_HALF_FRACTION):
    """Return the second-half latency samples (in ms) for one repetition."""
    filepath = find_latency_file(directory, percentile, rep)
    if filepath is None:
        return []
    values, _ts, _dt, _off = load_series(filepath)
    clean = [v for v in values if not math.isnan(v)]
    if not clean:
        return []
    cut = int(len(clean) * (1.0 - fraction))
    return [v * 1000.0 for v in clean[cut:]]


def reported_rep_stats(directory, percentile, fraction=SECOND_HALF_FRACTION, rep=REPORTED_REP):
    """Steady-state stats for the reported repetition's per-window percentile.

    Returns (median_ms, p25_ms, p75_ms), or None if unavailable. The p25/p75 are
    the window-to-window spread of the per-window percentile (dispersion of the
    tail over time), NOT quantiles of raw record latencies.
    """
    samples = second_half_samples(directory, percentile, rep, fraction)
    if not samples:
        return None
    qs = statistics.quantiles(samples, n=4) if len(samples) >= 2 else [samples[0]] * 3
    return statistics.median(samples), qs[0], qs[2]


ALL_TAGS = ("p05", "p25", "p50", "p75", "p95", "p99")


def steady_state_stats(directory, rep=REPORTED_REP, tags=ALL_TAGS):
    """Steady-state latency percentiles (ms) from the *_total series.

    Each *_latency_pXX_total_<rep>.csv is a quantile over a rolling 600 s window
    (rate(...[600s])); its last finite value covers the last 600 s of the run,
    i.e. the second half of a 1200 s run, warmup excluded.
    """
    stats = {}
    for tag in tags:
        files = glob.glob(os.path.join(directory, f"*_latency_{tag}_total_{rep}.csv"))
        if not files:
            print(f"WARNING: no latency_{tag}_total_{rep}.csv in {directory}; run skipped",
                  file=sys.stderr)
            return None
        values, _ts, _dt, _off = load_series(sorted(files)[0])
        clean = [v for v in values if not math.isnan(v)]
        if not clean:
            return None
        stats[tag] = clean[-1] * 1000.0
    return stats


def find_reps(directory):
    """Repetition numbers present for a run (from its p99 latency CSVs)."""
    reps = set()
    for fp in glob.glob(os.path.join(directory, "*_latency_p99*.csv")):
        m = re.search(r"_(\d+)\.csv$", os.path.basename(fp))
        if m:
            reps.add(int(m.group(1)))
    return sorted(reps)


def run_stats(directory, args):
    """Aggregate a run over repetitions (median), or use one with --repetition.

    Returns {"y", "rep_y", "box", "bars", "failed"} or None; failed[i] is True when
    repetition i failed the SLO test (see capacity.py). y is the aggregated value
    (p99 for boxes, the chosen --metric otherwise); rep_y are the per-repetition
    values of the same quantity; box is the median-across-reps percentile dict
    (boxes mode); bars is (p25, p75) as medians across reps (default mode).
    """
    reps = [args.repetition] if args.repetition is not None else find_reps(directory)
    if args.boxes:
        tags = (args.pct,) if args.p99_only else ALL_TAGS  # stateless runs lack p05/p25/p75
        pairs = [(r, steady_state_stats(directory, r, tags)) for r in reps]
        pairs = [(r, st) for r, st in pairs if st is not None]
        if not pairs:
            return None
        per_rep = [st for _r, st in pairs]
        box = {k: statistics.median(st[k] for st in per_rep) for k in per_rep[0]}
        pct = getattr(args, "pct", "p99")
        return {"y": box[pct], "rep_y": [st[pct] for st in per_rep], "box": box,
                "bars": None, "per_rep": per_rep,
                "failed": [bool(args.fail_outline and rep_failed(directory, r)) for r, _st in pairs]}
    pairs = [(r, reported_rep_stats(directory, args.metric, args.fraction, r)) for r in reps]
    pairs = [(r, st) for r, st in pairs if st is not None]
    if not pairs:
        return None
    per_rep = [st for _r, st in pairs]
    med, lo, hi = (statistics.median(st[i] for st in per_rep) for i in range(3))
    return {"y": med, "rep_y": [st[0] for st in per_rep], "box": None, "bars": (lo, hi),
            "failed": [bool(args.fail_outline and rep_failed(directory, r)) for r, _st in pairs]}


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--metric", default="p99", choices=["p50", "p90", "p99"],
                    help="Latency percentile to plot (default p99).")
    ap.add_argument("--fraction", type=float, default=SECOND_HALF_FRACTION,
                    help="Tail fraction kept as steady state (default 0.5).")
    ap.add_argument("--repetition", type=int, default=None,
                    help="Plot a single repetition. Default: median across all repetitions "
                         "found, with one dot per repetition.")
    ap.add_argument("--no-error-bars", dest="error_bars", action="store_false",
                    help="Hide the p25--p75 window-spread error bars.")
    ap.add_argument("--boxes", action="store_true",
                    help="Draw a latency box (p05/p25/p50/p75/p95 + p99 diamond) per run "
                         "from the *_total series (rolling 600 s window = second half).")
    ap.add_argument("--log-y", action="store_true",
                    help="Logarithmic latency axis (iso-cost-delay curves become straight lines).")
    ap.add_argument("--per-rep", action="store_true",
                    help="With --boxes: draw one skinny box per repetition (with its own p99 "
                         "diamond) instead of one median box plus per-repetition p99 diamonds.")
    ap.add_argument("--p99-only", action="store_true",
                    help="Plot only the p99 of each repetition as one dot per repetition, "
                         "with a different marker shape per framework (implies --boxes data).")
    ap.add_argument("--only", choices=["p05", "p25", "p50", "p75", "p95", "p99"], default=None,
                    help="Points-only mode for one percentile (e.g. --only p50): one dot per "
                         "repetition, framework-specific marker shapes. "
                         "--p99-only is a shortcut for --only p99.")
    ap.add_argument("--cdp-anchor", type=float, default=DEFAULT_CDP_ANCHOR,
                    help="CDP value (workers x latency in ms) of the BOTTOM, solid iso-CDP line "
                         "(default 500). Each level above doubles it.")
    ap.add_argument("--cdp-levels", type=int, default=DEFAULT_CDP_LEVELS,
                    help="Number of iso-CDP lines, anchor included (default 6).")
    ap.add_argument("--fail-outline", action=argparse.BooleanOptionalAction, default=True,
                    help="Outline repetitions that failed the SLO test in red (default on; "
                         "--no-fail-outline turns it off).")
    ap.add_argument("--no-key", dest="key", action="store_false",
                    help="Hide the one-line encoding key above the plot.")
    ap.add_argument("--width", type=float, default=7.0, help="Figure width in inches.")
    ap.add_argument("--height", type=float, default=3.8, help="Figure height in inches.")
    ap.add_argument("--legend", choices=["inside", "below", "none"], default="inside",
                    help="Legend inside the axes (default), in a row below them, or none.")
    ap.add_argument("--legend-file", default=None,
                    help="Also write the legend alone, as one row, to this PDF (shared legend "
                         "for multi-panel figures).")
    ap.add_argument("--load", default=None, help="Plot only runs of this load level (e.g. 1M).")
    ap.add_argument("--drop-failed", action="store_true",
                    help="Leave out runs in which any repetition failed the SLO test.")
    ap.add_argument("--min-only", action="append", default=[], metavar="LABEL",
                    help="For this system label (repeatable), draw only its provisioning point: "
                         "the smallest worker count, per load, whose repetitions all passed.")
    ap.add_argument("--pareto-rule", choices=["bucket", "strict"], default="bucket",
                    help="bucket (default, paper): a point with more workers joins the front only "
                         "if its latency is in a lower histogram bucket; strict: any lower latency.")
    ap.add_argument("--pareto", action="store_true",
                    help="Draw the Pareto front over the median of the repetitions of each "
                         "run that passed the SLO test (points-only mode).")
    ap.add_argument("--pareto-min-gain", type=float, default=PARETO_MIN_GAIN,
                    help="Relative latency gain a configuration with more workers needs to "
                         "join the front (default 0.10; 0 = strict Pareto front).")
    ap.add_argument("--pareto-labels", choices=["auto", "left", "below", "above", "diagonal", "none"], default="auto",
                    help="Position of the front's latency labels (default auto: left, or below "
                         "when the previous label is close).")
    ap.add_argument("--pareto-fontsize", type=float, default=7.5,
                    help="Font size of the front's latency labels (default 7.5).")
    ap.add_argument("--pareto-decimals", type=int, default=None,
                    help="Decimals of the front's latency labels (default: 0 from 10 ms, else 1).")
    ap.add_argument("--xmin", type=float, default=0.5, help="Left x limit (default 0.5).")
    ap.add_argument("--legend-loc", default="lower left",
                    help="Legend position with --log-y and --legend inside (default lower left).")
    ap.add_argument("--legend-anchor", default=None,
                    help="x,y in axes coordinates: the point --legend-loc refers to "
                         "(e.g. --legend-loc 'upper left' --legend-anchor 0,0.87).")
    ap.add_argument("--ymin", type=float, default=1.0,
                    help="Bottom of the log latency axis in ms (default 1).")
    ap.add_argument("--ymax", type=float, default=None,
                    help="Top of the log latency axis in ms (default 10 s). Points above it "
                         "are drawn on the top edge, with an arrow and their value.")
    ap.add_argument("--cdp-labels", action=argparse.BooleanOptionalAction, default=True,
                    help="Name the iso-CDP lines at the right edge (default on).")
    ap.add_argument("--xlabel", default="Number of worker instances $W$ (cost)", help="X axis title.")
    ap.add_argument("--ylabel", default=None, help="Y axis title (default depends on the mode).")
    ap.add_argument("--ceiling-label", action=argparse.BooleanOptionalAction, default=True,
                    help="Write '10 s histogram limit' on the ceiling line (default on).")
    ap.add_argument("--ceiling-label-x", type=float, default=0.53,
                    help="Horizontal position of the ceiling label, as a fraction of the "
                         "axis width (default 0.53, centred above the line). Above 1, a "
                         "short '10 s limit' goes outside the axes, next to the CDP labels, "
                         "clear of markers at the ceiling.")
    ap.add_argument("--hide-y-labels", action="store_true",
                    help="No y tick labels and no y title (inner panels of a row with a shared y range).")
    ap.add_argument("--margins", default=None, metavar="L,B,R,T",
                    help="Fixed margins around the axes in inches, saved without a tight "
                         "bounding box, so that the panels of a row have equal axes.")
    ap.add_argument("--marker-scale", type=float, default=1.0,
                    help="Scale the marker areas (small panels, e.g. 0.5).")
    ap.add_argument("--font-scale", type=float, default=1.0,
                    help="Scale all text (for small panels).")
    ap.add_argument("--campaign", choices=sorted(CAMPAIGNS), default="stateful",
                    help="Run set: stateful (500k) or stateless (Filter, 1M and 2M; "
                         "1M drawn hollow in points-only mode).")
    ap.add_argument("--output", required=True, help="Output PDF path.")
    args = ap.parse_args()
    runs, window_desc = CAMPAIGNS[args.campaign]
    if args.load:
        runs = [r for r in runs if r[3] == args.load]
    hollow_loads = HOLLOW_LOADS if len({r[3] for r in runs}) > 1 else set()
    fs = lambda size: size * args.font_scale  # noqa: E731
    plt.rcParams["font.size"] = plt.rcParams["font.size"] * args.font_scale
    for _m in MARKER_AREA:
        MARKER_AREA[_m] *= args.marker_scale
    if args.p99_only:
        args.only = "p99"
    args.pct = args.only or "p99"
    args.p99_only = args.only is not None  # "points-only" mode (any percentile)
    if args.p99_only:
        args.boxes = True

    fig, ax = plt.subplots(figsize=(args.width, args.height))
    xmax = 0

    stats_by_run = [(label, workers, load, run_stats(directory, args))
                    for label, directory, workers, load in runs]

    # Collect drawable runs first so runs sharing a worker count can be dodged.
    drawable = [(l, w, ld, st) for l, w, ld, st in stats_by_run if st is not None]
    if args.drop_failed:
        drawable = [(l, w, ld, st) for l, w, ld, st in drawable if not any(st["failed"])]
    for lab in args.min_only:
        mins = {}
        for l, w, ld, st in drawable:
            if l == lab and not any(st["failed"]):
                mins[ld] = min(mins.get(ld, w), w)
        drawable = [(l, w, ld, st) for l, w, ld, st in drawable
                    if l != lab or mins.get(ld) == w]
    front = (pareto_front([(l, w, statistics.median(d["rep_y"]))
                           for l, w, _ld, d in drawable if not any(d["failed"])],
                          args.pareto_min_gain, args.pareto_rule)
             if args.pareto else [])
    if args.pareto:
        print("FRONT " + ", ".join(f"{l} {w}w {y:.1f}" for l, w, y in front), file=sys.stderr)
    front_keys = {(l, w) for l, w, _y in front}
    group_size = {}
    for _l, w, _ld, _d in drawable:
        group_size[w] = group_size.get(w, 0) + 1
    group_seen = {}

    # --per-rep layout: skinny boxes side by side, runs sharing a worker count
    # placed next to each other.
    per_rep_mode = args.boxes and args.per_rep and not args.p99_only
    rep_layout = {}
    if per_rep_mode:
        by_workers = {}
        for idx, (_l, w, _ld, d) in enumerate(drawable):
            by_workers.setdefault(w, []).append(idx)
        for w, idxs in by_workers.items():
            blocks = [len(drawable[i][3]["per_rep"]) * REP_BOX_SLOT for i in idxs]
            total = sum(blocks) + REP_RUN_GAP * (len(idxs) - 1)
            cursor = w - total / 2
            for i, blk in zip(idxs, blocks):
                n_i = len(drawable[i][3]["per_rep"])
                rep_layout[i] = (cursor + blk / 2,
                                 [cursor + (j + 0.5) * REP_BOX_SLOT for j in range(n_i)])
                cursor += blk + REP_RUN_GAP

    clipped = []  # (x, value, label) of points above --ymax
    seen_loads = set()
    ceiling_xs = set()  # x of runs having a value pinned at the 10 s histogram ceiling
    seen_frameworks = set()
    y_lows, y_highs, pt_vals = [], [], []
    spans = {}  # (load, workers) -> [xmin, xmax] covered by that group's boxes
    for run_idx, (label, workers, load, data) in enumerate(drawable):
        color = FRAMEWORK_COLORS.get(label, "#000000")
        marker = LOAD_MARKERS.get(load, "o")
        n = group_size[workers]
        i = group_seen.get(workers, 0)
        group_seen[workers] = i + 1
        x = workers + (i - (n - 1) / 2) * BOX_SLOT
        median_ms = data["y"]
        if data.get("per_rep"):
            y_lows.append(min(min(st.values()) for st in data["per_rep"]))
        elif data["bars"]:
            y_lows.append(data["bars"][0])
        y_highs.append(max(data["rep_y"] + [median_ms] + ([data["bars"][1]] if data["bars"] else [])))
        if args.p99_only:
            x = workers  # no dodging: overlap is fine, shapes tell frameworks apart
            xs_rep = [x] * len(data["rep_y"])
            m = FRAMEWORK_MARKERS.get(label, "o")
            hollow = load in hollow_loads
            ys_draw = data["rep_y"]
            if args.ymax is not None:  # values above the axis sit on its top edge
                ys_draw = [min(v, args.ymax) for v in ys_draw]
                for v in data["rep_y"]:
                    if v > args.ymax:
                        clipped.append((x, v, label))
            # With a front: only the median repetition of a front configuration is solid.
            solid = (front_mask(data["rep_y"], (label, workers) in front_keys) if args.pareto
                     else [None] * len(data["rep_y"]))
            dims = [args.pareto and not sd for sd in solid]
            order = sorted(range(len(dims)), key=lambda k: not dims[k])  # solid one drawn last
            xs_rep, ys_draw = [xs_rep[k] for k in order], [ys_draw[k] for k in order]
            dims = [dims[k] for k in order]
            data["failed"] = [data["failed"][k] for k in order]
            ax.scatter(xs_rep, ys_draw, marker=m, s=MARKER_AREA.get(m, 60), clip_on=False,
                       facecolor=[SURFACE if hollow else to_rgba(
                           color, DIM_ALPHA if d else (1.0 if args.pareto else POINT_ALPHA))
                           for d in dims],
                       edgecolors=[FAIL if f else (color if hollow else DIM_EDGE if d else "#000000")
                                   for f, d in zip(data["failed"], dims)],
                       linewidths=[1.6 if f else (1.4 if hollow else 0.6 if d else 0.9)
                                   for f, d in zip(data["failed"], dims)],
                       zorder=4)
            seen_loads.add(load)
            median_ms = max(data["rep_y"])
            pt_vals.extend(data["rep_y"])
        elif per_rep_mode:
            x, xs_rep = rep_layout[run_idx]
            for xr, st, bad in zip(xs_rep, data["per_rep"], data["failed"]):
                draw_box(ax, xr, st, color, width=REP_BOX_WIDTH, diamond_ms=5.5, failed=bad)
            median_ms = max(data["rep_y"])
        elif args.boxes:
            draw_box(ax, x, data["box"], color, width=BOX_WIDTH, show_p99=False,
                     failed=args.repetition is not None and data["failed"][0])
            draw_rep_dots(ax, x, data["rep_y"], width=BOX_WIDTH, failed=data["failed"])
            median_ms = max(data["rep_y"])  # label anchor: highest p99
        else:
            p25, p75 = data["bars"]
            yerr = [[median_ms - p25], [p75 - median_ms]] if args.error_bars else None
            ax.errorbar(
                x, median_ms, yerr=yerr,
                fmt=marker, color=color, markersize=9,
                markeredgecolor=SURFACE, markeredgewidth=1.2,
                ecolor=color, elinewidth=1.2, capsize=4, zorder=3,
            )
        if args.repetition is None and not args.boxes:
            draw_rep_dots(ax, x, data["rep_y"], width=0.7, failed=data["failed"])  # flank the median marker
        if any(v >= CEILING_MS * 0.999 for v in data["rep_y"]):
            ceiling_xs.add(x)
        span_xs = xs_rep if (per_rep_mode or args.p99_only) else [x]
        half = 0.1 if args.p99_only else (REP_BOX_WIDTH if per_rep_mode else BOX_WIDTH) / 2 + 0.05
        lo_x, hi_x = min(span_xs) - half, max(span_xs) + half
        cur = spans.setdefault((load, workers), [lo_x, hi_x])
        cur[0], cur[1] = min(cur[0], lo_x), max(cur[1], hi_x)

        # Place the label to the left for right-most points to avoid overflow.
        # right_side = workers >= 13
        # if n > 1:
        #     ax.annotate(f"{label} {load}", xy=(x, median_ms), xytext=(0, 4),
        #                 textcoords="offset points", rotation=90,
        #                 ha="center", va="bottom", fontsize=8, color=color)
        # else:
        #     ax.annotate(f"{label} {load}", xy=(x, median_ms),
        #                 xytext=(-6 if right_side else 6, 6), textcoords="offset points",
        #                 ha="right" if right_side else "left", va="bottom",
        #                 fontsize=8, color=color)
        xmax = max(xmax, workers)
        #seen_loads.add(load)
        seen_frameworks.add(label)

    # Flat reference-CDP segment at each group's true worker count, spanning the dodged
    # boxes, so runs are compared against the curve at W (not at the nudged x).
    seg_color = "#C0392B"
    if not args.p99_only:
        for (load, workers), (x0, x1) in spans.items():
            ax.hlines(args.cdp_anchor / workers, x0, x1, colors=seg_color, linewidth=2.0,
                      zorder=CDP_ZORDER + 0.1)
        if spans:
            ax.plot([], [], "-", color=seg_color, linewidth=2.0,
                    label=rf"CDP {fmt_cdp(args.cdp_anchor)} at $W$")

    # Iso-cost-delay reference curves (W * latency = const).
    xs = [x / 20.0 for x in range(int(1 * 20), int((xmax + 2) * 20) + 1)]
    for value, style, gray in cdp_levels(args.cdp_anchor, args.cdp_levels):
        ys = [value / x for x in xs]
        ax.plot(xs, ys, linestyle=style, color=gray, linewidth=1.5, zorder=CDP_ZORDER)

    if args.pareto:
        draw_pareto(ax, front, fontsize=fs(args.pareto_fontsize), x_right=xmax + 1.5,
                    place=None if args.pareto_labels == "auto" else args.pareto_labels,
                    decimals=args.pareto_decimals)

    # Legend proxies: framework colour and load marker shape.
    for label in FRAMEWORK_COLORS:
        if label in seen_frameworks:
            m = FRAMEWORK_MARKERS.get(label, "o") if args.p99_only else "o"
            if args.p99_only:  # same look as the points: translucent fill, dark outline
                ax.scatter([], [], facecolor=to_rgba(FRAMEWORK_COLORS[label],
                                                     1.0 if args.pareto else POINT_ALPHA),
                           s=MARKER_AREA.get(m, 60), marker=m, edgecolor="#000000", linewidth=0.9,
                           label=label)
            else:
                ax.scatter([], [], color=FRAMEWORK_COLORS[label], s=MARKER_AREA.get(m, 60),
                           marker=m, edgecolor=SURFACE, linewidth=1.2, label=label)
    if args.p99_only and seen_loads & hollow_loads:
        for load in sorted(seen_loads, key=lambda l: (len(l), l)):
            hollow = load in hollow_loads
            ax.scatter([], [], marker="o", s=50,
                       facecolor=SURFACE if hollow else to_rgba("#000000", POINT_ALPHA),
                       edgecolor="#000000", linewidth=1.2 if hollow else 0.9,
                       label=f"{load} rec/s")
    if args.pareto:  # last legend entry
        ax.plot([], [], color=INK, linewidth=1.1, label="Pareto front")

    ax.set_xlabel(args.xlabel, color="#000000")
    ax.set_ylabel(args.ylabel if args.ylabel is not None
                  else f"{args.pct} latency" if args.p99_only
                  else "Steady-state latency" if args.boxes else f"Steady-state {args.metric} latency",
                  color="#000000")
    ax.set_xlim(args.xmin, xmax + 1.5)
    ax.xaxis.set_major_locator(MaxNLocator(integer=True, nbins=5 if args.font_scale < 1 else "auto"))  # worker counts are whole numbers
    if args.log_y:
        ax.set_yscale("log")
        if y_lows:
            #if args.p99_only and args.pct != "p99" and pt_vals:
            #    ax.set_ylim(min(pt_vals) / 3, max(pt_vals) * 3)
            #else:
            ax.set_ylim(args.ymin, args.ymax if args.ymax is not None else 10000)
            #ax.set_ylim(min(y_lows) / 2, max(y_highs) * 8)
    else:
        ax.set_ylim(0, max(y_highs) * 1.3 if y_highs else None)
    # After set_yscale: switching to log resets the tick formatter.
    ax.yaxis.set_major_formatter(LATENCY_FORMATTER)
    if args.log_y:  # a tick at every decade, also in small panels
        from matplotlib.ticker import LogLocator
        ax.yaxis.set_major_locator(LogLocator(base=10, numticks=12))
    if args.log_y and ax.get_ylim()[1] / ax.get_ylim()[0] < 50:  # short range: label 2x and 5x too
        ax.yaxis.set_minor_formatter(FuncFormatter(
            lambda v, pos: LATENCY_FORMATTER(v, pos)
            if round(v / 10 ** math.floor(math.log10(v) + 1e-9)) in (2, 5) else ""))
    style_axes(ax, grid_axis="both")
    ax.tick_params(axis="y", labelcolor=INK)  # darker y tick labels (the shared style uses MUTED)

    # 10 s histogram ceiling: the latency histogram stops at 10 s, so a dot sitting on this
    # line is only a lower bound ("at least 10 s"), marked with an up arrow.
    if ceiling_xs:  # room above the ceiling for the arrows
        ax.set_ylim(top=max(ax.get_ylim()[1], CEILING_MS * 2.2))
    y_lo, y_hi = ax.get_ylim()
    if y_lo < CEILING_MS < y_hi:
        ax.axhline(CEILING_MS, color=MUTED, linewidth=0.9, zorder=CDP_ZORDER)
        if args.ceiling_label:
            if args.ceiling_label_x > 1:  # outside, in the column of the CDP labels
                ax.text(args.ceiling_label_x, CEILING_MS, "10 s limit",
                        transform=ax.get_yaxis_transform(), ha="left", va="center",
                        fontsize=fs(7.5), color=MUTED, clip_on=False)
            else:
                ax.text(args.ceiling_label_x, CEILING_MS, "10 s histogram limit",
                        transform=ax.get_yaxis_transform(), ha="center", va="bottom",
                        fontsize=fs(8), color=MUTED)
        for cx in sorted(ceiling_xs):
            ax.annotate("\u2191", (cx, CEILING_MS), xytext=(0, 8), textcoords="offset points",
                        ha="center", va="bottom", fontsize=fs(10), color=INK, annotation_clip=False)

    # Points above --ymax: an arrow and the value, beside the marker on the top edge.
    by_x = {}
    for cx, v, label in clipped:
        by_x.setdefault(cx, []).append((v, label))
    for cx, items in by_x.items():
        short = {"Kafka Streams": "KS", "Spark-RTM": "RTM"}
        text = ", ".join(f"{short.get(l, l)} " + (f"{v / 1000:.1f} s" if v >= 1000 else f"{v:.0f} ms")
                         for v, l in sorted(items))
        ax.annotate(f"\u2191 {text}", (cx, args.ymax), xytext=(9, -4), textcoords="offset points",
                    ha="left", va="top", fontsize=fs(7.5), color=INK, annotation_clip=False)

    # Name each iso-CDP line at the right edge (outside the axes).
    x_right = ax.get_xlim()[1]
    y_lo, y_hi = ax.get_ylim()
    for value, _style, _gray in cdp_levels(args.cdp_anchor, args.cdp_levels):
        y = value / x_right
        if args.cdp_labels and y_lo < y < y_hi:
            ax.text(1.01, y, cdp_label(value), transform=ax.get_yaxis_transform(),
                    ha="left", va="center", fontsize=fs(8), color=MUTED, clip_on=False)
    if args.legend_file:
        handles, names = ax.get_legend_handles_labels()
        lf = plt.figure(figsize=(0.1, 0.1))
        lf.legend(handles, names, loc="center", ncol=len(names), fontsize=fs(8.5),
                  handlelength=1.5, columnspacing=1.4, frameon=False, labelcolor="#000000")
        lf.savefig(args.legend_file, format="pdf", bbox_inches="tight", pad_inches=0.02)
        plt.close(lf)
        print(f"Wrote {args.legend_file}")
    if args.legend == "none":
        pass
    elif args.legend == "below":
        ax.legend(loc="upper center", bbox_to_anchor=(0.5, -0.17), fontsize=fs(8.5), ncol=3,
                  handlelength=1.5, columnspacing=1.2, frameon=False, labelcolor="#000000")
    elif args.log_y:
        anchor = (tuple(float(v) for v in args.legend_anchor.split(","))
                  if args.legend_anchor else None)
        ax.legend(loc=args.legend_loc, bbox_to_anchor=anchor, fontsize=fs(10), ncol=1,
                  handlelength=1.2 if args.pareto else 4.5,
                  handletextpad=0.3 if args.pareto else 0.8, frameon=False,
                  labelcolor="#000000")
    else:
        ax.legend(loc="upper left", fontsize=fs(10), ncol=2, handlelength=4.5, frameon=False,
                  labelcolor="#000000")
    if args.key:
        scope = ("medians of repetitions" if args.repetition is None
                 else f"repetition {args.repetition}")
        if args.p99_only:
            key = f"Each marker is the {args.pct} of {window_desc}\n(three repetitions per scenario)"
            if args.pareto:
                key += " · solid: Pareto front"
        elif per_rep_mode:
            key = ("Box p25\u2013p75 \u00b7 line p50 \u00b7 whiskers p05\u2013p95 "
                   "(one box per repetition) \u00b7 \u25c6 p99")
        elif args.boxes:
            key = (f"Box p25\u2013p75 \u00b7 line p50 \u00b7 whiskers p05\u2013p95 ({scope}) "
                   "\u00b7 \u25cb p99 of each repetition")
        else:
            bars = f"; bars p25\u2013p75 of per-window {args.metric}" if args.error_bars else ""
            key = f"{args.metric} latency: median of per-window values ({scope}){bars}"
        if any(f for _l, _w, _ld, d in drawable for f in d["failed"]):
            key += f" \u00b7 {FAIL_KEY}"
        ax.text(0, 1.015, key, transform=ax.transAxes, ha="left", va="bottom",
                fontsize=fs(8), color=MUTED)
    
    if args.hide_y_labels:  # inner panel of a row sharing the y range: gridlines only
        ax.tick_params(axis="y", which="both", labelleft=False)
        ax.set_ylabel("")
    if args.margins:  # fixed axes box: panels of a row line up whatever lies outside the axes
        ml, mb, mr, mt = (float(v) for v in args.margins.split(","))
        fig.subplots_adjust(left=ml / args.width, bottom=mb / args.height,
                            right=1 - mr / args.width, top=1 - mt / args.height)
    else:
        fig.tight_layout(pad=0.4)

    out = args.output
    if not out.lower().endswith(".pdf"):
        out += ".pdf"
    if args.margins:
        fig.savefig(out, format="pdf")
    else:
        fig.savefig(out, format="pdf", bbox_inches="tight", pad_inches=0.03)
    plt.close(fig)
    print(f"Wrote {out}")


if __name__ == "__main__":
    main()
