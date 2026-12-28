# Control

A client-side Fabric mod for Minecraft 26.3 that walks, mines, places blocks, and turns the camera through a humanized input layer. Pathfinding covers both surface terrain and underground spaces, including hazards, step-ups, drops, mining through obstacles, mining down, and pillaring up with scaffold blocks.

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

```text
/control goto 104 -12 230
/control mine 100 -14 226
/control place 102 -15 228
/control look 90 0
/control status
/control stop
```

Opening any screen, including chat, stops the current task. The bot also stops when the player dies, enters spectator mode, starts riding a vehicle, or disconnects.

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
- **Held keys.** Forward, back, jump, and sprint go through the vanilla key mappings with sampled minimum hold times and release gaps, so key state changes never fall on a fixed tick cadence. The model writes a mapping only on an edge and only releases keys it pressed itself, so the player's own movement keys keep working while a task runs. Block breaking is driven by holding the vanilla attack key, which keeps start, continue, swing, and abort packets in their vanilla order.
- **Aim points and dwell.** Mining and placement sample a point between 0.15 and 0.85 of each axis on a visible block face. The cursor must rest on that face while the aim model is quiet for a sampled dwell before an action fires. Tool swaps wait a sampled number of ticks before the action uses the new tool.
- **Sampled timing.** Reaction delays, dwell times, tool swap waits, break and place pauses, retries, key holds, release gaps, and segment pauses all come from sampled distributions in `HumanTiming`.
- **Movement gating.** The forward key is requested only once the camera is roughly aligned with the current straight leg. Each move aims a little ahead along the leg direction, while the pitch and any sway offset are sampled once per leg instead of once per block. Straight legs keep their exact direction, so a straight walk keeps a steady head. Sprint is used only on straight runs with a settled camera. Paths use cardinal steps only because diagonal corner crossings are unreliable when the player enters a block near its edge.
- **Unloaded destinations.** `/control goto` walks in stages toward standable points on the line to the destination, starting with a short stage so it moves right away. Each completed stage grows while searches stay cheap, and the exact block becomes the goal once the destination is loaded and close. The planner never treats unloaded columns as air or walkable.
- **Hazard avoidance.** The planner rejects cells that touch lava, fire, soul fire, magma, cacti, sweet berry bushes, powder snow, campfires, wither roses, pointed dripstone, or lava cauldrons in the feet, head, or support layer, including diagonals. Fluid, cobwebs, and scaffolding are never treated as walkable.

## Layout

- `src/main/java/dev/control/core/path`: pure pathfinding (`PathSearch`, `FrontierPath`, `Goal`, `PathWorld`, `PathMove`)
- `src/main/java/dev/control/core/human`: pure timing, sensitivity math, fallback aim model, and dwell gate
- `src/client/java/dev/control/client`: Minecraft client integration, tasks, input layers, and sidecar bridge
- `sidecar`: bundled ABCurves runtime, models, and JSON-lines server
- `src/test`: unit tests for pathfinding and the human input core

## License

LGPL-3.0-or-later. The vendored ABCurves runtime keeps its own MIT license in `sidecar/LICENSE.abcurves.txt`.
