#!/usr/bin/env python3
"""
Per-repetition SLO-test verdicts, recomputed from a result folder.

Theodolite stores one pass/fail per run (exp<N>-result), aggregated over repetitions
with the worst repetition deciding (repetitionAggregation=max). This module recomputes
the verdict of EACH repetition from the lag series, using the SLO definitions saved
next to the results (exp<N>-benchmark-configuration, exp<N>-execution-configuration):

  every SLO with queryAggregation == "trend" (lagTrend, lagTrend_shuffle, ...) is checked
  as   slope(series after the SLO's warmup)  <op>  threshold,
  with threshold = thresholdRelToLoad * load (or an absolute `threshold`) and the
  warmup taken from the execution's override when present.

A repetition FAILS if any of those SLOs fails. If the files needed are missing,
rep_failed() returns None (unknown), and callers should not mark anything.

CLI:  python3 capacity.py RUN_DIR [RUN_DIR ...]   -> per-repetition table, and a check
against the stored run-level verdict.
"""

import csv
import glob
import json
import operator
import os
import re
import sys

_OPS = {"lte": operator.le, "lt": operator.lt, "gte": operator.ge, "gt": operator.gt}
_cache = {}


def _slope(path, warmup):
    rows = []
    with open(path, newline="") as f:
        for r in csv.DictReader(f):
            try:
                rows.append((int(r["timestamp"]), float(r["value"])))
            except (ValueError, KeyError):
                continue
    if len(rows) < 2:
        return None
    t0 = rows[0][0]
    pts = [(t - t0, v) for t, v in rows if t - t0 >= warmup]
    if len(pts) < 2:
        return None
    n = len(pts)
    mx = sum(t for t, _ in pts) / n
    my = sum(v for _, v in pts) / n
    den = sum((t - mx) ** 2 for t, _ in pts)
    return sum((t - mx) * (v - my) for t, v in pts) / den if den else None


def _load_json(path):
    try:
        with open(path) as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def _experiment_id(directory, rep):
    """Experiment id (N in exp<N>_...) of the first lag file for this repetition."""
    files = sorted(glob.glob(os.path.join(directory, f"exp*_generic_*_{rep}.csv")))
    for fp in files:
        m = re.match(r"exp(\d+)_", os.path.basename(fp))
        if m:
            return m.group(1)
    return None


def repetition_checks(directory, rep):
    """[(slo name, slope, threshold, passed)] for one repetition, or None if unknown."""
    key = (os.path.abspath(directory), rep)
    if key in _cache:
        return _cache[key]
    result = None
    exp = _experiment_id(directory, rep)
    if exp is not None:
        bench = _load_json(os.path.join(directory, f"exp{exp}-benchmark-configuration"))
        execu = _load_json(os.path.join(directory, f"exp{exp}-execution-configuration"))
        if bench and execu:
            load = (execu.get("load", {}).get("loadValues") or [None])[0]
            overrides = {s["name"]: s.get("properties", {}) or {} for s in execu.get("slos", [])}
            checks = []
            for slo in bench.get("slos", []):
                props = dict(slo.get("properties", {}) or {})
                if props.get("queryAggregation") != "trend" or props.get("operator") not in _OPS:
                    continue
                props.update(overrides.get(slo["name"], {}))
                if props.get("thresholdRelToLoad") not in (None, "") and load is not None:
                    threshold = float(props["thresholdRelToLoad"]) * float(load)
                elif props.get("threshold") not in (None, ""):
                    threshold = float(props["threshold"])
                else:
                    continue
                files = sorted(glob.glob(os.path.join(
                    directory, f"exp{exp}_*_generic_{slo['name']}_{rep}.csv")))
                if not files:
                    continue
                slope = _slope(files[0], float(props.get("warmup", 0)))
                if slope is None:
                    continue
                checks.append((slo["name"], slope, threshold,
                               _OPS[props["operator"]](slope, threshold)))
            result = checks or None
    _cache[key] = result
    return result


def rep_failed(directory, rep):
    """True if the repetition failed the SLO test, False if it passed, None if unknown."""
    checks = repetition_checks(directory, rep)
    if checks is None:
        return None
    return not all(passed for *_rest, passed in checks)


def stored_verdict(directory):
    """Run-level verdict saved by Theodolite (True = passed), or None."""
    for fp in sorted(glob.glob(os.path.join(directory, "exp*-result"))):
        data = _load_json(fp)
        try:
            return bool(data["results"][0][1])
        except (TypeError, KeyError, IndexError):
            continue
    return None


def _cli(dirs):
    for d in dirs:
        reps = sorted({int(m.group(1)) for fp in glob.glob(os.path.join(d, "exp*_generic_lagTrend_*.csv"))
                       if (m := re.search(r"_(\d+)\.csv$", fp))})
        print(os.path.basename(d.rstrip("/")))
        verdicts = []
        for r in reps:
            checks = repetition_checks(d, r)
            if checks is None:
                print(f"  r{r}: unknown (missing files / configuration)")
                continue
            failed = rep_failed(d, r)
            verdicts.append(failed)
            detail = ", ".join(f"{n} {s:+.0f}/{t:.0f}" for n, s, t, _ in checks)
            print(f"  r{r}: {'FAIL' if failed else 'ok  '}  ({detail})")
        stored = stored_verdict(d)
        if stored is not None and verdicts:
            mine = not any(verdicts)
            note = "matches" if mine == stored else "DIFFERS from"
            print(f"  run: recomputed {'pass' if mine else 'fail'} {note} stored {'pass' if stored else 'fail'}")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    _cli(sys.argv[1:])
