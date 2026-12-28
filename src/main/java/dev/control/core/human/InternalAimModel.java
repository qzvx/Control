package dev.control.core.human;

import java.util.SplittableRandom;

/**
 * Fallback mouse model used when the ABCurves sidecar is unavailable.
 *
 * <p>Every output is an integer mouse count converted with the same
 * degrees-per-count step as the vanilla sensitivity formula, so the rotation
 * stream stays on the user's sensitivity grid. Movement is built from
 * reaction delay, a minimum-jerk ballistic submovement, an occasional
 * overshoot, and short corrective submovements that settle with a small
 * residual error.
 */
public final class InternalAimModel {
	public record Counts(int dx, int dy) {
		public static final Counts ZERO = new Counts(0, 0);
	}

	private enum Phase { IDLE, MOVING }

	private final double degPerCount;
	private final SplittableRandom random;

	private float yaw;
	private float pitch;
	private float goalYaw;
	private float goalPitch;
	private boolean holdSteady;

	private double activeYaw;
	private double activePitch;

	private Phase phase = Phase.IDLE;
	private int delay;
	private boolean freshTarget;
	private boolean moving;
	private int moveTicks;
	private int moveDuration;
	private double startYaw;
	private double startPitch;
	private double endYaw;
	private double endPitch;
	private int corrections;
	private int settledTicks;
	private boolean firstTarget = true;
	private long tick;

	public InternalAimModel(double degPerCount, long seed) {
		this.degPerCount = degPerCount;
		this.random = new SplittableRandom(seed);
	}

	public void reset(float yaw, float pitch) {
		this.yaw = yaw;
		this.pitch = pitch;
		this.goalYaw = yaw;
		this.goalPitch = pitch;
		this.activeYaw = yaw;
		this.activePitch = pitch;
		this.phase = Phase.IDLE;
		this.delay = 0;
		this.freshTarget = false;
		this.moving = false;
		this.moveTicks = 0;
		this.moveDuration = 0;
		this.corrections = 0;
		this.settledTicks = 0;
		this.firstTarget = true;
	}

	public void setTarget(float targetYaw, float targetPitch, boolean holdSteady) {
		this.holdSteady = holdSteady;
		float clampedPitch = clamp(targetPitch, -89.0f, 89.0f);
		float nearestYaw = yaw + wrapDegrees(targetYaw - yaw);
		float yawChange = Math.abs(nearestYaw - goalYaw);
		float pitchChange = Math.abs(clampedPitch - goalPitch);
		boolean changed = yawChange > 0.01f || pitchChange > 0.01f;
		if (!changed) {
			return;
		}
		float oldGoalYaw = goalYaw;
		float oldGoalPitch = goalPitch;
		goalYaw = nearestYaw;
		goalPitch = clampedPitch;
		double jump = Math.hypot(nearestYaw - oldGoalYaw, clampedPitch - oldGoalPitch);
		if (phase == Phase.IDLE) {
			if (delay <= 0) {
				if (firstTarget || (jump > 1.5 && settledTicks > 4 && !moving)) {
					delay = sampleReaction();
					freshTarget = true;
					corrections = 0;
					firstTarget = false;
				} else if (hasGoalError()) {
					delay = sampleCorrectionReaction();
				}
			}
		} else if (moving) {
			retargetActive();
		}
	}

	public Counts step() {
		tick++;
		if (phase == Phase.MOVING) {
			moveTicks++;
			settledTicks = 0;
			double u = Math.min(1.0, (double) moveTicks / moveDuration);
			double progress = minimumJerk(u);
			double wantYaw = startYaw + (endYaw - startYaw) * progress;
			double wantPitch = startPitch + (endPitch - startPitch) * progress;
			int dyaw = (int) Math.round((wantYaw - yaw) / degPerCount);
			int dpitch = (int) Math.round((wantPitch - pitch) / degPerCount);
			yaw = (float) (yaw + dyaw * degPerCount);
			pitch = (float) (pitch + dpitch * degPerCount);
			if (moveTicks >= moveDuration) {
				phase = Phase.IDLE;
				moving = false;
				moveTicks = 0;
				freshTarget = false;
				if (hasGoalError() && corrections < 3) {
					corrections++;
					delay = sampleCorrectionReaction();
				} else {
					delay = 0;
				}
			}
			return dpitch == 0 && dyaw == 0 ? Counts.ZERO : new Counts(dyaw, dpitch);
		}

		if (hasGoalError()) {
			settledTicks = 0;
			if (delay > 0) {
				delay--;
				return Counts.ZERO;
			}
			beginMovement();
			return step();
		}

		if (delay > 0) {
			delay--;
		}
		settledTicks++;
		return Counts.ZERO;
	}

