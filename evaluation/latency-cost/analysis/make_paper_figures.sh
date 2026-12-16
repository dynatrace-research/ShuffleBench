#!/bin/bash
# Regenerate the paper's data figures (Figures 3-6) from the raw results.
# The output was checked pixel-identical to the paper's figures on 2026-12-16.
#
# Usage: make_paper_figures.sh [output-dir]   (default: ../figures)
set -euo pipefail
cd "$(dirname "$0")"
O=${1:-../figures}
mkdir -p "$O"

P="python3 plot_cost_delay_scatter.py"
COMMON=(--log-y --cdp-levels 0 --drop-failed --pareto --pareto-labels none --no-key
        --no-ceiling-label --height 1.5 --font-scale 0.72 --marker-scale 0.45
        --xlabel 'Workers $W$' --ylabel Latency --legend none)
FIRST=(--width 2.07 --margins 0.6,0.36,0.05,0.17)                 # panel (a): y labels
REST=(--width 1.57 --margins 0.1,0.36,0.05,0.17 --hide-y-labels)  # panels (b-d)

# Figure 3: stateless latency-cost fronts
SL=(--campaign stateless43 --ymin 1 --ymax 22000 --min-only "Spark micro-batch")
$P "${SL[@]}" --load 1M --only p50 --xmin 2.5 "${COMMON[@]}" "${FIRST[@]}" --output "$O/stateless_cdp_p50_1M.pdf"
$P "${SL[@]}" --load 1M --only p99 --xmin 2.5 "${COMMON[@]}" "${REST[@]}"  --output "$O/stateless_cdp_p99_1M.pdf"
$P "${SL[@]}" --load 2M --only p50 --xmin 5.5 "${COMMON[@]}" "${REST[@]}"  --output "$O/stateless_cdp_p50_2M.pdf"
$P "${SL[@]}" --load 2M --only p99 --xmin 5.5 "${COMMON[@]}" "${REST[@]}"  --output "$O/stateless_cdp_p99_2M.pdf"

# Figure 4: stateful latency-cost fronts, (a, b) exactly-once state, (c, d) at-least-once state
SF=(--load 500k --xmin 3.5 --ymin 5)
$P --campaign stateful      "${SF[@]}" --only p50 --ymax 10000 "${COMMON[@]}" "${FIRST[@]}" \
   --legend-file "$O/legend_cdp.pdf" --output "$O/stateful_cdp_p50.pdf"
$P --campaign stateful      "${SF[@]}" --only p99 --ymax 10000 "${COMMON[@]}" "${REST[@]}" --output "$O/stateful_cdp_p99.pdf"
$P --campaign stateful-alos "${SF[@]}" --only p50 --ymax 22000 "${COMMON[@]}" "${REST[@]}" --output "$O/stateful_alos_cdp_p50.pdf"
$P --campaign stateful-alos "${SF[@]}" --only p99 --ymax 22000 "${COMMON[@]}" "${REST[@]}" --output "$O/stateful_alos_cdp_p99.pdf"

# Figure 5: stateful worker CPU; Figure 6: Spark-RTM epoch-length sweep
python3 plot_cpu_workers.py --output "$O/stateful_cpu.pdf"
rm -f "$O/stateful_cpu.png"   # preview the script writes alongside; not used by the paper
python3 plot_interval_sweep.py --height 1.68 --output "$O/interval_sweep.pdf"
