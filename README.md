# Control

A client-side Fabric mod for Minecraft 26.3 that walks, mines, places blocks, and turns the camera through a humanized input layer. Pathfinding covers surface terrain, including hazards, step-ups, drops, diagonal walks, and shallow or deep water. Normal walking routes around obstacles instead of digging through them. Mining through blocks, mining down, and pillaring up with scaffold blocks stay available as explicit planner options for tasks that ask for them.

## Requirements

- Minecraft 26.3 with Fabric Loader 0.20.1 or newer and Fabric API
- Java 25
- Optional, for the ABCurves aim model: Python 3.11 or newer with `numpy`. Without it the mod uses its internal aim model.

## Build

On Windows with the JDK 25 `JAVA_HOME` set:

```powershell
.\gradlew.bat build
```

The jar is written to `build/libs/control-0.1.0.jar`. Put it in your Fabric `mods` folder along with Fabric API.

## Commands

All commands run on the client and work in singleplayer and on servers where client commands are allowed.

| Command | Action |
| --- | --- |
| `/control goto <x> <y> <z>` | Pathfind to the exact block position, advancing through unloaded chunks as they load |
| `/control mine <x> <y> <z>` | Approach the block and break it |
| `/control place <x> <y> <z>` | Approach the cell and place a full block from the hotbar into it |
| `/control look <yaw> <pitch>` | Turn to the given angles and settle there |
| `/control stop` | Stop the current task and release all keys |
| `/control status` | Show the current task and aim backend state |
| `/control setup` | Check for a Python with NumPy, or create a sidecar environment and install NumPy |
| `/control trace` | Show whether aim tracing is on and where the newest trace is written |
| `/control trace on` / `off` | Start or stop recording a per-tick aim trace for each task |

```text
/control goto 104 -12 230
/control mine 100 -14 226
/control place 102 -15 228
/control look 90 0
/control status
/control stop
```

Opening any screen, including chat, stops the current task. The bot also stops when the player dies, enters spectator mode, starts riding a vehicle, or disconnects.

## Replay analysis

`decodeReplays` decodes Flashback `.zip` replays into JSONL using the Minecraft packet codec from the build classpath. The decoder lives in `src/replayTool` and is excluded from the mod jar.

```powershell
.\gradlew.bat decodeReplays --args="--out build\replay-extract C:\path\to\replays"
python analysis\replay_metrics.py build\replay-extract --out build\replay-report
```

Each replay gets a directory with `ticks.jsonl` (one row per tick: position, yaw, pitch, input flags, motion, mining state), `subtick.jsonl` (four camera and position samples per tick, aligned to the tick row they end on), `events.jsonl` (block updates near the player, used slots, swings, entity motion, flag changes), and `meta.json` (identity, counts, packet totals, decode failures). `analysis\replay_metrics.py` writes `metrics.json` and a self-contained `report.html` with movement and aim distributions. The timing ranges in `HumanTiming`, hop chains, forward relaxations, sprint latching, and gaze amplitudes are calibrated against the three reference recordings (`HUMAN_MOVEMENT`, `Human_Recording`, `Spinning_head_alot`).

## Aim trace

While a task runs the mod writes one CSV row per client tick to `control-traces/aim-<timestamp>.csv` in the game directory (next to `mods` and `logs`). Each row records the camera yaw and pitch before and after the tick's mouse step, the route target (`des_yaw`, `aim_x`, `aim_z`, `progress`, current move), the committed steering target and why it changed (`commit`), the gaze offsets (`drift`, `fix`, `glance`), the aim request sent to the backend, the mouse counts it returned (`mdx`, `mdy`), held keys, the steering weights toward the next step axis (`step_w`) and a just-finished step axis (`hold_w`), position, and same-tick events such as `advance`, `replan`, `commit urgent`, `glance-start`, `glance-cut`, `jump`, `strafe`, and `cam-drift`. Tracing is on by default and can be toggled with `/control trace on` or `off`.

```powershell
python analysis\analyze_trace.py
python analysis\analyze_trace.py path\to\aim-20270101-061500.csv --top 20 --rows 40
```

The analyzer picks the newest trace by default and reports actual camera yaw deltas, route desired-yaw changes, steering commits, glances, the largest swings with their same-tick events, and camera direction reversals.

## ABCurves sidecar

The mod bundles ABCurves 2.0.0 (vendored under `sidecar/abcurves`, MIT license) with its models and hardware profile. On first start it extracts the sidecar to `config/control/sidecar` and starts warming it up in the background. Once warm, each aim step is one JSON line round trip that returns integer mouse counts.

The sidecar runs its inference in plain NumPy, so NumPy is the only package it needs. To prepare Python automatically, run `/control setup`. If one of the discovered interpreters already imports NumPy, setup finishes right away. Otherwise it creates a virtual environment in `config/control/venv` and installs the package from `sidecar/requirements.txt` with pip. The sidecar restarts when setup finishes. If the sidecar becomes ready while a task is already aiming, the task switches to it at the current camera angle.

Python is chosen in this order:

1. A path or command in `config/control/python.txt`
2. The `CONTROL_PYTHON` environment variable
3. `config/control/venv`
4. `python`, then `python3`, then `py -3` on Windows

