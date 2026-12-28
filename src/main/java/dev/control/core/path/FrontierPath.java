package dev.control.core.path;

/**
 * Picks the next staging point toward a destination that may lie outside the
 * loaded part of the world. The chosen point sits on the straight line to the
 * destination, as far ahead as the currently loaded area safely allows.
 */
public final class FrontierPath {
	/** Farthest a single staging walk reaches, in blocks. */
	public static final double DEFAULT_ADVANCE = 128.0;
	private static final double MIN_ADVANCE = 12.0;

	public record Point(int x, int z) {
	}

	/** Tells whether a block column is loaded, optionally with all eight neighbors. */
	@FunctionalInterface
	public interface Loaded {
		boolean test(int blockX, int blockZ, boolean requireNeighbors);
	}

	private FrontierPath() {
	}

	/** Returns the next staging point, or null when no loaded point lies ahead yet. */
	public static Point choose(int fromX, int fromZ, int toX, int toZ, Loaded loaded) {
		return choose(fromX, fromZ, toX, toZ, loaded, DEFAULT_ADVANCE);
	}

	/** Returns the next staging point within {@code maxAdvance} blocks, or null. */
	public static Point choose(int fromX, int fromZ, int toX, int toZ, Loaded loaded, double maxAdvance) {
		double dx = toX - fromX;
		double dz = toZ - fromZ;
		double distance = Math.hypot(dx, dz);
		if (distance < 1.0) {
			return null;
		}
		double ux = dx / distance;
		double uz = dz / distance;
		double limit = Math.min(distance, Math.max(MIN_ADVANCE, maxAdvance));
		// Prefer points with a full ring of loaded neighbor chunks so the
		// planner has room to approach them from any side.
		Point interior = scan(fromX, fromZ, ux, uz, limit, MIN_ADVANCE, 4.0, loaded, true);
		if (interior != null) {
			return interior;
		}
		return scan(fromX, fromZ, ux, uz, limit, 2.0, 1.0, loaded, false);
	}

	private static Point scan(int fromX, int fromZ, double ux, double uz,
			double limit, double min, double step, Loaded loaded, boolean requireNeighbors) {
		for (double d = limit; d >= min; d -= step) {
			int gx = fromX + (int) Math.round(ux * d);
			int gz = fromZ + (int) Math.round(uz * d);
			if (gx == fromX && gz == fromZ) {
				continue;
			}
			if (loaded.test(gx, gz, requireNeighbors)) {
				return new Point(gx, gz);
			}
		}
		return null;
	}
}