	public boolean isSettled() {
		return phase == Phase.IDLE && delay == 0 && !hasGoalError() && settledTicks >= 1;
	}

	public boolean isHoldSteady() {
		return holdSteady;
	}

	public float yaw() {
		return yaw;
	}

	public float pitch() {
		return pitch;
	}

	private boolean hasGoalError() {
		double error = Math.hypot(goalYaw - yaw, goalPitch - pitch);
		return error > Math.max(0.11, 0.8 * degPerCount);
	}

	private void beginMovement() {
		startYaw = yaw;
		startPitch = pitch;
		double errorYaw = goalYaw - yaw;
		double errorPitch = goalPitch - pitch;
		double distance = Math.hypot(errorYaw, errorPitch);
		double endYawTarget = goalYaw;
		double endPitchTarget = goalPitch;

		if (freshTarget && random.nextDouble() < 0.45 && distance > 1.0) {
			double overshoot = clamp(distance * (0.012 + random.nextDouble() * 0.055), 0.05, 2.2);
			endYawTarget += errorYaw / distance * overshoot;
			endPitchTarget += errorPitch / distance * overshoot;
		}
		double residualScale = 0.025 + Math.min(0.045, distance * 0.0007);
		endYaw = endYawTarget + clampGaussian() * residualScale;
		endPitch = clamp(endPitchTarget + clampGaussian() * residualScale, -89.0, 89.0);

		double distanceToEnd = Math.hypot(endYaw - startYaw, endPitch - startPitch);
		double base = 1.55 + 0.95 * Math.sqrt(Math.max(0.0, distanceToEnd));
		double jitter = 0.86 + random.nextDouble() * 0.28;
		moveDuration = clamp((int) Math.round(base * jitter), 2, 16);
		moveTicks = 0;
		phase = Phase.MOVING;
		moving = true;
		delay = 0;
	}

	private void retargetActive() {
		double errorYaw = goalYaw - startYaw;
		double errorPitch = goalPitch - startPitch;
		double distance = Math.hypot(errorYaw, errorPitch);
		double residualScale = 0.025 + Math.min(0.045, distance * 0.0007);
		endYaw = goalYaw + clampGaussian() * residualScale;
		endPitch = clamp(goalPitch + clampGaussian() * residualScale, -89.0, 89.0);
		double full = Math.hypot(endYaw - startYaw, endPitch - startPitch);
		int wanted = clamp((int) Math.round(1.55 + 0.95 * Math.sqrt(Math.max(0.0, full))), 2, 18);
		if (wanted > moveDuration) {
			moveDuration = wanted;
		}
	}

	private int sampleReaction() {
		return clamp((int) Math.round(3.1 + random.nextGaussian() * 0.9), 2, 7);
	}

	private int sampleCorrectionReaction() {
		return clamp((int) Math.round(1.4 + random.nextGaussian() * 0.6), 1, 3);
	}

	private double clampGaussian() {
		double value = random.nextGaussian();
		return Math.max(-1.8, Math.min(1.8, value));
	}

	private static double minimumJerk(double u) {
		return u * u * u * (10.0 - 15.0 * u + 6.0 * u * u);
	}

	private static float wrapDegrees(float angle) {
		float wrapped = angle % 360.0f;
		if (wrapped >= 180.0f) wrapped -= 360.0f;
		if (wrapped < -180.0f) wrapped += 360.0f;
		return wrapped;
	}

	private static double clamp(double value, double min, double max) {
		return Math.max(min, Math.min(max, value));
	}

	private static int clamp(int value, int min, int max) {
		return Math.max(min, Math.min(max, value));
	}

	private static float clamp(float value, float min, float max) {
		return Math.max(min, Math.min(max, value));
	}
}
