package dev.control.core.human;

import java.util.SplittableRandom;

/**
 * Adds human camera behaviour on top of a steering target: tiny hand-drift
 * adjustments, small fixational saccades and brief environment glances. The
 * travel direction stays the anchor; offsets are small and bounded so
 * movement keys that follow the camera only curve gently.
 *
 * <p>A real hand is not a continuous noise source. It moves the mouse in
 * short smooth increments of a few ticks and then rests with the mouse
 * completely still, so the aim target stays exactly constant between events
 * and the camera holds a fixed angle. Each drift adjustment and saccade is
 * therefore a minimum-jerk move that starts from the current offset and
 * holds the new offset until the next event. Steady mode (aiming at a block
 * before a click) collapses the offsets quickly and suppresses saccades and
 * glances so an interaction can settle.
 */
public final class GazeLayer {
	/** Amplitude scale of one hand-drift adjustment, in degrees. */
	private static final double DRIFT_STEP = 0.55;
	/** How much of the previous drift bias carries into the next adjustment. */
	private static final double DRIFT_DECAY = 0.78;
	private static final double DRIFT_LIMIT = 1.05;
	private static final double DRIFT_PITCH_RATIO = 0.7;
	/** Fixation offset from accumulated micro-saccades. */
	private static final double FIXATION_LIMIT = 2.0;
	private static final double FIXATION_DECAY = 0.84;

	private final SplittableRandom random;
	private final double driftScale;

	private double driftYaw;
	private double driftPitch;
	private double driftFromYaw;
	private double driftFromPitch;
	private double driftToYaw;
	private double driftToPitch;
	private int driftElapsed;
	private int driftDuration;
	private int driftTimer;

	private double fixationYaw;
	private double fixationPitch;
	private double saccadeFromYaw;
	private double saccadeFromPitch;
	private double saccadeTargetYaw;
	private double saccadeTargetPitch;
	private int saccadeElapsed;
	private int saccadeDuration;
	private int saccadeTimer;

	private int glanceTimer;
	private int glanceTicks;
	private int glanceDuration;
	private double glanceYaw;
	private double glancePitch;
	private double glanceOutYaw;
	private double glanceOutPitch;

	public GazeLayer(long seed, double driftScale) {
		this.random = new SplittableRandom(seed);
		this.driftScale = Math.max(0.3, Math.min(2.0, driftScale));
		this.driftTimer = 18 + random.nextInt(30);
		this.saccadeTimer = 12 + random.nextInt(24);
		this.glanceTimer = 70 + random.nextInt(130);
	}

	public void reset() {
		this.driftYaw = 0.0;
		this.driftPitch = 0.0;
		this.driftFromYaw = 0.0;
		this.driftFromPitch = 0.0;
		this.driftToYaw = 0.0;
		this.driftToPitch = 0.0;
		this.driftElapsed = 0;
		this.driftDuration = 0;
		this.driftTimer = 18 + random.nextInt(30);
		this.fixationYaw = 0.0;
		this.fixationPitch = 0.0;
		this.saccadeFromYaw = 0.0;
		this.saccadeFromPitch = 0.0;
		this.saccadeTargetYaw = 0.0;
		this.saccadeTargetPitch = 0.0;
		this.saccadeElapsed = 0;
		this.saccadeDuration = 0;
		this.saccadeTimer = 12 + random.nextInt(24);
		this.glanceTimer = 70 + random.nextInt(130);
		this.glanceTicks = 0;
		this.glanceOutYaw = 0.0;
		this.glanceOutPitch = 0.0;
	}

	/** True while a glance away from the travel direction is active. */
	public boolean glancing() {
		return this.glanceTicks > 0;
	}

	/** Current hand-drift yaw offset, in degrees. */
	public double driftYaw() {
		return this.driftYaw;
	}

	/** Current fixation (micro-saccade) yaw offset, in degrees. */
	public double fixationYaw() {
		return this.fixationYaw;
	}

	/** Glance yaw offset applied on the last call, in degrees. */
	public double glanceOffsetYaw() {
		return this.glanceOutYaw;
	}

	/** Glance pitch offset applied on the last call, in degrees. */
	public double glanceOffsetPitch() {
		return this.glanceOutPitch;
	}

	/** Yaw amplitude a running or upcoming glance is moving toward, in degrees. */
	public double glanceTargetYaw() {
		return this.glanceYaw;
	}

	/** Total duration of the running glance, in ticks. */
	public int glanceDuration() {
		return this.glanceDuration;
	}

	/** Ticks left on the running glance. */
	public int glanceTicksLeft() {
		return this.glanceTicks;
	}

