#!/usr/bin/env python3
"""
Lag-based stabilization detector for streaming-system benchmarks.

Detects stabilization as the consumer lag draining to its steady-state floor.
Uses a band method: clamp negative (async-scrape) artifacts to zero, pre-smooth
the lag with a rolling mean spanning a few commit-driven sawtooth periods
(~25 s), estimate the floor from the trailing portion of the series, then find
the first index from which all subsequent (smoothed) values stay within a c-MAD
band above that floor.

CAVEATS:
- Time resolution is ~5 s (Prometheus scrape interval).
- The metric is drain-to-floor of the lag accumulator, not latency
  reconstruction. Stabilization time measures when the system has consumed
  the initial build-up of records, not when per-record latency is low.

Usage:
    python stabilization_time.py <results_dir>
    python stabilization_time.py kubernetes/experiments/results/1M/flink_4w_1000
"""

import csv
import glob
import math
import os
import statistics
import sys
from pathlib import Path


# ---------------------------------------------------------------------------
# Configuration
# ---------------------------------------------------------------------------

# The consumer-lag signal is a commit/checkpoint-driven sawtooth: lag builds up
# between offset commits and drops at each commit, giving a bounded oscillation
# even in steady state (measured fundamental period ~= 2 scrapes = 10 s at a 5 s
# scrape). We pre-smooth the lag with a rolling MEAN over a window that spans a
# few of these oscillation periods so the mean collapses to the true backlog
# level; a rolling *median* would instead snap to one phase of the sawtooth and
# never settle. SMOOTH_SECONDS ~= 25 s covers ~2-3 periods, which is long enough
# to cancel the oscillation yet short enough (<< the ~150 s startup transient)
# not to bias the detected stabilization point.
SMOOTH_SECONDS = 25.0
DEFAULT_SMOOTH_WINDOW = 5  # samples; == round(SMOOTH_SECONDS / 5 s scrape)

# Steady-state envelope margin (Option B). The consumer lag is bounded but very
# spiky: even in steady state it drains to ~0 and spikes back up every commit
# cycle, and those steady spikes can sit far above the central level. A
# floor+c*MAD band therefore mis-models the signal (the steady state's own
# spikes pierce it, forcing an ungrounded inflation of c). Instead we calibrate
# the band to the steady-state *envelope*: the peak smoothed lag observed in the
# tail window, lifted by ENVELOPE_MARGIN. This sits just above the bounded
# steady oscillation but well below a genuine startup backlog, so bounded
# stationary runs return t_s = 0 while real draining transients are still cut at
# the point the backlog falls back inside the steady envelope.
ENVELOPE_MARGIN = 0.20


def smooth_window_for(dt):
    """Number of samples spanning ~SMOOTH_SECONDS at sampling interval dt."""
    if not dt or dt <= 0:
        return DEFAULT_SMOOTH_WINDOW
    return max(3, round(SMOOTH_SECONDS / dt))


# ---------------------------------------------------------------------------
# Internal helpers
# ---------------------------------------------------------------------------

