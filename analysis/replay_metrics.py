#!/usr/bin/env python3
"""Compute movement and aim metrics from ReplayExtractor output.

Usage:
    python analysis/replay_metrics.py <extract-dir> [--out <report-dir>]

Reads every subdirectory containing meta.json, ticks.jsonl, subtick.jsonl and
events.jsonl. Writes metrics.json and a self-contained report.html.
"""

from __future__ import annotations

import argparse
import html
import json
import math
from collections import Counter
from pathlib import Path

SPEED_STOP = 0.02
SPEED_MOVING = 0.05
SPRINT_SPEED = 0.26
STRAFE_DEGREES = 20.0
BACK_DEGREES = 110.0
YAW_TURN_EPS = 0.05
PITCH_TURN_EPS = 0.05


def wrap_degrees(angle: float) -> float:
    while angle > 180.0:
        angle -= 360.0
    while angle < -180.0:
        angle += 360.0
    return angle


def percentile(values: list[float], p: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    index = (len(ordered) - 1) * p / 100.0
    low = math.floor(index)
    high = math.ceil(index)
    if low == high:
        return ordered[low]
    return ordered[low] + (ordered[high] - ordered[low]) * (index - low)


def summary(values: list[float]) -> dict:
    if not values:
        return {"count": 0}
    return {
        "count": len(values),
        "mean": round(sum(values) / len(values), 4),
        "p50": round(percentile(values, 50), 4),
        "p75": round(percentile(values, 75), 4),
        "p90": round(percentile(values, 90), 4),
        "p95": round(percentile(values, 95), 4),
        "p99": round(percentile(values, 99), 4),
        "min": round(min(values), 4),
        "max": round(max(values), 4),
    }


def read_jsonl(path: Path) -> list[dict]:
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def runs_where(flags: list[bool]) -> list[tuple[int, int]]:
    runs: list[tuple[int, int]] = []
    start = None
    for index, flag in enumerate(flags):
        if flag and start is None:
            start = index
        elif not flag and start is not None:
            runs.append((start, index - start))
            start = None
    if start is not None:
        runs.append((start, len(flags) - start))
    return runs


def analyze_replay(directory: Path) -> dict:
    meta = json.loads((directory / "meta.json").read_text(encoding="utf-8"))
    ticks = read_jsonl(directory / "ticks.jsonl")
    subtick = read_jsonl(directory / "subtick.jsonl")
    events = read_jsonl(directory / "events.jsonl")
    positioned = [t for t in ticks if t.get("hasPos")]
    count = len(positioned)
    if count == 0:
        return {"slug": directory.name, "error": "no positioned ticks"}

    speeds = [math.hypot(t["dx"], t["dz"]) for t in positioned]
    moving_speeds = [s for s in speeds if s > SPEED_MOVING]
    on_ground = [bool(t.get("onGround")) for t in positioned]
    grounded = [t for t, ground in zip(positioned, on_ground) if ground]
    airborne = [t for t, ground in zip(positioned, on_ground) if not ground]

    def mean_speed(rows: list[dict]) -> float | None:
        values = [math.hypot(t["dx"], t["dz"]) for t in rows if math.hypot(t["dx"], t["dz"]) > SPEED_MOVING]
        return round(sum(values) / len(values), 4) if values else None

    ground_speeds = [s for s, ground in zip(speeds, on_ground) if ground and s > SPEED_MOVING]
    air_speeds = [s for s, ground in zip(speeds, on_ground) if not ground and s > SPEED_MOVING]

    stop_runs = runs_where([s <= SPEED_STOP for s in speeds])
    air_runs = runs_where([not ground for ground in on_ground])

    # A jump is an airborne run whose first airborne tick rises quickly.
    jumps: list[tuple[int, int]] = []
    for start, length in air_runs:
        nxt = positioned[min(start + 1, count - 1)]
        if nxt["dy"] > 0.25:
            jumps.append((start, length))
    jump_gaps = [b[0] - a[0] for a, b in zip(jumps, jumps[1:])]
    jump_ground_gaps = [b[0] - (a[0] + a[1]) for a, b in zip(jumps, jumps[1:])]
    jump_lengths = [length for _, length in jumps]

    # Grounded ticks that dip well below sprint speed between two grounded ticks.
    dip_flags = []
    for index in range(1, count - 1):
        speed = speeds[index]
        dip_flags.append(
            on_ground[index - 1]
            and on_ground[index]
            and on_ground[index + 1]
            and 0.03 < speed < SPRINT_SPEED
        )
    dip_runs = runs_where(dip_flags)
    dip_lengths = [length for _, length in dip_runs]
    dip_gaps = [b[0] - a[0] for a, b in zip(dip_runs, dip_runs[1:])]

    sprint_runs = runs_where([bool(t.get("sprinting")) for t in positioned])
    sneaking_ticks = sum(1 for t in positioned if t.get("sneaking"))
    swimming_ticks = sum(1 for t in positioned if t.get("swimming"))

    abs_dyaw = [abs(t["dyaw"]) for t in positioned]
    abs_dpitch = [abs(t["dpitch"]) for t in positioned]
    yaw_signs = [1 if t["dyaw"] > YAW_TURN_EPS else -1 for t in positioned if abs(t["dyaw"]) > YAW_TURN_EPS]
    yaw_flips = sum(1 for a, b in zip(yaw_signs, yaw_signs[1:]) if a != b)

    heading_offsets: list[float] = []
    back_ticks = 0
    for t in positioned:
        speed = math.hypot(t["dx"], t["dz"])
        if speed <= SPEED_MOVING:
            continue
        heading = math.degrees(math.atan2(-t["dx"], t["dz"]))
        offset = abs(wrap_degrees(heading - t["yaw"]))
        heading_offsets.append(offset)
        if offset > BACK_DEGREES:
            back_ticks += 1

    accel = []
    for previous, current in zip(positioned, positioned[1:]):
        if previous.get("onGround") and current.get("onGround"):
            accel.append(
                abs(math.hypot(current["dx"], current["dz"]) - math.hypot(previous["dx"], previous["dz"]))
            )

    turn_still = sum(
        1
        for t in positioned
        if math.hypot(t["dx"], t["dz"]) <= SPEED_STOP
        and (abs(t["dyaw"]) > 0.01 or abs(t["dpitch"]) > 0.01)
    )

    def bin_counts(values: list[float], edges: list[float]) -> dict[str, int]:
        out: dict[str, int] = {}
        for low, high in zip(edges, edges[1:]):
            label = f"{low:g}-{high:g}" if high < float("inf") else f"{low:g}+"
            out[label] = sum(1 for v in values if low <= v < high)
        return out

    # Sub-tick camera data: how much a tick moves between its own samples.
    subtick_by_tick: dict[int, list[dict]] = {}
    for row in subtick:
        subtick_by_tick.setdefault(row["tick"], []).append(row)
    samples_per_tick = [len(rows) for rows in subtick_by_tick.values()]
    subtick_turn_ticks = 0
    subtick_single_jump = 0
    subtick_dyaw: list[float] = []
    subtick_dpitch: list[float] = []
    for rows in subtick_by_tick.values():
        rows = sorted(rows, key=lambda r: r["idx"])
        deltas_yaw = []
        deltas_pitch = []
        for a, b in zip(rows, rows[1:]):
            dy = abs(wrap_degrees(b["yaw"] - a["yaw"]))
            dp = abs(b["pitch"] - a["pitch"])
            deltas_yaw.append(dy)
            deltas_pitch.append(dp)
            subtick_dyaw.append(dy)
            subtick_dpitch.append(dp)
        total_yaw = sum(deltas_yaw)
        if total_yaw > YAW_TURN_EPS:
            subtick_turn_ticks += 1
            if max(deltas_yaw) > 0.8 * total_yaw:
                subtick_single_jump += 1

    event_counts = Counter(e["type"] for e in events)
    local_swings = sum(1 for e in events if e["type"] == "swing" and e.get("local"))
    flag_events = sum(1 for e in events if e["type"] == "flags")
    held_changes = sum(1 for e in events if e["type"] == "held_slot" and not e.get("snapshot"))
    break_ticks = sum(1 for t in positioned if t.get("breakStage", -1) >= 0)
    pos_sync_ticks = sum(1 for t in positioned if t.get("posSync"))
    main_hands = Counter(t.get("mainHand", "unknown") for t in positioned)

    return {
        "slug": directory.name,
        "username": meta.get("username"),
        "ticks": len(ticks),
        "durationSeconds": round(len(ticks) / 20.0, 2),
        "positionedTicks": count,
        "distanceBlocks": round(sum(speeds), 2),
        "decodeFailures": meta.get("decodeFailures", {}),
        "movement": {
            "speedMoving": summary(moving_speeds),
            "speedGround": summary(ground_speeds),
            "speedAir": summary(air_speeds),
            "onGroundFraction": round(sum(on_ground) / count, 4),
            "sprintTickFraction": round(sum(1 for t in positioned if t.get("sprinting")) / count, 4),
            "sneakTickFraction": round(sneaking_ticks / count, 4),
            "swimTickFraction": round(swimming_ticks / count, 4),
            "stopEpisodes": len(stop_runs),
            "stopTicks": sum(length for _, length in stop_runs),
            "sprintEpisodes": len(sprint_runs),
            "sprintLongestTicks": max((length for _, length in sprint_runs), default=0),
            "airborneEpisodes": len(air_runs),
            "airborneLengths": dict(sorted(Counter(length for _, length in air_runs).items())),
            "jumps": len(jumps),
            "jumpLengths": dict(sorted(Counter(jump_lengths).items())),
            "jumpStartGapTicks": summary(jump_gaps),
            "jumpChainedFraction": round(
                sum(1 for g in jump_ground_gaps if g <= 3) / len(jump_ground_gaps), 4
            ) if jump_ground_gaps else 0.0,
            "jumpGroundGapTicks": summary(jump_ground_gaps),
            "groundDipEpisodes": len(dip_runs),
            "groundDipLengths": dict(sorted(Counter(dip_lengths).items())),
            "groundDipGapTicks": summary(dip_gaps),
            "headingOffsetDegrees": summary(heading_offsets),
            "strafeTickFraction": round(
                sum(1 for o in heading_offsets if o > STRAFE_DEGREES) / max(1, len(heading_offsets)), 4
            ),
            "backwardTicks": back_ticks,
            "groundSpeedChange": summary(accel),
            "posSyncTicks": pos_sync_ticks,
            "breakTicks": break_ticks,
        },
        "aim": {
            "absYawDelta": summary(abs_dyaw),
            "absPitchDelta": summary(abs_dpitch),
            "yawStillFraction": round(sum(1 for v in abs_dyaw if v <= 0.001) / count, 4),
            "yawMovingFraction": round(sum(1 for v in abs_dyaw if v > 0.01) / count, 4),
            "pitchMovingFraction": round(sum(1 for v in abs_dpitch if v > 0.01) / count, 4),
            "yawDeltaBins": bin_counts(abs_dyaw, [0.0, 0.001, 0.1, 0.5, 2.0, 5.0, 20.0, float("inf")]),
            "yawSignFlips": yaw_flips,
            "yawTurnTicks": len(yaw_signs),
            "yawFlipRate": round(yaw_flips / max(1, len(yaw_signs)), 4),
            "yawLargeTicksOver5": sum(1 for v in abs_dyaw if v > 5.0),
            "yawLargeTicksOver20": sum(1 for v in abs_dyaw if v > 20.0),
            "pitchLargeTicksOver5": sum(1 for v in abs_dpitch if v > 5.0),
            "turningWhileStillTicks": turn_still,
            "subTickSamplesPerTick": dict(sorted(Counter(samples_per_tick).items())),
            "subTickAbsYawStep": summary(subtick_dyaw),
            "subTickAbsPitchStep": summary(subtick_dpitch),
            "subTickTurnTicks": subtick_turn_ticks,
            "subTickSingleJumpFraction": round(subtick_single_jump / max(1, subtick_turn_ticks), 4),
        },
        "events": {
            "counts": dict(event_counts),
            "localSwings": local_swings,
            "flagChanges": flag_events,
            "heldSlotChanges": held_changes,
            "blockUpdates": event_counts.get("block_update", 0),
            "mainHandTicks": dict(main_hands),
        },
    }


def find_replay_dirs(root: Path) -> list[Path]:
    index_file = root / "index.json"
    if index_file.exists():
        index = json.loads(index_file.read_text(encoding="utf-8"))
        dirs = [Path(entry["dir"]) for entry in index.values()]
        if all(d.exists() for d in dirs):
            return dirs
    return sorted(p.parent for p in root.glob("*/meta.json"))


def metric(value) -> str:
    if value is None:
        return "-"
    if isinstance(value, float):
        if value == 0:
            return "0"
        if abs(value) < 0.01:
            return f"{value:.4f}"
        return f"{value:.2f}"
    return html.escape(str(value))


def table(headers: list[str], rows: list[list[str]]) -> str:
    head = "".join(f"<th>{html.escape(h)}</th>" for h in headers)
    body = "".join("<tr>" + "".join(f"<td>{cell}</td>" for cell in row) + "</tr>" for row in rows)
    return f"<table><thead><tr>{head}</tr></thead><tbody>{body}</tbody></table>"


def bar_chart(title: str, labels: list[str], series: list[tuple[str, list[float]]], unit: str = "") -> str:
    width = 520
    height = 180
    left = 48
    bottom = 34
    top = 18
    right = 12
    plot_w = width - left - right
    plot_h = height - top - bottom
    peak = max([value for _, values in series for value in values] + [1e-9])
    group_w = plot_w / max(1, len(labels))
    bar_w = group_w * 0.72 / max(1, len(series))
    parts = [f'<figure class="chart"><figcaption>{html.escape(title)}</figcaption><svg viewBox="0 0 {width} {height}" role="img">']
    for tick in range(5):
        value = peak * tick / 4
        y = top + plot_h - plot_h * tick / 4
        parts.append(f'<line x1="{left}" y1="{y:.1f}" x2="{width - right}" y2="{y:.1f}" class="grid"/>')
        parts.append(f'<text x="{left - 6}" y="{y + 4:.1f}" class="axis" text-anchor="end">{metric(value)}</text>')
    colors = ["#4c78a8", "#f58518", "#54a24b", "#e45756", "#72b7b2", "#b279a2"]
    for group, label in enumerate(labels):
        base_x = left + group * group_w + group_w * 0.14
        for index, (_, values) in enumerate(series):
            value = values[group]
            h = plot_h * value / peak
            x = base_x + index * bar_w
            y = top + plot_h - h
            parts.append(
                f'<rect x="{x:.1f}" y="{y:.1f}" width="{max(1.0, bar_w - 1):.1f}" height="{h:.1f}" fill="{colors[index % len(colors)]}"><title>{html.escape(label)} {metric(value)}{unit}</title></rect>'
            )
        parts.append(f'<text x="{left + (group + 0.5) * group_w:.1f}" y="{height - 12}" class="axis" text-anchor="middle">{html.escape(label)}</text>')
    legend = "".join(
        f'<span><i style="background:{colors[i % len(colors)]}"></i>{html.escape(name)}</span>'
        for i, (name, _) in enumerate(series)
    )
    parts.append("</svg>")
    parts.append(f'<div class="legend">{legend}</div></figure>')
    return "".join(parts)


def render_report(results: list[dict], out_path: Path) -> None:
    names = [r["slug"] for r in results if "error" not in r]
    valid = [r for r in results if "error" not in r]

    def row(label: str, getter) -> list[str]:
        return [html.escape(label)] + [metric(getter(r)) for r in valid]

    movement_rows = [
        row("Ticks", lambda r: r["ticks"]),
        row("Duration (s)", lambda r: r["durationSeconds"]),
        row("Distance (blocks)", lambda r: r["distanceBlocks"]),
        row("Mean moving speed (b/t)", lambda r: r["movement"]["speedMoving"].get("mean")),
        row("Speed p90 (b/t)", lambda r: r["movement"]["speedMoving"].get("p90")),
        row("Speed max (b/t)", lambda r: r["movement"]["speedMoving"].get("max")),
        row("Ground mean speed", lambda r: r["movement"]["speedGround"].get("mean")),
        row("Air mean speed", lambda r: r["movement"]["speedAir"].get("mean")),
        row("On ground fraction", lambda r: r["movement"]["onGroundFraction"]),
        row("Sprint tick fraction", lambda r: r["movement"]["sprintTickFraction"]),
        row("Sneak tick fraction", lambda r: r["movement"]["sneakTickFraction"]),
        row("Swim tick fraction", lambda r: r["movement"]["swimTickFraction"]),
        row("Stop episodes", lambda r: r["movement"]["stopEpisodes"]),
        row("Sprint episodes", lambda r: r["movement"]["sprintEpisodes"]),
        row("Longest sprint (ticks)", lambda r: r["movement"]["sprintLongestTicks"]),
        row("Jumps", lambda r: r["movement"]["jumps"]),
        row("Jump start gap p50 (ticks)", lambda r: r["movement"]["jumpStartGapTicks"].get("p50")),
        row("Jump start gap p75 (ticks)", lambda r: r["movement"]["jumpStartGapTicks"].get("p75")),
        row("Chained jump fraction", lambda r: r["movement"]["jumpChainedFraction"]),
        row("Ground dip episodes", lambda r: r["movement"]["groundDipEpisodes"]),
        row("Ground dip gap p50", lambda r: r["movement"]["groundDipGapTicks"].get("p50")),
        row("Heading offset p50 (deg)", lambda r: r["movement"]["headingOffsetDegrees"].get("p50")),
        row("Heading offset p90 (deg)", lambda r: r["movement"]["headingOffsetDegrees"].get("p90")),
        row("Strafe tick fraction", lambda r: r["movement"]["strafeTickFraction"]),
        row("Backward ticks", lambda r: r["movement"]["backwardTicks"]),
        row("Ground speed change p90", lambda r: r["movement"]["groundSpeedChange"].get("p90")),
    ]
    aim_rows = [
        row("Yaw delta p50 (deg)", lambda r: r["aim"]["absYawDelta"].get("p50")),
        row("Yaw delta p75 (deg)", lambda r: r["aim"]["absYawDelta"].get("p75")),
        row("Yaw delta p90 (deg)", lambda r: r["aim"]["absYawDelta"].get("p90")),
        row("Yaw delta p99 (deg)", lambda r: r["aim"]["absYawDelta"].get("p99")),
        row("Pitch delta p50 (deg)", lambda r: r["aim"]["absPitchDelta"].get("p50")),
        row("Pitch delta p90 (deg)", lambda r: r["aim"]["absPitchDelta"].get("p90")),
        row("Yaw still fraction", lambda r: r["aim"]["yawStillFraction"]),
        row("Yaw moving fraction", lambda r: r["aim"]["yawMovingFraction"]),
        row("Pitch moving fraction", lambda r: r["aim"]["pitchMovingFraction"]),
        row("Yaw sign flip rate", lambda r: r["aim"]["yawFlipRate"]),
        row("Ticks yaw > 5 deg", lambda r: r["aim"]["yawLargeTicksOver5"]),
        row("Ticks yaw > 20 deg", lambda r: r["aim"]["yawLargeTicksOver20"]),
        row("Ticks pitch > 5 deg", lambda r: r["aim"]["pitchLargeTicksOver5"]),
        row("Turning while still ticks", lambda r: r["aim"]["turningWhileStillTicks"]),
        row("Sub-tick yaw step p50", lambda r: r["aim"]["subTickAbsYawStep"].get("p50")),
        row("Sub-tick yaw step p90", lambda r: r["aim"]["subTickAbsYawStep"].get("p90")),
        row("Sub-tick single jump fraction", lambda r: r["aim"]["subTickSingleJumpFraction"]),
    ]
    event_rows = [
        row("Local swings", lambda r: r["events"]["localSwings"]),
        row("Flag changes", lambda r: r["events"]["flagChanges"]),
        row("Held slot changes", lambda r: r["events"]["heldSlotChanges"]),
        row("Break stage ticks", lambda r: r["movement"]["breakTicks"]),
        row("Block updates near", lambda r: r["events"]["blockUpdates"]),
        row("Pos sync ticks", lambda r: r["movement"]["posSyncTicks"]),
        row("Decode failures", lambda r: sum(r["decodeFailures"].values())),
    ]

    charts = [
        bar_chart(
            "Mean moving speed (blocks/tick)",
            names,
            [("mean", [r["movement"]["speedMoving"].get("mean") or 0 for r in valid])],
        ),
        bar_chart(
            "Sprint and on-ground fraction",
            names,
            [
                ("sprint", [r["movement"]["sprintTickFraction"] for r in valid]),
                ("on ground", [r["movement"]["onGroundFraction"] for r in valid]),
            ],
        ),
        bar_chart(
            "Jumps per 100 ticks",
            names,
            [("jumps", [100.0 * r["movement"]["jumps"] / r["ticks"] for r in valid])],
        ),
        bar_chart(
            "Absolute yaw delta percentiles (deg)",
            names,
            [
                ("p50", [r["aim"]["absYawDelta"].get("p50") or 0 for r in valid]),
                ("p75", [r["aim"]["absYawDelta"].get("p75") or 0 for r in valid]),
                ("p90", [r["aim"]["absYawDelta"].get("p90") or 0 for r in valid]),
            ],
            " deg",
        ),
        bar_chart(
            "Yaw still and moving fractions",
            names,
            [
                ("still", [r["aim"]["yawStillFraction"] for r in valid]),
                ("moving", [r["aim"]["yawMovingFraction"] for r in valid]),
            ],
        ),
    ]

    yaw_bins = ["0.0-0.001", "0.001-0.1", "0.1-0.5", "0.5-2", "2-5", "5-20", "20+"]
    bin_labels = ["still", "0.001-0.1", "0.1-0.5", "0.5-2", "2-5", "5-20", "20+"]
    charts.append(
        bar_chart(
            "Yaw delta histogram (share of ticks)",
            bin_labels,
            [
                (
                    r["slug"],
                    [r["aim"]["yawDeltaBins"].get(key, 0) / r["ticks"] for key in yaw_bins],
                )
                for r in valid
            ],
        )
    )

    jump_lengths = sorted({k for r in valid for k in r["movement"]["jumpLengths"]})
    if jump_lengths:
        charts.append(
            bar_chart(
                "Jump airtime lengths (ticks)",
                [str(k) for k in jump_lengths],
                [
                    (
                        r["slug"],
                        [r["movement"]["jumpLengths"].get(k, 0) for k in jump_lengths],
                    )
                    for r in valid
                ],
            )
        )

    notes = []
    for r in valid:
        notes.append(
            f"<li><strong>{html.escape(r['slug'])}</strong>: "
            f"jump gaps {metric(r['movement']['jumpStartGapTicks'].get('p50'))} / "
            f"{metric(r['movement']['jumpStartGapTicks'].get('p75'))} ticks (p50 / p75), "
            f"chained {metric(r['movement']['jumpChainedFraction'])}, "
            f"dip gaps {metric(r['movement']['groundDipGapTicks'].get('p50'))} ticks, "
            f"yaw p50/p90 {metric(r['aim']['absYawDelta'].get('p50'))} / "
            f"{metric(r['aim']['absYawDelta'].get('p90'))} deg, "
            f"strafe {metric(r['movement']['strafeTickFraction'])}.</li>"
        )

    document = f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Replay movement and aim report</title>
<style>
:root {{ color-scheme: light dark; }}
body {{ font: 14px/1.5 system-ui, sans-serif; margin: 24px auto; max-width: 1120px; padding: 0 16px; }}
h1 {{ font-size: 22px; margin: 0 0 4px; }}
h2 {{ font-size: 16px; margin: 28px 0 8px; }}
p.sub {{ margin: 0 0 18px; opacity: 0.75; }}
table {{ border-collapse: collapse; width: 100%; margin: 8px 0 16px; font-variant-numeric: tabular-nums; }}
th, td {{ border-bottom: 1px solid color-mix(in srgb, currentColor 18%, transparent); padding: 5px 8px; text-align: right; }}
th:first-child, td:first-child {{ text-align: left; }}
thead th {{ font-weight: 600; }}
.charts {{ display: grid; grid-template-columns: repeat(auto-fit, minmax(320px, 1fr)); gap: 14px; }}
.chart {{ margin: 0; border: 1px solid color-mix(in srgb, currentColor 18%, transparent); border-radius: 8px; padding: 10px; }}
.chart figcaption {{ font-weight: 600; margin-bottom: 6px; }}
.chart svg {{ width: 100%; height: auto; display: block; }}
.grid {{ stroke: currentColor; stroke-opacity: 0.15; stroke-width: 1; }}
.axis {{ fill: currentColor; font-size: 10px; opacity: 0.75; }}
.legend {{ display: flex; flex-wrap: wrap; gap: 10px; font-size: 12px; margin-top: 6px; }}
.legend i {{ display: inline-block; width: 9px; height: 9px; border-radius: 2px; margin-right: 4px; }}
code {{ font-size: 12px; }}
</style>
</head>
<body>
<h1>Replay movement and aim report</h1>
<p class="sub">Generated from decoded Flashback ticks, sub-tick camera samples and events.</p>
<h2>Charts</h2>
<div class="charts">{''.join(charts)}</div>
<h2>Movement</h2>
{table(['Metric'] + names, movement_rows)}
<h2>Aim</h2>
{table(['Metric'] + names, aim_rows)}
<h2>Events</h2>
{table(['Metric'] + names, event_rows)}
<h2>Highlights</h2>
<ul>{''.join(notes)}</ul>
</body>
</html>
"""
    out_path.write_text(document, encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path, help="directory written by the decodeReplays task")
    parser.add_argument("--out", type=Path, default=None, help="report output directory")
    args = parser.parse_args()
    out_dir = args.out or args.root
    out_dir.mkdir(parents=True, exist_ok=True)
    results = []
    for directory in find_replay_dirs(args.root):
        results.append(analyze_replay(directory))
    (out_dir / "metrics.json").write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")
    render_report(results, out_dir / "report.html")
    for r in results:
        if "error" in r:
            print(f"{r['slug']}: {r['error']}")
            continue
        print(
            f"{r['slug']}: {r['ticks']} ticks, "
            f"{r['movement']['jumps']} jumps, "
            f"sprint {r['movement']['sprintTickFraction']:.2f}, "
            f"yaw p50/p90 {r['aim']['absYawDelta']['p50']:.2f}/{r['aim']['absYawDelta']['p90']:.2f}"
        )
    print(f"Wrote {out_dir / 'metrics.json'}")
    print(f"Wrote {out_dir / 'report.html'}")


if __name__ == "__main__":
    main()
