#!/usr/bin/env python3
"""Per-repetition batch statistics from Spark driver logs (StreamingQueryProgress events).

For every driver log, parses each "Streaming query made progress" JSON event and summarizes
the events in the steady-state window (default 600-1200 s after the first event):
  batches per second, median and p90 batch duration (batchDuration), median input rows per
  batch, and the median time of the per-batch durability steps: state-store commit
  (stateOperators[0].commitTimeMs), offset log (durationMs.walCommit) and commit log
  (durationMs.commitOffsets).
In micro-batch mode a batch is a micro-batch; in Real-Time Mode it is an epoch.

With --results, each log is matched to the repetition of a run folder whose first consumer-lag
sample follows the log's start by at most --match-minutes (the driver starts before the load).

Input: driver-*.log files, either in directories or inside .tar.gz archives (read in place,
not extracted), e.g. ../data/raw/spark-logs/_efs-spark-logs-*.tar.gz.

Usage:
  spark_progress.py <archive-or-dir> [...] [--results <results-dir>] [--csv out.csv]
                    [--steady 600 1200] [--match-minutes 5]
Example:
  spark_progress.py ../data/raw/spark-logs/_efs-spark-logs-*.tar.gz \
      --results ../data/raw/stateful/500k --csv spark_progress.csv
"""
import argparse
import csv
import datetime as dt
import glob
import json
import os
import re
import statistics
import sys
import tarfile

EVENT = re.compile(r"Streaming query made progress: (\{.*?\n\})", re.S)
LOG_NAME = re.compile(r"driver-(\d{8}T\d{6})-")


def iter_logs(sources):
    """Yield (log name, text) for every driver log in the given directories or archives."""
    for src in sources:
        if os.path.isdir(src):
            for path in sorted(glob.glob(os.path.join(src, "**", "driver-*.log"), recursive=True)):
                with open(path, errors="ignore") as f:
                    yield os.path.basename(path), f.read()
        elif tarfile.is_tarfile(src):
            with tarfile.open(src) as tar:
                for m in sorted(tar.getmembers(), key=lambda m: m.name):
                    base = os.path.basename(m.name)
                    if m.isfile() and base.startswith("driver-") and base.endswith(".log"):
                        yield base, tar.extractfile(m).read().decode(errors="ignore")


def ts(s):
    return dt.datetime.fromisoformat(s.replace("Z", "+00:00"))


def summarize(text, steady):
    events = []
    for m in EVENT.finditer(text):
        try:
            events.append(json.loads(m.group(1)))
        except json.JSONDecodeError:
            continue
    if not events:
        return None
    t0 = ts(events[0]["timestamp"])
    win = [e for e in events if steady[0] <= (ts(e["timestamp"]) - t0).total_seconds() <= steady[1]]
    ops = events[0].get("stateOperators") or []
    workers = ops[0].get("numShufflePartitions") if ops else None
    row = {"workers": workers, "events": len(events), "window_batches": len(win)}
    if not win:
        return row
    med = lambda xs: statistics.median(xs) if xs else ""  # noqa: E731
    dur = sorted(e["batchDuration"] for e in win)
    row.update({
        "batches_per_s": round(len(win) / (steady[1] - steady[0]), 3),
        "median_batch_ms": med(dur),
        "p90_batch_ms": dur[min(len(dur) - 1, int(0.9 * len(dur)))],
        "median_rows": med([e["numInputRows"] for e in win]),
        "median_state_commit_ms": med([e["stateOperators"][0]["commitTimeMs"] for e in win if e.get("stateOperators")]),
        "median_wal_ms": med([e["durationMs"].get("walCommit", 0) for e in win]),
        "median_commit_offsets_ms": med([e["durationMs"].get("commitOffsets", 0) for e in win]),
    })
    return row


def rep_starts(results_dir):
    """[(start time, run folder name, workers, rep)] from the first consumer-lag sample of every repetition."""
    out = []
    for path in glob.glob(os.path.join(results_dir, "shufflebench-*", "exp0_*_consumer_lag_[0-9]*.csv")):
        with open(path) as f:
            rows = list(csv.reader(f))[1:]
        if not rows:
            continue
        folder = os.path.basename(os.path.dirname(path))
        m = re.match(r"shufflebench-(\d+)w-", folder)
        rep = int(re.search(r"_(\d+)\.csv$", path).group(1))
        start = dt.datetime.fromtimestamp(int(rows[0][1]), dt.timezone.utc)
        out.append((start, folder, int(m.group(1)) if m else None, rep))
    return out


def match(log_start, workers, starts, minutes):
    """The repetition whose load started 0..minutes after the driver, with the same worker count if known."""
    cands = [(s - log_start, folder, rep) for s, folder, w, rep in starts
             if dt.timedelta(0) <= s - log_start <= dt.timedelta(minutes=minutes)
             and (workers is None or w == workers)]
    return min(cands)[1:] if cands else ("", "")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("sources", nargs="+", help="directories or .tar.gz archives with driver-*.log files")
    ap.add_argument("--results", help="results directory with run folders, to match logs to repetitions")
    ap.add_argument("--csv", help="write the table to this CSV file (default: stdout)")
    ap.add_argument("--steady", type=int, nargs=2, default=(600, 1200), metavar=("FROM", "TO"))
    ap.add_argument("--match-minutes", type=float, default=5.0)
    args = ap.parse_args()

    starts = rep_starts(args.results) if args.results else []
    cols = ["log", "log_start_utc", "run", "rep", "workers", "events", "window_batches", "batches_per_s",
            "median_batch_ms", "p90_batch_ms", "median_rows", "median_state_commit_ms", "median_wal_ms",
            "median_commit_offsets_ms"]
    out = open(args.csv, "w", newline="") if args.csv else sys.stdout
    w = csv.DictWriter(out, fieldnames=cols, extrasaction="ignore")
    w.writeheader()
    for name, text in iter_logs(args.sources):
        row = summarize(text, args.steady)
        if row is None:
            continue
        m = LOG_NAME.search(name)
        start = dt.datetime.strptime(m.group(1), "%Y%m%dT%H%M%S").replace(tzinfo=dt.timezone.utc) if m else None
        run, rep = match(start, row["workers"], starts, args.match_minutes) if (starts and start) else ("", "")
        row.update({"log": name, "log_start_utc": start.isoformat() if start else "", "run": run, "rep": rep})
        w.writerow(row)
    if args.csv:
        out.close()


if __name__ == "__main__":
    main()
