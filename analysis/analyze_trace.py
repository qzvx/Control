"""Summarizes a Control aim trace (control-traces/aim-*.csv) into a text report.

Usage:
    python analysis/analyze_trace.py [trace.csv | trace directory] [--top N] [--rows N]

With no path it picks the newest aim-*.csv from the Donut instance's
control-traces folder. Every client tick of a bot task is one CSV row; the
report separates actual camera movement (dyaw) from what the route asked for
(des_yaw), the steering commit (steer_yaw / commit) and the gaze offsets
(drift / fix / glance) so a swing can be traced back to the layer that caused it.
"""

from __future__ import annotations

import argparse
import csv
import math
import os
import pathlib
import sys
from collections import Counter

DEFAULT_DIR = pathlib.Path(
    os.environ.get("APPDATA", "")
) / "PrismLauncher" / "instances" / "Donut" / "minecraft" / "control-traces"

FLOAT_COLS = {
    "rt_ms", "dt_ms", "yaw_in", "pitch_in", "yaw_out", "pitch_out", "dyaw", "dpitch",
    "req_yaw", "req_pitch", "steer_yaw", "steer_pitch", "des_yaw", "des_pitch", "err",
    "aim_x", "aim_z", "look", "prog", "drift", "fix", "glance", "turn_soon",
    "x", "y", "z", "speed",
}
INT_COLS = {"tick", "mdx", "mdy", "quiet", "steer_hold", "idx", "glancing", "allow_glance",
            "complex", "focus", "og", "col"}


def wrap(deg: float) -> float:
    return (deg + 180.0) % 360.0 - 180.0


def parse_rows(path: pathlib.Path):
    rows = []
    comments = []
    with path.open("r", encoding="utf-8", newline="") as f:
        lines = [line for line in f if not line.startswith("#")]
    # Comments lost by the filter above are collected separately for context.
    with path.open("r", encoding="utf-8", newline="") as f:
        for line in f:
            if line.startswith("#"):
                comments.append(line[1:].strip())
    reader = csv.DictReader(lines)
    for raw in reader:
        row = {}
        for key, value in raw.items():
            if key in FLOAT_COLS:
                row[key] = float(value) if value != "" else float("nan")
            elif key in INT_COLS:
                row[key] = int(value) if value != "" else 0
            else:
                row[key] = value
        rows.append(row)
    return rows, comments


def pct(values, q):
    if not values:
        return float("nan")
    s = sorted(values)
    k = min(len(s) - 1, max(0, int(round((len(s) - 1) * q))))
    return s[k]


def fmt(v, digits=1):
    if v is None or (isinstance(v, float) and math.isnan(v)):
        return "-"
    return f"{v:.{digits}f}"


