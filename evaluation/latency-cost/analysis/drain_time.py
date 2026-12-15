#!/usr/bin/env python3
"""Startup backlog drain time per repetition, from the consumer-lag series.

Definition (as in the paper, Section 6.1):
  - peak: the largest consumer lag within the first PEAK_WINDOW seconds of the repetition;
  - steady lag: the median lag over the steady-state window (default 600-1200 s);
  - drain time: the first sample at or after the peak whose lag is at most
    max(FACTOR x steady lag, FLOOR records).
A repetition whose lag never falls to that level is reported with an empty drain time.

Input: run folders as fetched from Theodolite (one CSV per repetition,
exp0_<load>_<W>_generic_consumer_lag_<rep>.csv, columns labels,timestamp,value; 5 s samples).

Usage:
  drain_time.py <run-folder> [<run-folder> ...] [--csv out.csv]
                [--peak-window 300] [--steady 600 1200] [--factor 2] [--floor 100000]
Example:
  drain_time.py ../data/raw/stateful/500k/shufflebench-*w-spark-rtm-tws-sel1000-ss08192
"""
import argparse
import csv
import glob
import os
import re
import statistics
import sys


def read_lag(path):
    """Return [(seconds since first sample, lag in records)]."""
    with open(path) as f:
        rows = list(csv.reader(f))[1:]
    if not rows:
        return []
    t0 = int(rows[0][1])
    return [(int(r[1]) - t0, float(r[2])) for r in rows]


def drain(series, peak_window, steady, factor, floor):
    """Return (peak_lag, peak_t, steady_lag, drain_t or None) for one repetition."""
    early = [x for x in series if x[0] <= peak_window]
    if not early:
        return None
    peak_t, peak = max(early, key=lambda x: x[1])
    window = [v for t, v in series if steady[0] <= t <= steady[1]]
    steady_lag = statistics.median(window) if window else float("nan")
    threshold = max(factor * steady_lag, floor) if window else floor
    drain_t = next((t for t, v in series if t >= peak_t and v <= threshold), None)
    return peak, peak_t, steady_lag, drain_t


def run_label(folder):
    """(workers, configuration) from a folder name such as shufflebench-7w-spark-rtm-tws-sel1000-ss08192."""
    name = os.path.basename(folder.rstrip("/"))
    m = re.match(r"shufflebench-(\d+)w-(.+?)(-sel\d+.*)?$", name)
    return (int(m.group(1)), m.group(2)) if m else (None, name)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("runs", nargs="+", help="run folders")
    ap.add_argument("--csv", help="write the table to this CSV file (default: stdout)")
    ap.add_argument("--peak-window", type=int, default=300, help="seconds from the start to search the peak")
    ap.add_argument("--steady", type=int, nargs=2, default=(600, 1200), metavar=("FROM", "TO"))
    ap.add_argument("--factor", type=float, default=2.0, help="drained once lag <= factor x steady lag")
    ap.add_argument("--floor", type=float, default=100_000, help="minimum threshold in records")
    args = ap.parse_args()

    header = ["config", "workers", "rep", "peak_records", "peak_s", "steady_records", "drain_s"]
    out = open(args.csv, "w", newline="") if args.csv else sys.stdout
    w = csv.writer(out)
    w.writerow(header)
    for folder in sorted(args.runs, key=lambda f: (run_label(f)[1], run_label(f)[0] or 0)):
        workers, config = run_label(folder)
        for path in sorted(glob.glob(os.path.join(folder, "exp0_*_consumer_lag_[0-9]*.csv"))):
            rep = int(re.search(r"_(\d+)\.csv$", path).group(1))
            res = drain(read_lag(path), args.peak_window, args.steady, args.factor, args.floor)
            if res is None:
                continue
            peak, peak_t, steady_lag, drain_t = res
            w.writerow([config, workers, rep, int(peak), peak_t, int(steady_lag) if steady_lag == steady_lag else "",
                        "" if drain_t is None else drain_t])
    if args.csv:
        out.close()


if __name__ == "__main__":
    main()