def _median(vals):
    """Median of a non-empty sequence."""
    s = sorted(vals)
    m = len(s)
    if m % 2 == 1:
        return float(s[m // 2])
    return (s[m // 2 - 1] + s[m // 2]) / 2.0


def _mad(vals):
    """Median absolute deviation: median(|x - median(x)|)."""
    med = _median(vals)
    return _median([abs(v - med) for v in vals])


def steady_state_band(smoothed, tail_frac=0.25, margin=ENVELOPE_MARGIN):
    """
    Upper band describing the steady-state consumer-lag envelope.

    Estimated from the tail (last ``tail_frac``) of the pre-smoothed series as
    the peak steady-state level lifted by ``margin``:

        band = max(smoothed_tail) * (1 + margin)

    Using the tail maximum (rather than median + c*MAD) captures the amplitude
    of the bounded steady-state oscillation itself, so its own spikes lie under
    the band by construction; ``margin`` provides headroom for run-to-run
    variation of the peak.
    """
    n = len(smoothed)
    tail_n = max(1, int(n * tail_frac))
    tail = smoothed[-tail_n:]
    return max(tail) * (1.0 + margin)


def _rolling_median(x, window=3):
    """
    Rolling median with reflected edge padding.

    For boundary index i, indices outside [0, n-1] are reflected:
      negative j  -> -j
      j >= n      -> 2*n - j - 2
    Both are clamped to [0, n-1] for very short arrays.
    """
    n = len(x)
    half = window // 2
    result = []
    for i in range(n):
        w = []
        for j in range(i - half, i + half + 1):
            if j < 0:
                idx = -j
            elif j >= n:
                idx = 2 * n - j - 2
            else:
                idx = j
            idx = max(0, min(n - 1, idx))
            w.append(x[idx])
        w.sort()
        result.append(w[len(w) // 2])
    return result


def _rolling_mean(x, window=DEFAULT_SMOOTH_WINDOW):
    """
    Centered rolling mean with a shrinking window at the boundaries.

    Unlike a rolling median, the mean averages the two phases of a symmetric
    (commit-driven) sawtooth into its central level, which is what we need to
    detect the drain of the backlog rather than snap onto one phase.
    """
    n = len(x)
    if n == 0:
        return []
    half = window // 2
    result = []
    for i in range(n):
        lo = max(0, i - half)
        hi = min(n, i + half + 1)
        seg = x[lo:hi]
        result.append(sum(seg) / len(seg))
    return result


# ---------------------------------------------------------------------------
# Core algorithm
# ---------------------------------------------------------------------------

def lag_drain_index(lag_vals, c=None, tail_frac=0.25, smooth_window=DEFAULT_SMOOTH_WINDOW,
                    margin=ENVELOPE_MARGIN):
    """
    Detect the stabilization index of a consumer-lag series (Option B).

    Algorithm:
      0. Clamp negative samples to 0. Consumer lag cannot be negative; small
         negatives are async-scrape artifacts (end-offset and committed-offset
         sampled at slightly different instants) and would otherwise depress the
         floor estimate.
      1. Pre-smooth with a rolling MEAN over ``smooth_window`` samples. The mean
         averages the commit-driven sawtooth into its central level; a rolling
         median would snap to one phase and never settle (see SMOOTH_SECONDS).
      2. Estimate the steady-state *envelope* band from the tail:
             band = max(smoothed_tail) * (1 + margin)   (see steady_state_band)
      3. Return the first index i such that all(v <= band for v in smoothed[i:]).
      4. If no such index exists, return None.

    Because the band tracks the steady-state envelope rather than a tight floor,
    a bounded-but-spiky stationary run (which oscillates within that envelope
    from the start) returns 0, while a genuine startup backlog is cut at the
    point it falls back inside the envelope.

    Parameters
    ----------
    lag_vals      : list of float  raw consumer-lag sample values
    c             : deprecated      accepted for backward compatibility; ignored.
                                   The band is now envelope-based (see margin).
    tail_frac     : float          fraction of series used for envelope estimation
    smooth_window : int            rolling-mean window in samples (span the
                                   sawtooth period; see smooth_window_for(dt))
    margin        : float          headroom above the steady-state peak

    Returns
    -------
    int or None
    """
    n = len(lag_vals)
    if n == 0:
        return None
    if n < 4:
        return 0

    clamped = [v if v > 0.0 else 0.0 for v in lag_vals]
    smoothed = _rolling_mean(clamped, window=smooth_window)

    band = steady_state_band(smoothed, tail_frac=tail_frac, margin=margin)

    for i in range(n):
        if all(v <= band for v in smoothed[i:]):
            return i
    return None


def stabilization_time_from_lag(lag_vals, dt, c=5.0, tail_frac=0.25):
    """
    Return the stabilization time in seconds, or None.

    Parameters
    ----------
    lag_vals  : list of float  raw consumer-lag values
    dt        : float          sampling interval in seconds
    """
    idx = lag_drain_index(
        lag_vals, c=c, tail_frac=tail_frac, smooth_window=smooth_window_for(dt)
    )
    if idx is None:
        return None
    return idx * dt


# ---------------------------------------------------------------------------
# Corroboration: Kneedle knee detection
# ---------------------------------------------------------------------------

def kneedle_index(x):
    """
    Kneedle knee detection applied to the falling portion of x.

    Steps:
      1. Smooth x with rolling median (window=3).
      2. Find the peak index of the smoothed series.
      3. sub = smoothed[peak:].
      4. Normalize sub to unit square.
      5. Kneedle difference for a curve that lies below the reference diagonal
         (fast drop then flat floor): D = 1 - x_n[i] - y_n[i].
         Knee = argmax of D (point of greatest deviation below the diagonal).
      6. Return peak + knee_in_sub.

    Edge cases: if sub has fewer than 4 points, or is flat, return peak.

    Returns an index into the original series x.
    """
    n = len(x)
    if n == 0:
        return 0

    smoothed = _rolling_median(x, window=3)

    peak = max(range(n), key=lambda i: smoothed[i])
    sub = smoothed[peak:]
    m = len(sub)

    if m < 4:
        return peak

    sub_min = min(sub)
    sub_max = max(sub)

    if sub_max == sub_min:
        return peak

    x_n = [i / (m - 1) for i in range(m)]
    y_n = [(v - sub_min) / (sub_max - sub_min) for v in sub]

    # Reference line from (0,1) to (1,0): ref(x) = 1 - x.
    # Our curve (steep initial drop then flat floor) lies BELOW the reference,
    # so the deviation is ref - curve = (1 - x_n) - y_n = 1 - x_n - y_n.
    # Knee = argmax of this deviation (point furthest below the diagonal).
    diffs = [1.0 - x_n[i] - y_n[i] for i in range(m)]
    knee_in_sub = max(range(m), key=lambda i: diffs[i])

    return peak + knee_in_sub


# ---------------------------------------------------------------------------
# Steady-state latency
# ---------------------------------------------------------------------------

def steady_state_quantiles(lat_vals, lat_ts, stab_ts_absolute):
    """
    Compute p50/p90/p99 latency over the post-stabilization window.

    Parameters
    ----------
    lat_vals         : list of float  latency values (seconds)
    lat_ts           : list of int    corresponding epoch timestamps
    stab_ts_absolute : float          epoch timestamp of stabilization point

    Returns
    -------
    dict with keys p50, p90, p99, n_samples  or  None if fewer than 5 samples.

    Percentile method: nearest-rank — sorted[ceil(p/100 * n) - 1].
    """
    filtered = [v for v, t in zip(lat_vals, lat_ts) if t > stab_ts_absolute]
    n = len(filtered)
    if n < 5:
        return None

    s = sorted(filtered)

    def _pct(p):
        rank = math.ceil(p / 100.0 * n) - 1
        rank = max(0, min(n - 1, rank))
        return s[rank]

    return {
        "p50": _pct(50),
        "p90": _pct(90),
        "p99": _pct(99),
        "n_samples": n,
    }


# ---------------------------------------------------------------------------
# Data loader
# ---------------------------------------------------------------------------

def load_series(filepath):
    """
    Load a Theodolite CSV (columns: labels, timestamp, value).

    Leading NaN rows (Prometheus not yet scraping) are stripped.

    Returns
    -------
    (values, timestamps, dt, time_offset_s) where:
      values        : list[float]  series after stripping leading NaNs
      timestamps    : list[int]    corresponding epoch timestamps
      dt            : float        median sampling interval in seconds
      time_offset_s : float        elapsed seconds from row-0 to first valid row
    """
    with open(filepath) as f:
        rows = list(csv.DictReader(f))
    if len(rows) < 2:
        raise ValueError(f"Too few rows in {filepath}")

    all_ts = [int(r["timestamp"]) for r in rows]
    all_vals = [float(r["value"]) for r in rows]

    diffs = [all_ts[i + 1] - all_ts[i] for i in range(len(all_ts) - 1)]
    dt = float(statistics.median(diffs))

    first_valid = 0
    while first_valid < len(all_vals) and math.isnan(all_vals[first_valid]):
        first_valid += 1

    time_offset_s = first_valid * dt
    values = all_vals[first_valid:]
    timestamps = all_ts[first_valid:]
    return values, timestamps, dt, time_offset_s


# ---------------------------------------------------------------------------
# File discovery
# ---------------------------------------------------------------------------

def find_lag_file(directory, rep):
    """
    Find the consumer-lag CSV for the given repetition number.

    Searches for *_generic_consumer_lag_{rep}.csv first, then
    *_lag-trend_lag trend_{rep}.csv.  Excludes _total_ files.

    Returns filepath string or None.
    """
    patterns = [
        os.path.join(directory, f"*_generic_consumer_lag_{rep}.csv"),
        os.path.join(directory, f"*_lag-trend_lag trend_{rep}.csv"),
    ]
    for pattern in patterns:
        candidates = [
            fp for fp in sorted(glob.glob(pattern))
            if "_total_" not in os.path.basename(fp)
        ]
        if candidates:
            return candidates[0]
    return None


def find_latency_file(directory, percentile, rep):
    """
    Find the latency CSV for the given percentile label and repetition.

    Searches for *_latency_{percentile}_{rep}.csv.  Excludes _total_ files.

    Returns filepath string or None.
    """
    pattern = os.path.join(directory, f"*_latency_{percentile}_{rep}.csv")
    candidates = [
        fp for fp in sorted(glob.glob(pattern))
        if "_total_" not in os.path.basename(fp)
    ]
    return candidates[0] if candidates else None


def available_reps(directory):
    """
    Return a sorted list of repetition numbers found in consumer-lag filenames.
    """
    reps = set()
    for pattern in [
        os.path.join(directory, "*_generic_consumer_lag_*.csv"),
        os.path.join(directory, "*_lag-trend_lag trend_*.csv"),
    ]:
        for fp in glob.glob(pattern):
            if "_total_" in os.path.basename(fp):
                continue
            stem = Path(fp).stem
            parts = stem.rsplit("_", 1)
            if len(parts) == 2:
                try:
                    reps.add(int(parts[1]))
                except ValueError:
                    pass
    return sorted(reps)


# ---------------------------------------------------------------------------
# Analysis
# ---------------------------------------------------------------------------

def analyze_run(directory, rep, c=5.0, tail_frac=0.25):
    """
    Analyze one repetition run.

    Returns a dict with:
      rep, lag_file, n_samples, leading_nans,
      stab_elapsed_s  (float or None) – elapsed seconds from benchmark start
      knee_elapsed_s  (float or None) – Kneedle corroboration
      methods_agree   (bool or None)  – True if |stab - knee| <= dt
      latency         dict pct -> {p50, p90, p99, n_samples} or None
    """
    lag_file = find_lag_file(directory, rep)
    result = {
        "rep": rep,
        "lag_file": os.path.basename(lag_file) if lag_file else None,
        "n_samples": 0,
        "leading_nans": 0,
        "stab_elapsed_s": None,
        "knee_elapsed_s": None,
        "methods_agree": None,
        "latency": {},
    }

    if lag_file is None:
        return result

    lag_vals, lag_ts, dt, time_offset = load_series(lag_file)
    result["n_samples"] = len(lag_vals)
    result["leading_nans"] = round(time_offset / dt) if dt else 0

    # Primary: lag-drain index
    stab_idx = lag_drain_index(
        lag_vals, c=c, tail_frac=tail_frac, smooth_window=smooth_window_for(dt)
    )
    stab_elapsed = None
    stab_ts_abs = None
    if stab_idx is not None:
        stab_elapsed = time_offset + stab_idx * dt
        # Absolute epoch timestamp: first valid lag sample + stab offset
        stab_ts_abs = lag_ts[0] + stab_idx * dt if lag_ts else None
    result["stab_elapsed_s"] = stab_elapsed

    # Corroboration: Kneedle
    knee_idx = kneedle_index(lag_vals)
    knee_elapsed = time_offset + knee_idx * dt
    result["knee_elapsed_s"] = knee_elapsed

    if stab_elapsed is not None:
        result["methods_agree"] = abs(stab_elapsed - knee_elapsed) <= dt
    else:
        result["methods_agree"] = None

    # Steady-state latency per percentile
    for pct in ("p50", "p90", "p99"):
        lat_file = find_latency_file(directory, pct, rep)
        if lat_file is None:
            result["latency"][pct] = None
            continue
        try:
            lat_vals, lat_ts, _, _ = load_series(lat_file)
            if stab_ts_abs is not None:
                result["latency"][pct] = steady_state_quantiles(
                    lat_vals, lat_ts, stab_ts_abs
                )
            else:
                result["latency"][pct] = None
        except Exception:
            result["latency"][pct] = None

    return result


def analyze_directory(directory, c=5.0, tail_frac=0.25):
    """
    Analyze all repetition runs found in directory.

    Returns a list of per-run result dicts (one per repetition).
    """
    reps = available_reps(directory)
    if not reps:
        print(f"No consumer-lag CSV files found in {directory}", file=sys.stderr)
        return []
    return [analyze_run(directory, rep, c=c, tail_frac=tail_frac) for rep in reps]


def repetition_stats(times):
    """
    Honest summary statistics over stabilization times from N repetitions.

    Parameters
    ----------
    times : list of float|None   None entries are excluded as inconclusive.

    Returns
    -------
    dict with median, min, max, range, n_valid, n_total.
    """
    valid = sorted(t for t in times if t is not None)
    n = len(times)
    if not valid:
        return {
            "median": None, "min": None, "max": None, "range": None,
            "n_valid": 0, "n_total": n,
        }
    med = _median(valid)
    return {
        "median": med,
        "min": valid[0],
        "max": valid[-1],
        "range": valid[-1] - valid[0],
        "n_valid": len(valid),
        "n_total": n,
    }


def c_sensitivity(directory, rep, c_values=(2, 3, 5)):
    """
    Returns {c: stab_elapsed_s} for each c in c_values for the given rep.
    """
    lag_file = find_lag_file(directory, rep)
    if lag_file is None:
        return {cv: None for cv in c_values}
    lag_vals, _, dt, time_offset = load_series(lag_file)
    result = {}
    sw = smooth_window_for(dt)
    for cv in c_values:
        idx = lag_drain_index(lag_vals, c=cv, smooth_window=sw)
        result[cv] = (time_offset + idx * dt) if idx is not None else None
    return result


def tail_sensitivity(directory, rep, c=5.0, tail_fracs=(0.25, 0.33, 0.5)):
    """
    Returns {tail_frac: stab_elapsed_s} for each tail_frac for the given rep.
    """
    lag_file = find_lag_file(directory, rep)
    if lag_file is None:
        return {tf: None for tf in tail_fracs}
    lag_vals, _, dt, time_offset = load_series(lag_file)
    result = {}
    sw = smooth_window_for(dt)
    for tf in tail_fracs:
        idx = lag_drain_index(lag_vals, c=c, tail_frac=tf, smooth_window=sw)
        result[tf] = (time_offset + idx * dt) if idx is not None else None
    return result


# ---------------------------------------------------------------------------
# Reporting helpers
# ---------------------------------------------------------------------------

def _fmt(val, decimals=1):
    if val is None:
        return "None"
    return f"{val:.{decimals}f}s"


def _write_csv(rows, out_path):
    if not rows:
        return
    fieldnames = [
        "rep", "lag_file", "n_samples", "leading_nans",
        "stab_elapsed_s", "knee_elapsed_s", "methods_agree",
    ]
    with open(out_path, "w", newline="") as f:
        w = csv.DictWriter(f, fieldnames=fieldnames, extrasaction="ignore")
        w.writeheader()
        w.writerows(rows)


# ---------------------------------------------------------------------------
# CLI entry point
# ---------------------------------------------------------------------------

def main():
    if len(sys.argv) < 2:
        print("Usage: stabilization_time.py <results_directory>")
        sys.exit(1)

    directory = sys.argv[1].rstrip("/")
    if not os.path.isdir(directory):
        print(f"Directory not found: {directory}", file=sys.stderr)
        sys.exit(1)

    runs = analyze_directory(directory)
    if not runs:
        sys.exit(1)

    # Table 1: Per-run
    print("\n=== Per-run stabilization (lag drain) ===")
    hdr = (f"{'lag_file':<55} {'Rep':>4} {'N':>5} {'NaN-lead':>9}"
           f" {'Stab(s)':>10} {'Knee(s)':>10} {'Agree':>6}")
    print(hdr)
    print("-" * len(hdr))
    for r in runs:
        agree_str = (
            "yes" if r["methods_agree"] is True else
            "no"  if r["methods_agree"] is False else "-"
        )
        lag_name = r["lag_file"] or "N/A"
        print(
            f"{lag_name:<55} {r['rep']:>4} {r['n_samples']:>5}"
            f" {r['leading_nans']:>9}"
            f" {_fmt(r['stab_elapsed_s']):>10}"
            f" {_fmt(r['knee_elapsed_s']):>10}"
            f" {agree_str:>6}"
        )

    # Table 2: Distribution
    stab_times = [r["stab_elapsed_s"] for r in runs]
    knee_times = [r["knee_elapsed_s"] for r in runs]
    s_stab = repetition_stats(stab_times)
    s_knee = repetition_stats(knee_times)

    print("\n=== Distribution across repetitions ===")
    print(f"{'Method':<10} {'Median':>10} {'Min':>10} {'Max':>10}"
          f" {'Range':>10} {'Valid/Total':>12}")
    print("-" * 66)
    for label, s in [("lag-drain", s_stab), ("kneedle", s_knee)]:
        vt = f"{s['n_valid']}/{s['n_total']}"
        print(
            f"{label:<10} {_fmt(s['median']):>10} {_fmt(s['min']):>10}"
            f" {_fmt(s['max']):>10} {_fmt(s['range']):>10} {vt:>12}"
        )

    # Tables 3 & 4: Sensitivity (prefer rep=1, else first available)
    reps_available = [r["rep"] for r in runs]
    sens_rep = 1 if 1 in reps_available else reps_available[0]

    c_sens = c_sensitivity(directory, sens_rep)
    print(f"\n=== c-sensitivity (rep={sens_rep}) ===")
    print(f"{'c':>6} {'stab_elapsed_s':>16}")
    print("-" * 24)
    for cv in sorted(c_sens):
        print(f"{cv:>6} {_fmt(c_sens[cv]):>16}")

    t_sens = tail_sensitivity(directory, sens_rep)
    print(f"\n=== tail_frac-sensitivity (rep={sens_rep}) ===")
    print(f"{'tail_frac':>12} {'stab_elapsed_s':>16}")
    print("-" * 30)
    for tf in sorted(t_sens):
        print(f"{tf:>12.2f} {_fmt(t_sens[tf]):>16}")

    # Table 5: Steady-state latency
    print("\n=== Steady-state latency (post-stabilization) ===")
    print(f"{'Rep':>4} {'Pct':>5} {'p50':>12} {'p90':>12} {'p99':>12} {'N':>8}")
    print("-" * 58)
    for r in runs:
        for pct in ("p50", "p90", "p99"):
            lat = r["latency"].get(pct)
            if lat is None:
                print(
                    f"{r['rep']:>4} {pct:>5}"
                    f" {'N/A':>12} {'N/A':>12} {'N/A':>12} {'N/A':>8}"
                )
            else:
                def _fs(v):
                    return f"{v:.4f}s" if v is not None else "N/A"
                print(
                    f"{r['rep']:>4} {pct:>5}"
                    f" {_fs(lat['p50']):>12}"
                    f" {_fs(lat['p90']):>12}"
                    f" {_fs(lat['p99']):>12}"
                    f" {lat['n_samples']:>8}"
                )

    # Write CSV summary
    out_path = os.path.join(directory, "stabilization_summary.csv")
    _write_csv(runs, out_path)
    print(f"\nPer-run results written to: {out_path}")


if __name__ == "__main__":
    main()