def analyze(path: pathlib.Path, top: int = 20, show_rows: int = 25) -> str:
    rows, comments = parse_rows(path)
    out = []
    out.append(f"trace   {path}")
    out.append(f"rows    {len(rows)}  comments {len(comments)}")
    if not rows:
        return "\n".join(out)

    duration = rows[-1]["rt_ms"] / 1000.0
    out.append(f"task    {rows[0]['ev'].split(';')[0]}  duration {duration:.1f} s")
    backends = Counter(r["backend"] or "-" for r in rows)
    out.append(f"backend {dict(backends)}")

    # Event counts.
    events = Counter()
    for r in rows:
        for ev in r["ev"].split(";"):
            ev = ev.strip()
            if not ev:
                continue
            head = ev.split()[0]
            if head in ("commit", "strafe", "jump", "sprint-on", "sprint-off", "relax",
                        "glance-start", "glance-end", "glance-cut", "replan", "advance",
                        "catchup", "compact", "append", "recover", "cam-drift",
                        "aim:fallback", "aim:backend", "aim:reanchor-internal", "done",
                        "failed", "invalid", "error", "task-end"):
                events[head] += 1
    out.append("events  " + ", ".join(f"{k}={v}" for k, v in sorted(events.items())))
    commits = Counter()
    for r in rows:
        if r["commit"]:
            commits[r["commit"].split("+")[0]] += 1
    out.append("commit-reasons  " + ", ".join(f"{k}={v}" for k, v in sorted(commits.items())))
    out.append("phases  " + ", ".join(f"{k}={v}" for k, v in Counter(r["phase"] or "-" for r in rows).most_common()))

    # Actual camera yaw movement.
    dyaws = [abs(r["dyaw"]) for r in rows if not math.isnan(r["dyaw"])]
    out.append("")
    out.append("ACTUAL CAMERA YAW PER TICK (|dyaw| deg)")
    out.append("  p50 %.2f  p75 %.2f  p90 %.2f  p95 %.2f  p99 %.2f  max %.2f" % (
        pct(dyaws, 0.50), pct(dyaws, 0.75), pct(dyaws, 0.90), pct(dyaws, 0.95),
        pct(dyaws, 0.99), max(dyaws) if dyaws else float("nan")))
    for th in (1, 2, 3, 5, 10, 20, 40):
        n = sum(1 for d in dyaws if d >= th)
        out.append(f"  |dyaw| >= {th:>2}: {n:>6}  ({100.0 * n / max(1, len(dyaws)):.2f}%)")

    # Route-intent vs camera: desired yaw change per tick.
    des_jumps = []
    prev = None
    for r in rows:
        d = r["des_yaw"]
        if prev is not None and not math.isnan(d) and not math.isnan(prev):
            delta = wrap(d - prev)
            des_jumps.append((abs(delta), r["tick"], delta, r))
        prev = d
    if des_jumps:
        dj = [x[0] for x in des_jumps if x[0] > 0]
        out.append("")
        out.append("ROUTE DESIRED-YAW TARGET PER TICK (des_yaw change, where a route is active)")
        out.append("  p50 %.2f  p90 %.2f  p95 %.2f  p99 %.2f  max %.2f  ticks moving >0.5deg: %d  >5deg: %d  >15deg: %d" % (
            pct(dj, 0.50), pct(dj, 0.90), pct(dj, 0.95), pct(dj, 0.99), max(dj),
            sum(1 for x in dj if x > 0.5), sum(1 for x in dj if x > 5), sum(1 for x in dj if x > 15)))

    # Committed steer target jumps.
    steer_jumps = []
    prev = None
    for r in rows:
        s = r["steer_yaw"]
        if prev is not None and not math.isnan(s) and not math.isnan(prev):
            delta = wrap(s - prev)
            if abs(delta) > 0.05:
                steer_jumps.append((abs(delta), r["tick"], delta, r))
        prev = s
    if steer_jumps:
        sj = [x[0] for x in steer_jumps]
        out.append("")
        out.append("COMMITTED STEER TARGET CHANGES (steer_yaw jumps)")
        out.append("  count %d  p50 %.2f  p90 %.2f  max %.2f  jumps >= 10deg: %d  >= 18deg: %d" % (
            len(sj), pct(sj, 0.50), pct(sj, 0.90), max(sj),
            sum(1 for x in sj if x >= 10), sum(1 for x in sj if x >= 18)))

    # Glance summary.
    glance_starts = [r for r in rows if "glance-start" in r["ev"]]
    if glance_starts:
        amps = []
        for r in glance_starts:
            ev = [e for e in r["ev"].split(";") if e.startswith("glance-start")][0]
            for part in ev.split():
                if part.startswith("target="):
                    try:
                        amps.append(abs(float(part.split("=")[1])))
                    except ValueError:
                        pass
        out.append("")
        out.append("GLANCES  started %d, cut early %d, finished %d, peak target |yaw| p50 %.1f max %.1f" % (
            len(glance_starts), events["glance-cut"], events["glance-end"],
            pct(amps, 0.5) if amps else 0.0, max(amps) if amps else 0.0))
        peak_glance = max((abs(r["glance"]) for r in rows if not math.isnan(r["glance"])), default=0.0)
        out.append(f"  largest applied glance offset in trace: {peak_glance:.1f} deg")

    # Largest actual swings.
    out.append("")
    out.append(f"LARGEST ACTUAL YAW MOVES (top {top})")
    out.append("  tick  dyaw   yaw_in>yaw_out  des  req  steer commit  glance keys       ev")
    ranked = [r for r in rows if not math.isnan(r["dyaw"])]
    ranked.sort(key=lambda r: -abs(r["dyaw"]))
    for r in ranked[:top]:
        out.append("  %4d %6.1f  %7.1f>%7.1f  %s  %s  %s %-10s %5s %-10s %s" % (
            r["tick"], r["dyaw"], r["yaw_in"], r["yaw_out"], fmt(r["des_yaw"]),
            fmt(r["req_yaw"]), fmt(r["steer_yaw"]), r["commit"] or "-", fmt(r["glance"], 1),
            r["key_down"] or "-", r["ev"]))

    # Desired-yaw target jumps, ranked. These show the route itself swinging.
    if des_jumps:
        out.append("")
        out.append(f"LARGEST ROUTE TARGET JUMPS (des_yaw change, top {top})")
        out.append("  tick   d_des  des  aim_x aim_z look prog  idx move   from/to")
        for d, tick, delta, r in sorted(des_jumps, key=lambda x: -x[0])[:top]:
            out.append("  %4d %6.1f  %s  %s %s %s %s  %3d %-8s %s > %s" % (
                r["tick"], delta, fmt(r["des_yaw"]), fmt(r["aim_x"], 2), fmt(r["aim_z"], 2),
                fmt(r["look"], 2), fmt(r["prog"], 2), r["idx"], r["move"] or "-",
                r["from"] or "-", r["to"] or "-"))

    # Steer target jumps ranked.
    if steer_jumps:
        out.append("")
        out.append(f"LARGEST STEER COMMITS (top {top})")
        out.append("  tick  d_steer commit                     err   ev")
        for d, tick, delta, r in sorted(steer_jumps, key=lambda x: -x[0])[:top]:
            out.append("  %4d %7.1f %-26s %5s  %s" % (
                r["tick"], delta, r["commit"] or "-", fmt(r["err"]), r["ev"]))

    # Attribution of actual large moves by same-tick events.
    out.append("")
    out.append("ATTRIBUTION OF ACTUAL MOVES (|dyaw| >= 2 deg): events on the tick of the move")
    buckets = Counter()
    total = 0
    for r in rows:
        if math.isnan(r["dyaw"]) or abs(r["dyaw"]) < 2.0:
            continue
        total += 1
        ev = r["ev"]
        tags = []
        for key, label in (("commit", "commit"), ("glance-start", "glance-start"),
                           ("glance-cut", "glance-cut"), ("glance-end", "glance-end"),
                           ("advance", "advance"), ("catchup", "advance"),
                           ("replan", "replan"), ("jump", "jump"), ("strafe", "strafe"),
                           ("relax", "relax"), ("recover", "recover"), ("cam-drift", "cam-drift"),
                           ("aim:fallback", "aim-fallback")):
            if key in ev:
                tags.append(label)
        if not tags:
            if r["glancing"]:
                tags.append("during-glance")
            elif r["quiet"]:
                tags.append("aim-quiet(coasting)")
            else:
                tags.append("none(aim-model)-req=" + (r["backend"] or "-"))
        buckets[" + ".join(sorted(set(tags)))] += 1
    out.append(f"  ticks with move: {total}")
    for k, v in buckets.most_common(15):
        out.append(f"  {v:>5}  {k}")

    # Top ranked desired jumps by cause.
    out.append("")
    out.append("ROUTE TARGET JUMP CAUSES (des_yaw change >= 5 deg between consecutive ticks)")
    causes = Counter()
    for d, tick, delta, r in des_jumps:
        if d < 5.0:
            continue
        ev = r["ev"]
        tags = []
        if "advance" in ev or "catchup" in ev:
            tags.append("move-advance")
        if "commit" in ev:
            tags.append("commit-same-tick")
        if "replan" in ev or "append" in ev or "compact" in ev:
            tags.append("path-change")
        if not tags:
            tags.append("target-moved-without-path-change")
        causes[" + ".join(tags)] += 1
    for k, v in causes.most_common():
        out.append(f"  {v:>5}  {k}")

    # Ordered event timeline for large actual or desired swings.
    timeline = []
    for i, r in enumerate(rows):
        big_cam = not math.isnan(r["dyaw"]) and abs(r["dyaw"]) >= 5.0
        big_des = False
        if i > 0:
            a, b = rows[i - 1]["des_yaw"], r["des_yaw"]
            if not math.isnan(a) and not math.isnan(b) and abs(wrap(b - a)) >= 5.0:
                big_des = True
        if big_cam or big_des:
            timeline.append(r)
    out.append("")
    out.append(f"TIMELINE OF SIGNIFICANT TICKS (|dyaw| >= 5 or des_yaw jump >= 5), first {show_rows}")
    out.append("  tick  dyaw  yaw_out  des  req  steer commit    err  glance keys  phase idx move  prog   ev")
    for r in timeline[:show_rows]:
        out.append("  %4d %5.1f %8.1f %s %s %s %-9s %4s %5s %-5s %-6s %3d %-7s %s  %s" % (
            r["tick"], r["dyaw"], r["yaw_out"], fmt(r["des_yaw"]), fmt(r["req_yaw"]),
            fmt(r["steer_yaw"]), r["commit"] or "-", fmt(r["err"]), fmt(r["glance"], 1),
            r["key_down"] or "-", r["phase"] or "-", r["idx"], r["move"] or "-",
            fmt(r["prog"], 2), r["ev"]))
    if len(timeline) > show_rows:
        out.append(f"  ... {len(timeline) - show_rows} more significant ticks")

    # Direction reversals in actual camera movement, outside of commits/advances.
    out.append("")
    out.append("CAMERA DIRECTION REVERSALS (sign flips of dyaw with both moves >= 1 deg)")
    reversals = []
    for i in range(2, len(rows)):
        a, b, c = rows[i - 2]["dyaw"], rows[i - 1]["dyaw"], rows[i]["dyaw"]
        if any(math.isnan(v) for v in (a, b, c)):
            continue
        if abs(b) >= 1.0 and abs(c) >= 1.0 and b * c < 0:
            reversals.append((abs(b) + abs(c), rows[i]["tick"], b, c, rows[i]))
    out.append(f"  count {len(reversals)}")
    for mag, tick, b, c, r in sorted(reversals, key=lambda x: -x[0])[:min(top, 12)]:
        out.append("  tick %4d  %+6.1f then %+6.1f  req=%s steer=%s glance=%s keys=%s ev=%s" % (
            tick, b, c, fmt(r["req_yaw"]), fmt(r["steer_yaw"]), fmt(r["glance"], 1),
            r["key_down"] or "-", r["ev"]))

    if comments:
        out.append("")
        out.append(f"COMMENTS ({len(comments)})")
        for c in comments[:10]:
            out.append("  " + c[:240])
    return "\n".join(out)


def resolve_target(arg: str | None) -> pathlib.Path:
    if arg:
        p = pathlib.Path(arg)
        if p.is_dir():
            files = sorted(p.glob("aim-*.csv"), key=lambda f: f.stat().st_mtime)
            if not files:
                sys.exit(f"no aim-*.csv in {p}")
            return files[-1]
        return p
    if not DEFAULT_DIR.exists():
        sys.exit(f"trace folder not found: {DEFAULT_DIR}; pass a trace file or folder")
    files = sorted(DEFAULT_DIR.glob("aim-*.csv"), key=lambda f: f.stat().st_mtime)
    if not files:
        sys.exit(f"no aim-*.csv in {DEFAULT_DIR}")
    return files[-1]


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("path", nargs="?", help="trace CSV or directory (default: newest in the Donut instance)")
    ap.add_argument("--top", type=int, default=15, help="table size for ranked lists")
    ap.add_argument("--rows", type=int, default=25, help="timeline rows")
    ap.add_argument("--out", help="also write the report to this text file")
    args = ap.parse_args(argv)
    target = resolve_target(args.path)
    text = analyze(target, args.top, args.rows)
    print(text)
    if args.out:
        pathlib.Path(args.out).write_text(text + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
