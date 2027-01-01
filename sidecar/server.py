"""Line-delimited JSON bridge between the Control mod and ABCurves.

The mod sends absolute target yaw/pitch in degrees once per client tick and
receives the integer mouse counts to apply for that tick. ABCurves timestamps
are in microseconds; each step advances by the elapsed tick time reported by
the mod (default 50 ms).
"""
from __future__ import annotations

import json
import math
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))

import numpy as np  # noqa: E402
from abcurves import ContinuousPipeline, CountTransform  # noqa: E402

COMMON_RADIANS_PER_COUNT = 0.0003509487083280618
TICK_US = 50_000
MIN_STEP_US = 5_000
MAX_STEP_US = 250_000
PITCH_LIMIT = 89.0
# Once the hand is close to a held target and the model has rested for a couple
# of ticks, latch that settled state. Without this the continuous model can
# wake up again after a short pause and add a long tail of tiny corrections
# while the player is standing still or holding a heading.
SETTLE_ZERO_TICKS = 2
SETTLE_YAW_DEGREES = 0.35
SETTLE_PITCH_DEGREES = 0.25
TARGET_CHANGE_DEGREES = 0.04
SETTLE_RELEASE_DEGREES = 0.08


def wrap_degrees(angle: float) -> float:
    return (angle + 180.0) % 360.0 - 180.0


class AimStream:
    def __init__(self, sensitivity: float, yaw: float, pitch: float, seed: int):
        self.sensitivity = float(sensitivity)
        self.origin_yaw = float(yaw)
        self.origin_pitch = float(pitch)
        f = self.sensitivity * 0.6 + 0.2
        self.deg_per_count = f * f * f * 8.0 * 0.15
        radians_per_count = math.radians(self.deg_per_count)
        self.transform = CountTransform(radians_per_count, y_down=True)
        self.native_to_common = radians_per_count / COMMON_RADIANS_PER_COUNT
        profile = json.loads((ROOT / "profile_hardware.json").read_text(encoding="utf8"))
        reports = np.asarray(profile["reports"], dtype=np.float64)
        self.stream = ContinuousPipeline(
            reports,
            transform=self.transform,
            model_dir=ROOT / "models",
            seed=int(seed),
            renderer_seed=int(seed) % 2147483647 or 101,
            initial_xy=(0.0, 0.0),
            kernel_backend="numpy",
        )
        self.time_us = 0
        self.stream.update_target((0.0, 0.0), timestamp_us=0)
        self.last_target_yaw = 0.0
        self.last_target_pitch = 0.0
        self.settled_target_yaw = 0.0
        self.settled_target_pitch = 0.0
        self.zero_run = 0
        self.settled = False

    def current_angles(self) -> tuple[float, float]:
        x, y = self.stream.rendered_xy
        yaw = self.origin_yaw + (x / self.native_to_common) * self.deg_per_count
        pitch = self.origin_pitch - (y / self.native_to_common) * self.deg_per_count
        return yaw, pitch

    def _target_common(self, target_yaw: float, target_pitch: float) -> tuple[float, float]:
        current_yaw, _ = self.current_angles()
        yaw = current_yaw + wrap_degrees(target_yaw - current_yaw)
        pitch = max(-PITCH_LIMIT, min(PITCH_LIMIT, float(target_pitch)))
        x = (yaw - self.origin_yaw) / self.deg_per_count * self.native_to_common
        y = (self.origin_pitch - pitch) / self.deg_per_count * self.native_to_common
        return x, y

    def step(self, target_yaw: float, target_pitch: float, elapsed_us: int = TICK_US) -> dict:
        dt_us = max(MIN_STEP_US, min(MAX_STEP_US, int(elapsed_us)))
        target_yaw = wrap_degrees(float(target_yaw))
        target_pitch = max(-PITCH_LIMIT, min(PITCH_LIMIT, float(target_pitch)))
        target_move = math.hypot(
            wrap_degrees(target_yaw - self.last_target_yaw),
            target_pitch - self.last_target_pitch,
        )
        self.last_target_yaw = target_yaw
        self.last_target_pitch = target_pitch
        if self.settled:
            held_move = math.hypot(
                wrap_degrees(target_yaw - self.settled_target_yaw),
                target_pitch - self.settled_target_pitch,
            )
            if held_move <= SETTLE_RELEASE_DEGREES:
                self.time_us += dt_us
                yaw, pitch = self.current_angles()
                return {"ok": True, "dx": 0, "dy": 0, "yaw": yaw, "pitch": pitch}
            self.settled = False
            self.zero_run = 0
        elif target_move > TARGET_CHANGE_DEGREES:
            self.zero_run = 0
        target = self._target_common(target_yaw, target_pitch)
        self.stream.update_target(target, timestamp_us=self.time_us)
        self.time_us += dt_us
        output = self.stream.advance(self.time_us)
        reports = output["reports"]
        dx = int(np.sum(reports[:, 0])) if len(reports) else 0
        dy = int(np.sum(reports[:, 1])) if len(reports) else 0
        yaw, pitch = self.current_angles()
        if dx == 0 and dy == 0:
            self.zero_run += 1
        else:
            self.zero_run = 0
        if (self.zero_run >= SETTLE_ZERO_TICKS
                and abs(wrap_degrees(target_yaw - yaw)) <= SETTLE_YAW_DEGREES
                and abs(target_pitch - pitch) <= SETTLE_PITCH_DEGREES):
            self.settled = True
            self.settled_target_yaw = target_yaw
            self.settled_target_pitch = target_pitch
        return {"ok": True, "dx": dx, "dy": dy, "yaw": yaw, "pitch": pitch}

    def resync(self, yaw: float, pitch: float) -> dict:
        """Shifts the stream origin so its current angle equals the real camera.

        The running trajectory (rendered_xy, velocity, kernel state) is kept,
        so a small drift, for example from a tick hitch or rounding, does not
        restart the motion.
        """
        current_yaw, current_pitch = self.current_angles()
        self.origin_yaw += wrap_degrees(float(yaw) - current_yaw)
        self.origin_pitch += max(-PITCH_LIMIT, min(PITCH_LIMIT, float(pitch))) - current_pitch
        # The camera was moved outside the stream (rounding, a tick hitch or
        # the player nudging the mouse), so re-evaluate the settled latch from
        # the new origin on the next step.
        self.settled = False
        self.zero_run = 0
        new_yaw, new_pitch = self.current_angles()
        return {"ok": True, "yaw": new_yaw, "pitch": new_pitch}


