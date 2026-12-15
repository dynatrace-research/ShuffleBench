#!/usr/bin/env python3
"""
Steady-state latency and cost-delay product (CDP) from the SECOND HALF of runs.

Warm-up handling
----------------
Rather than detecting a per-run stabilization point, we discard the first half
of every run and summarise only the **last 50% of the per-window latency
samples**. This fixed split is simple and assumption-free; empirically the
reported percentiles are insensitive to the exact cutoff because each run's
steady state is long (see the sensitivity note in the paper).

Aggregation
-----------
  Per run, the Theodolite CSV already stores a windowed percentile (one value per
  Prometheus step), so we take the MEDIAN of the second-half window series as the
  run's steady-state value. To stay consistent with the rest of the benchmark
  methodology, we report the FIRST repetition (see REPORTED_REP); the other
  repetitions are still printed for transparency.

Units
-----
The underlying metric is shufflebench_latency_seconds_bucket, so all latency
values are in SECONDS; this script reports them in milliseconds.

Cost-delay product
------------------
  CDP99 = workers * steady_state_p99   (worker-seconds; lower is better)
It is normalised, within each load, to the cheapest/fastest framework (Flink).

Usage
-----
  # Full paper table over the pre-configured runs (default):
  python steady_state_latency.py

  # A single directory:
  python steady_state_latency.py --directory results/1M/flink_4w_1000 --workers 4 --label Flink

  # Emit LaTeX rows for tab:cost-delay:
  python steady_state_latency.py --latex
"""

import argparse
import math
import statistics

from stabilization_time import find_latency_file, load_series, available_reps

# Fraction of each run kept for the steady-state summary (last 50% of points).
SECOND_HALF_FRACTION = 0.5

# Repetition reported in the paper (consistent with the rest of the methodology).
REPORTED_REP = 1

PERCENTILES = ("p50", "p90", "p99")

# Pre-configured runs behind the paper's cost-delay table.
# (label, directory, workers, load)
PAPER_RUNS = [
    ("Flink", "results/1M/flink_4w_1000", 4, "1M"),
    ("Kafka Streams", "results/1M/kstreams_5w_1000", 5, "1M"),
    ("Spark-RTM", "results/1M/sparkRTM_8w_1000", 8, "1M"),
    ("Flink", "results/2M/flink_9w_1000", 9, "2M"),
    ("Kafka Streams",
     "results/2M/kstreams_selectivities/10w/"
     "shufflebench-filter-10w-kstreams-filter-sel1000", 10, "2M"),
    ("Spark-RTM",
     "results/2M/spark_temp/spark_rtm_16w/"
     "shufflebench-filter-16w-spark-rtm-filter-sel1000", 16, "2M"),
]


def _median(vals):
    return statistics.median(vals) if vals else None


def second_half_median(directory, percentile, rep, fraction=SECOND_HALF_FRACTION):
    """Median of the last ``fraction`` of a repetition's percentile series.

    Returns the value in SECONDS, or None if the file is missing/empty.
    """
    filepath = find_latency_file(directory, percentile, rep)
    if filepath is None:
        return None
    values, _ts, _dt, _off = load_series(filepath)
    clean = [v for v in values if not math.isnan(v)]
    if not clean:
        return None
    cut = int(len(clean) * (1.0 - fraction))
    tail = clean[cut:]
    return _median(tail) if tail else None


def aggregate_directory(directory, fraction=SECOND_HALF_FRACTION, rep=REPORTED_REP):
    """Return (per_rep, agg) steady-state latency for a results directory.

    per_rep : list of {"rep": r, "lat": {p50,p90,p99}}  (seconds), all reps
    agg     : {p50,p90,p99} for the REPORTED repetition   (seconds)
    """
    reps = available_reps(directory)
    per_rep = []
    for r in reps:
        lat = {pct: second_half_median(directory, pct, r, fraction)
               for pct in PERCENTILES}
        if any(v is not None for v in lat.values()):
            per_rep.append({"rep": r, "lat": lat})

    agg = {pct: second_half_median(directory, pct, rep, fraction)
           for pct in PERCENTILES}
    return per_rep, agg


def _ms(v):
    return f"{v * 1000:.1f}" if v is not None else "N/A"


