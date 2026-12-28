package dev.control.core.path;

/** A path destination predicate with an admissible distance estimate. */
public interface Goal {
	boolean test(int x, int y, int z);

	double heuristic(int x, int y, int z);

	static Goal exact(int x, int y, int z) {
		return new Goal() {
			@Override
			public boolean test(int px, int py, int pz) {
				return px == x && py == y && pz == z;
			}

			@Override
			public double heuristic(int px, int py, int pz) {
				return octile(px - x, py - y, pz - z);
			}

			@Override
			public String toString() {
				return "exact(" + x + "," + y + "," + z + ")";
			}
		};
	}

	static Goal column(int x, int z) {
		return new Goal() {
			@Override
			public boolean test(int px, int py, int pz) {
				return px == x && pz == z;
			}

			@Override
			public double heuristic(int px, int py, int pz) {
				return horizontal(px - x, pz - z);
			}

			@Override
			public String toString() {
				return "column(" + x + "," + z + ")";
			}
		};
	}

	static Goal within(int x, int y, int z, double radius) {
		return new Goal() {
			@Override
			public boolean test(int px, int py, int pz) {
				double dx = px - x;
				double dy = py - y;
				double dz = pz - z;
				return dx * dx + dy * dy + dz * dz <= radius * radius + 1.0e-9;
			}

			@Override
			public double heuristic(int px, int py, int pz) {
				return Math.max(0.0, octile(px - x, py - y, pz - z) - radius * 1.6);
			}

			@Override
			public String toString() {
				return "within(" + x + "," + y + "," + z + ",r=" + radius + ")";
			}
		};
	}

	/**
	 * Any position within {@code radius} blocks of walking distance from the
	 * target column, measured as octile ground distance. Used for long stages
	 * that only need to make progress toward a destination.
	 */
	static Goal horizontalWithin(int x, int z, double radius) {
		return new Goal() {
			@Override
			public boolean test(int px, int py, int pz) {
				return horizontal(px - x, pz - z) <= radius + 1.0e-9;
			}

			@Override
			public double heuristic(int px, int py, int pz) {
				return Math.max(0.0, horizontal(px - x, pz - z) - radius);
			}

			@Override
			public String toString() {
				return "horizontalWithin(" + x + "," + z + ",r=" + radius + ")";
			}
		};
	}

	/** Walking distance when cardinal steps cost 1 and diagonal steps cost sqrt(2). */
	private static double horizontal(int dx, int dz) {
		double ax = Math.abs(dx);
		double az = Math.abs(dz);
		return Math.max(ax, az) + (Math.sqrt(2.0) - 1.0) * Math.min(ax, az);
	}

	/** Horizontal octile distance plus a discounted vertical term. */
	private static double octile(int dx, int dy, int dz) {
		return horizontal(dx, dz) + 0.85 * Math.abs(dy);
	}
}