def main() -> None:
    aim: AimStream | None = None
    for raw in sys.stdin:
        line = raw.strip()
        if not line:
            continue
        try:
            request = json.loads(line)
            op = request.get("op")
            if op == "init":
                aim = AimStream(
                    sensitivity=request.get("sensitivity", 0.5),
                    yaw=request.get("yaw", 0.0),
                    pitch=request.get("pitch", 0.0),
                    seed=request.get("seed", 2026),
                )
                response = {"ok": True, "degPerCount": aim.deg_per_count}
            elif op == "step":
                if aim is None:
                    raise RuntimeError("stream is not initialized")
                response = aim.step(
                    float(request["yaw"]),
                    float(request["pitch"]),
                    int(request.get("elapsed_us", TICK_US)),
                )
            elif op == "resync":
                if aim is None:
                    raise RuntimeError("stream is not initialized")
                response = aim.resync(float(request["yaw"]), float(request["pitch"]))
            elif op == "quit":
                print(json.dumps({"ok": True}), flush=True)
                return
            else:
                response = {"ok": False, "error": "unknown op: " + str(op)}
        except Exception as exc:  # noqa: BLE001 - report every failure to the mod
            response = {"ok": False, "error": type(exc).__name__ + ": " + str(exc)}
        print(json.dumps(response, separators=(",", ":")), flush=True)


if __name__ == "__main__":
    main()