If Python or the sidecar is unavailable, the mod keeps working with its internal aim model and reports the sidecar state in `/control status`. A mid-session sidecar failure also falls back to the internal model.

## How it stays human

- **Rotation only changes through mouse counts.** Every look update is an integer `(dx, dy)` pair applied with `player.turn(dx * turnScale, dy * turnScale)`, where `turnScale = f^3 * 8` and `f = sensitivity * 0.6 + 0.2`. `Entity.turn` applies the vanilla `0.15` factor, so the camera and the rotation sent to the server always stay on the same sensitivity grid. No code writes player rotation directly or sends a silent look packet.
- **ABCurves aim.** When the sidecar is ready, look targets are passed to ABCurves, which produces curved, hardware grounded mouse motion. A new aim engagement anchors to the current camera and sensitivity. Continuous aim reuses the warm stream when the camera still matches it, and re-anchors when sensitivity or rotation has drifted.
- **Internal fallback aim.** The built-in model uses a sampled reaction delay, a minimum-jerk ballistic submovement, occasional overshoots, and short corrective submovements that settle with a small residual error.
- **Held keys.** Forward, back, left, right, jump, and sprint go through the vanilla key mappings with sampled minimum hold times and release gaps, so key state changes never fall on a fixed tick cadence. The model writes a mapping only on an edge and only releases keys it pressed itself, so the player's own movement keys keep working while a task runs. Block breaking is driven by holding the vanilla attack key, which keeps start, continue, swing, and abort packets in their vanilla order.
- **Aim points and dwell.** Mining and placement sample a point between 0.15 and 0.85 of each axis on a visible block face. The cursor must rest on that face while the aim model is quiet for a sampled dwell before an action fires. Tool swaps wait a sampled number of ticks before the action uses the new tool.
- **Sampled timing.** Reaction delays, dwell times, tool swap waits, break and place pauses, retries, key holds, and release gaps all come from sampled distributions in `HumanTiming`.
- **Smoothed routes and continuous movement.** `PathSmoother` pulls staircases of cardinal and diagonal cells into straight segments where a full player footprint fits, and `PathSpline` rounds the remaining corners. The forward key stays held along the curve, with short strafe trims while the camera catches up to a bend. Step-ups jump once lined up with the target cell, drops keep steering in the air, and the next waypoint takes over without a pause. Sprint latches on clear straight stretches most of the time, with short walk rests. Flat-ground hops come in chains: many land straight into the next hop, some wait a short beat, and each chain ends with a longer pause. Forward relaxations on long straights last one to three ticks and come every 40 to 150 ticks.
- **Held headings and gaze offsets.** Steering targets are committed in sampled bursts and held still between corrections instead of tracking the route every tick. `GazeLayer` adds small hand drift, fixational saccades, and brief environment glances on open stretches, all anchored to the travel heading so movement only curves gently. Pitch follows a long slope lookahead, and the cursor blends toward an interaction target near the end of an approach. Deep water is crossed by holding jump to swim at the surface; shallow water is waded through.
- **Diagonal walks and steps.** The planner takes level diagonal steps of cost sqrt(2), plus diagonal step-ups and diagonal drops, when the shared corner columns are open, supported, and safe. It never cuts a corner past a wall, a gap, or a hazard. Pillar climbs and mine-down shafts stay cardinal, and the follower rechecks diagonal corners before crossing them.
- **Unloaded destinations.** `/control goto` walks in stages, each asking for any standable spot closer to the destination rather than a fixed waypoint on the straight line. A stage can route around a gap, river, or hill, starts short so movement begins after a small search, grows while searches stay cheap, and chains into the next stage in the same tick without releasing movement keys. Stages stay inside received chunks and give way to the exact block once the destination is loaded and close. A stage search is capped at a few ticks of work, a failed stage shrinks and retries, and an unreachable destination or missing chunks fail with a visible message instead of waiting silently. The planner never treats unloaded columns as air or walkable. Water columns are navigation nodes at the water surface, so a swimmer whose feet sit below the surface still starts and replans from the surface cell.
- **Hazard avoidance.** The planner rejects cells that touch lava, fire, soul fire, magma, cacti, sweet berry bushes, powder snow, campfires, wither roses, pointed dripstone, or lava cauldrons in the feet, head, or support layer, including diagonals. Ordinary water is passable and swimmable; lava, cobwebs, and scaffolding are never treated as walkable.

## Layout

- `src/main/java/dev/control/core/path`: pure pathfinding, route smoothing, and splines (`PathSearch`, `Goal`, `PathWorld`, `PathSmoother`, `PathSpline`, `Steering`)
- `src/main/java/dev/control/core/human`: pure timing, sensitivity math, fallback aim model, gaze layer, and dwell gate
- `src/client/java/dev/control/client`: Minecraft client integration, tasks, approach goals, steering follower, input layers, and sidecar bridge
- `sidecar`: bundled ABCurves runtime, models, and JSON-lines server
- `src/replayTool`: standalone Flashback replay decoder used by the `decodeReplays` task
- `analysis`: replay metrics and HTML report generator
- `src/test`: unit tests for pathfinding and the human input core

## License

LGPL-3.0-or-later. The vendored ABCurves runtime keeps its own MIT license in `sidecar/LICENSE.abcurves.txt`.
