package dev.control.core.human;

import java.util.SplittableRandom;

/**
 * Sampled human timing. Every wait in the controller comes from one of these
 * draws so that no action cadence is a fixed tick counter.
 */
public final class HumanTiming {
	private final SplittableRandom random;

	public HumanTiming(long seed) {
		this.random = new SplittableRandom(seed);
	}

	public SplittableRandom random() {
		return random;
	}

	/** Simple visual reaction before starting a new movement, in ticks. */
	public int reactionTicks() {
		return clamp((int) Math.round(3.1 + gaussian() * 0.9), 2, 7);
	}

		/** How long the cursor rests on target before a click is pressed, in ticks. */
	public int dwellTicks() {
		return clamp((int) Math.round(3.4 + gaussian() * 1.0), 2, 7);
	}

	/** Ticks between a tool swap and the action packet that uses the tool. */
	public int toolSwapTicks() {
		return 2 + random.nextInt(3);
	}

	/** Ticks between finishing a block and pressing attack on the next one. */
	public int breakPauseTicks() {
		return clamp((int) Math.round(4.2 + gaussian() * 1.6), 2, 10);
	}

	/** Ticks between a placement and the next use packet. */
	public int placePauseTicks() {
		return clamp((int) Math.round(4.8 + gaussian() * 1.8), 2, 11);
	}

	/** Extra pause before retrying a placement that did not register. */
	public int retryPauseTicks() {
		return clamp((int) Math.round(4.0 + gaussian() * 1.5), 2, 9);
	}

	/** Short wait before trying another support face after a miss. */
	public int reaimPauseTicks() {
		return 1 + random.nextInt(3);
	}

	/** Minimum time a movement key stays pressed once pressed, in ticks. */
	public int minimumKeyHoldTicks() {
		return 2 + random.nextInt(3);
	}

	/** Delay before a released key is allowed to be pressed again. */
	public int keyReleaseLagTicks() {
		int roll = random.nextInt(10);
		if (roll < 4) return 0;
		if (roll < 8) return 1;
		return 2;
	}

		/** Ticks between environment glances while travelling. */
	public int glanceIntervalTicks() {
		return (int) Math.round(range(50, 160));
	}

	/** How long a brief glance away from the travel direction lasts, in ticks. */
	public int glanceDurationTicks() {
		return range(5, 14);
	}

	/** Signed yaw offset of a glance, in degrees. */
	public double glanceYaw() {
		double value = gaussian() * 11.0;
		return Math.max(-22.0, Math.min(22.0, value));
	}

	/** Signed pitch offset of a glance, in degrees. */
	public double glancePitch() {
		double value = gaussian() * 4.0;
		return Math.max(-10.0, Math.min(10.0, value));
	}

	/** Ticks between small idle saccades. */
	public int saccadeIntervalTicks() {
		return range(10, 34);
	}

	/** Peak amplitude of a small idle saccade, in degrees. */
	public double saccadeDegrees() {
		return range(0.35, 1.5);
	}

	/**
	 * Ticks until the next casual flat-ground hop. Replays show sprint hops in
	 * chains: often landing into the next jump, sometimes a short beat later,
	 * and otherwise a longer pause before the next chain.
	 */
	public int flatJumpIntervalTicks() {
		double roll = random.nextDouble();
		if (roll < 0.45) {
			return range(1, 3);
		}
		if (roll < 0.8) {
			return range(8, 18);
		}
		return range(26, 72);
	}

	/** Ticks between tiny hand-drift adjustments of the aim point. */
	public int driftIntervalTicks() {
		return range(12, 40);
	}

	/**
	 * How long a committed travel heading is held before the next steering
	 * correction is considered, in ticks. Straight stretches keep the hand
	 * still for a while; a bend coming up brings corrections sooner.
	 */
	public int steerHoldTicks(double turnAheadDegrees) {
		if (turnAheadDegrees > 24.0) {
			return range(4, 10);
		}
		if (turnAheadDegrees > 10.0) {
			return range(5, 13);
		}
		double roll = random.nextDouble();
		if (roll < 0.3) {
			return range(14, 26);
		}
		if (roll < 0.7) {
			return range(8, 16);
		}
		return range(5, 10);
	}

	/** Ticks between tiny forward-key relaxations on a long straight walk. */
	public int walkRelaxIntervalTicks() {
		return range(40, 150);
	}

	/** How long one forward-key relaxation lasts, in ticks. */
	public int walkRelaxTicks() {
		double roll = random.nextDouble();
		if (roll < 0.6) {
			return 1;
		}
		if (roll < 0.9) {
			return 2;
		}
		return 3;
	}

	/** Per-session probability of sprinting a long straight stretch. */
	public double sprintPreference() {
		return range(0.82, 0.97);
	}

	/** Ticks a sprint latches on before it is allowed to ease back. */
	public int sprintRunTicks() {
		return range(160, 560);
	}

	/** Ticks spent walking between sprint stretches. */
	public int sprintRestTicks() {
		return range(10, 30);
	}

	/** Per-session amplitude scale for camera hand drift. */
	public double driftScale() {
		return range(0.6, 1.4);
	}

	public double gaussian() {
		return random.nextGaussian();
	}

	/** Uniform draw in [min, max). */
	public double range(double min, double max) {
		return min + random.nextDouble() * (max - min);
	}

	/** Uniform integer draw in [min, max]. */
	public int range(int min, int max) {
		if (max <= min) return min;
		return min + random.nextInt(max - min + 1);
	}

	private static int clamp(int value, int min, int max) {
		return Math.max(min, Math.min(max, value));
	}
}
