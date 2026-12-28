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

	/** Short correction latency when already tracking a target, in ticks. */
	public int correctionReactionTicks() {
		return clamp((int) Math.round(1.4 + gaussian() * 0.6), 1, 3);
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

	/** Quiet gap between path segments. */
	public int segmentPauseTicks() {
		int roll = random.nextInt(20);
		if (roll < 10) return 0;
		if (roll < 16) return 1;
		if (roll < 19) return 2;
		return 3 + random.nextInt(3);
	}

	/** How long the bot glances away during a long session pause. */
	public int glanceTicks() {
		return 6 + random.nextInt(14);
	}

	/** Ticks a bot pauses between batches of work. */
	public int sessionPauseTicks() {
		return clamp((int) Math.round(45 + gaussian() * 20), 15, 120);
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

	public boolean chance(double probability) {
		return random.nextDouble() < probability;
	}

	public static int clamp(int value, int min, int max) {
		return Math.max(min, Math.min(max, value));
	}
}