def print_directory_report(label, directory, workers, fraction):
    per_rep, agg = aggregate_directory(directory, fraction)
    print(f"\n=== {label or directory} (workers={workers}, "
          f"last {int(fraction * 100)}% of points) ===")
    print(f"{'Rep':>4} {'p50(ms)':>9} {'p90(ms)':>9} {'p99(ms)':>9}")
    print("-" * 34)
    for row in per_rep:
        print(f"{row['rep']:>4} {_ms(row['lat']['p50']):>9}"
              f" {_ms(row['lat']['p90']):>9} {_ms(row['lat']['p99']):>9}")
    print("-" * 34)
    print(f"{('rep'+str(REPORTED_REP)):>4} {_ms(agg['p50']):>9} {_ms(agg['p90']):>9} {_ms(agg['p99']):>9}")
    if agg["p99"] is not None:
        print(f"CDP99 = {workers} x {_ms(agg['p99'])} ms = "
              f"{workers * agg['p99']:.3f} worker-seconds")
    return agg


def _fmt(v, nd=1):
    return f"{v:.{nd}f}" if v is not None else "N/A"


def run_paper_table(fraction, latex=False):
    """Compute the full cost-delay table over PAPER_RUNS, grouped by load."""
    results = []  # (label, workers, load, agg)
    for label, directory, workers, load in PAPER_RUNS:
        _per_rep, agg = aggregate_directory(directory, fraction)
        results.append((label, workers, load, agg))

    for load in ("1M", "2M"):
        rows = [r for r in results if r[2] == load]
        # Normalise to Flink (first framework in the group).
        base_cdp = None
        for label, workers, _load, agg in rows:
            if label == "Flink" and agg["p99"] is not None:
                base_cdp = workers * agg["p99"]
                break

        print(f"\n############## {load} rec/s "
              f"(steady state = last {int(fraction * 100)}% of points) ##############")
        header = (f"{'Framework':<15}{'W':>3}{'p50(ms)':>10}{'p90(ms)':>10}"
                  f"{'p99(ms)':>10}{'CDP99':>10}{'Norm':>8}")
        print(header)
        print("-" * len(header))
        for label, workers, _load, agg in rows:
            cdp = workers * agg["p99"] if agg["p99"] is not None else None
            norm = (cdp / base_cdp) if (cdp is not None and base_cdp) else None
            print(f"{label:<15}{workers:>3}{_ms(agg['p50']):>10}"
                  f"{_ms(agg['p90']):>10}{_ms(agg['p99']):>10}"
                  f"{_fmt(cdp, 2):>10}{(_fmt(norm, 1) + 'x') if norm else 'N/A':>8}")

        if latex:
            print(f"\n% --- LaTeX rows for {load} block (tab:cost-delay) ---")
            def cell(vals):
                return " & ".join(vals)
            labels = [r[0].replace("Kafka Streams", "K. Streams")
                      .replace("Spark-RTM", "Spark-RTM") for r in rows]
            print("    Workers $W$"
                  + "".join(f"{'':<10}& {w}" for _, w, _l, _a in
                            [(r[0], r[1], r[2], r[3]) for r in rows]))
            p50 = [_ms(r[3]["p50"]) for r in rows]
            p99 = [_ms(r[3]["p99"]) for r in rows]
            cdp = [_fmt(r[1] * r[3]["p99"], 2) if r[3]["p99"] is not None else "N/A"
                   for r in rows]
            norm = [(_fmt((r[1] * r[3]["p99"]) / base_cdp, 1) + r"$\times$")
                    if (r[3]["p99"] is not None and base_cdp) else "N/A" for r in rows]
            print("    $p_{50}$ (ms)      & " + cell(p50) + r" \\")
            print("    $p_{99}$ (ms)      & " + cell(p99) + r" \\")
            print("    $\\mathrm{CDP}_{99}$ & " + cell(cdp) + r" \\")
            print("    Norm.\\ to Flink   & " + cell(norm) + r" \\")


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--directory", help="Single results directory to summarise.")
    ap.add_argument("--workers", type=int, help="Worker count (with --directory).")
    ap.add_argument("--label", default="", help="Display label (with --directory).")
    ap.add_argument("--fraction", type=float, default=SECOND_HALF_FRACTION,
                    help="Tail fraction kept as steady state (default 0.5).")
    ap.add_argument("--latex", action="store_true",
                    help="Also emit LaTeX rows for tab:cost-delay.")
    args = ap.parse_args()

    if args.directory:
        if args.workers is None:
            ap.error("--workers is required with --directory")
        print_directory_report(args.label, args.directory.rstrip("/"),
                                args.workers, args.fraction)
    else:
        run_paper_table(args.fraction, latex=args.latex)


if __name__ == "__main__":
    main()
