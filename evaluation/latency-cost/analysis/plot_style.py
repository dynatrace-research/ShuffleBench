"""Shared visual style for the paper's latency / cost-delay box plots."""

from matplotlib.colors import to_rgb
from matplotlib.patches import Rectangle
from matplotlib.ticker import FuncFormatter

# Neutral ink / chrome colours (text never wears a series colour).
INK = "#1F2328"
MUTED = "#656D76"
RULE = "#C9CED6"        # axis lines, group brackets
GRID = "#E6E9ED"        # hairline grid
BAND = "#F6F8FA"        # soft background band behind a group
SURFACE = "#FFFFFF"
FAIL = "#D62728"        # red outline: repetition that failed the SLO test
CDP_ZORDER = 1.5          # reference lines: above grid (0.5) and bands (0), below boxes (3+)
CEILING_MS = 10_000.0   # top of the latency histogram: values here are lower bounds


def tint(color, strength=0.30):
    return tuple(strength * c + (1 - strength) for c in to_rgb(color))


def fmt_latency(ms):
    if ms >= CEILING_MS * 0.999:
        return "≥10 s"
    return f"{ms:.0f} ms" if ms < 1000 else f"{ms / 1000:.1f} s"


def axis_latency(ms, _pos=None):
    if ms >= 1000:
        return f"{ms / 1000:g} s"
    return f"{ms:g} ms"


LATENCY_FORMATTER = FuncFormatter(axis_latency)


def axis_compact(value, _pos=None):
    """0 / 500 / 1K / 10K / 1M style tick labels."""
    a = abs(value)
    if a >= 1_000_000:
        return f"{value / 1_000_000:g}M"
    if a >= 1_000:
        return f"{value / 1_000:g}K"
    return f"{value:g}"


COMPACT_FORMATTER = FuncFormatter(axis_compact)


def fmt_cdp(value):
    """CDP value with 3 significant digits: 720 / 1.44K / 5.76K."""
    return f"{value / 1000:.3g}K" if abs(value) >= 1000 else f"{value:.3g}"


def draw_box(ax, x, st, color, width, diamond_ms=6.5, show_p99=True, failed=False,
             diamond_edge=1.2):
    """Box p25-p75, median line, whiskers p05-p95, p99 diamond with a surface ring."""
    ax.add_patch(Rectangle((x - width / 2, st["p25"]), width, st["p75"] - st["p25"],
                           facecolor=tint(color), edgecolor=FAIL if failed else color,
                           linewidth=1.8 if failed else 1.0, zorder=3))
    ax.plot([x - width / 2, x + width / 2], [st["p50"]] * 2, color=INK,
            linewidth=1.8, solid_capstyle="butt", zorder=4)
    for lo, hi in ((st["p05"], st["p25"]), (st["p75"], st["p95"])):
        ax.plot([x, x], [lo, hi], color=color, linewidth=1.0, zorder=3)
    for y in (st["p05"], st["p95"]):
        ax.plot([x - width / 4, x + width / 4], [y, y], color=color, linewidth=1.0, zorder=3)
    if show_p99:
        ax.plot([x], [st["p99"]], marker="D", markersize=diamond_ms, markerfacecolor=color,
                markeredgecolor=FAIL if failed else SURFACE,
                markeredgewidth=1.6 if failed else diamond_edge, linestyle="none", zorder=5)


def draw_rep_dots(ax, x, ys, width, failed=None):
    """One ringed dot per repetition (that repetition's p99), spread inside the box width.

    `failed[i]` truthy -> red outline (that repetition failed the SLO test)."""
    n = len(ys)
    xs = [x + (i - (n - 1) / 2) * (width * 0.7 / max(n - 1, 1)) for i in range(n)]
    for xi, yi, bad in zip(xs, ys, failed if failed is not None else [False] * n):
        ax.plot([xi], [yi], linestyle="none", marker="o", markersize=4.5 if not bad else 5.0,
                markerfacecolor=SURFACE, markeredgecolor=FAIL if bad else INK,
                markeredgewidth=1.6 if bad else 0.9, zorder=6)


def style_axes(ax, grid_axis="y"):
    """Recessive chrome: no top/right spines, hairline grid, muted tick labels."""
    for side in ("top", "right"):
        ax.spines[side].set_visible(False)
    for side in ("left", "bottom"):
        ax.spines[side].set_color(RULE)
        ax.spines[side].set_linewidth(0.8)
    if grid_axis:
        ax.grid(True, axis=grid_axis, color=GRID, linewidth=0.8, linestyle="-")
    ax.set_axisbelow(True)
    ax.tick_params(axis="y", colors=MUTED, length=3, color=RULE)
    ax.tick_params(axis="x", labelcolor=INK, color=RULE)


def group_bracket(fig, ax, x0, x1, title, group_xs, gap=0.012, fontsize=9):
    """Hairline bracket + title just below the tick labels located at `group_xs`.

    Call after tight_layout (and after set_xticks / set_xticklabels): the bracket sits
    at the measured bottom of this group's tick labels only.
    """
    fig.canvas.draw()
    renderer = fig.canvas.get_renderer()
    keep = set(group_xs)
    lowest = min(lbl.get_window_extent(renderer).y0
                 for x, lbl in zip(ax.get_xticks(), ax.get_xticklabels()) if x in keep)
    y_line = ax.transAxes.inverted().transform((0, lowest))[1] - gap
    tr = ax.get_xaxis_transform()
    ax.plot([x0, x1], [y_line, y_line], transform=tr, color=RULE, linewidth=1.0,
            clip_on=False, solid_capstyle="butt")
    ax.text((x0 + x1) / 2, y_line - 0.012, title, transform=tr, ha="center", va="top",
            fontsize=fontsize, color=INK)


FAIL_KEY = "red outline = failed SLO test"