	/**
	 * Returns {yaw, pitch} for this tick.
	 *
	 * @param allowGlance true on open stretches where looking sideways will
	 *                    not walk the player into a turn, edge or obstacle
	 * @param steady      true while aiming before a click or settling on a look target
	 * @param speed       horizontal speed in blocks per second
	 */
	public double[] apply(double travelYaw, double travelPitch, boolean allowGlance,
			boolean steady, double speed, HumanTiming timing) {
		if (steady) {
			// Collapse to the aim point: a tiny settling wobble remains while
			// the hand comes to rest on the target.
			this.driftYaw = this.driftYaw * 0.5 + gaussian() * 0.012 * this.driftScale;
			this.driftPitch = this.driftPitch * 0.5 + gaussian() * 0.009 * this.driftScale;
			this.driftFromYaw = this.driftToYaw = this.driftYaw;
			this.driftFromPitch = this.driftToPitch = this.driftPitch;
			this.driftElapsed = this.driftDuration;
			this.fixationYaw *= 0.25;
			this.fixationPitch *= 0.25;
			this.saccadeFromYaw = this.saccadeTargetYaw = this.fixationYaw;
			this.saccadeFromPitch = this.saccadeTargetPitch = this.fixationPitch;
			this.saccadeElapsed = this.saccadeDuration;
			this.glanceTicks = 0;
		} else {
			advanceDrift(timing);
			advanceSaccade(timing);
		}

		double extraYaw = 0.0;
		double extraPitch = 0.0;

		// Brief environment glances, only on open stretches and never while steady.
		boolean glanceAllowed = allowGlance && !steady && speed > 1.8;
		if (this.glanceTicks > 0) {
			if (!glanceAllowed) {
				this.glanceTicks = 0;
			} else {
				this.glanceTicks--;
				double u = 1.0 - (double) this.glanceTicks / Math.max(1, this.glanceDuration);
				// Out and back with zero velocity at both ends, so a glance
				// does not pop away from or snap back to the travel heading.
				double bell = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * clamp(u, 0.0, 1.0));
				extraYaw += this.glanceYaw * bell;
				extraPitch += this.glancePitch * bell;
			}
		} else if (glanceAllowed) {
			this.glanceTimer--;
			if (this.glanceTimer <= 0) {
				this.glanceTimer = timing.glanceIntervalTicks();
				this.glanceYaw = timing.glanceYaw();
				this.glancePitch = timing.glancePitch();
				this.glanceDuration = timing.glanceDurationTicks();
				this.glanceTicks = this.glanceDuration;
			}
		} else {
			// Do not bank a glance across a corner or a tight spot.
			if (this.glanceTimer < 15) {
				this.glanceTimer = 25;
			}
		}

		double yaw = travelYaw + this.driftYaw + this.fixationYaw + extraYaw;
		double pitch = clamp(travelPitch + this.driftPitch + this.fixationPitch + extraPitch, -89.0, 89.0);
		this.glanceOutYaw = extraYaw;
		this.glanceOutPitch = extraPitch;
		return new double[] {yaw, pitch};
	}

	/** One discrete hand-drift adjustment, held still between events. */
	private void advanceDrift(HumanTiming timing) {
		if (this.driftElapsed < this.driftDuration) {
			this.driftElapsed++;
			double u = (double) this.driftElapsed / Math.max(1, this.driftDuration);
			double ease = minimumJerk(u);
			this.driftYaw = this.driftFromYaw + (this.driftToYaw - this.driftFromYaw) * ease;
			this.driftPitch = this.driftFromPitch + (this.driftToPitch - this.driftFromPitch) * ease;
			return;
		}
		this.driftTimer--;
		if (this.driftTimer > 0) {
			return;
		}
		this.driftTimer = timing.driftIntervalTicks();
		double limit = DRIFT_LIMIT * this.driftScale;
		double pitchLimit = limit * DRIFT_PITCH_RATIO;
		this.driftFromYaw = this.driftYaw;
		this.driftFromPitch = this.driftPitch;
		this.driftToYaw = clamp(this.driftYaw * DRIFT_DECAY + gaussian() * DRIFT_STEP * this.driftScale,
				-limit, limit);
		this.driftToPitch = clamp(this.driftPitch * DRIFT_DECAY
				+ gaussian() * DRIFT_STEP * DRIFT_PITCH_RATIO * this.driftScale,
				-pitchLimit, pitchLimit);
		this.driftDuration = 2 + this.random.nextInt(4);
		this.driftElapsed = 0;
	}

	/** One fixational saccade to a nearby offset, then a perfectly still hold. */
	private void advanceSaccade(HumanTiming timing) {
		if (this.saccadeElapsed < this.saccadeDuration) {
			this.saccadeElapsed++;
			double u = (double) this.saccadeElapsed / Math.max(1, this.saccadeDuration);
			double ease = minimumJerk(u);
			this.fixationYaw = this.saccadeFromYaw
					+ (this.saccadeTargetYaw - this.saccadeFromYaw) * ease;
			this.fixationPitch = this.saccadeFromPitch
					+ (this.saccadeTargetPitch - this.saccadeFromPitch) * ease;
			return;
		}
		this.saccadeTimer--;
		if (this.saccadeTimer > 0) {
			return;
		}
		this.saccadeTimer = timing.saccadeIntervalTicks();
		double amp = timing.saccadeDegrees() * this.driftScale;
		double angle = this.random.nextDouble() * Math.PI * 2.0;
		this.saccadeFromYaw = this.fixationYaw;
		this.saccadeFromPitch = this.fixationPitch;
		this.saccadeTargetYaw = clamp(this.fixationYaw * FIXATION_DECAY + Math.cos(angle) * amp,
				-FIXATION_LIMIT, FIXATION_LIMIT);
		this.saccadeTargetPitch = clamp(this.fixationPitch * FIXATION_DECAY + Math.sin(angle) * amp * 0.6,
				-FIXATION_LIMIT * 0.6, FIXATION_LIMIT * 0.6);
		this.saccadeDuration = 2 + this.random.nextInt(3);
		this.saccadeElapsed = 0;
	}

	/** Minimum-jerk position curve: zero velocity and acceleration at both ends. */
	private static double minimumJerk(double u) {
		double t = clamp(u, 0.0, 1.0);
		return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
	}

	private double gaussian() {
		double value = this.random.nextGaussian();
		return Math.max(-2.0, Math.min(2.0, value));
	}

	private static double clamp(double value, double min, double max) {
		return Math.max(min, Math.min(max, value));
	}
}
