package dev.control.core.human;

/**
 * Vanilla mouse sensitivity math. One mouse count turns the view by
 * {@link #degreesPerCount(double)} degrees; the client applies
 * {@code player.turn(dx * turnScale, dy * turnScale)} with {@code Entity.turn}
 * multiplying both values by 0.15, which lands on the same grid.
 */
public final class Sensitivity {
	private Sensitivity() {
	}

	public static double factor(double sensitivity) {
		double f = sensitivity * 0.6 + 0.2;
		return f * f * f;
	}

	/** Degrees of view rotation per integer mouse count. */
	public static double degreesPerCount(double sensitivity) {
		return factor(sensitivity) * 8.0 * 0.15;
	}

	/** Scale passed to {@code Entity.turn} for one mouse count. */
	public static double turnScale(double sensitivity) {
		return factor(sensitivity) * 8.0;
	}
}
