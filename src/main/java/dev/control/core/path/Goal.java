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
				return cardinal(px - x, py - y, pz - z);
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
				return Math.abs(px - x) + Math.abs(pz - z);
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
				return Math.max(0.0, cardinal(px - x, py - y, pz - z) - radius * 1.65);
			}

			@Override
			public String toString() {
				return "within(" + x + "," + y + "," + z + ",r=" + radius + ")";
			}
		};
	}

	static Goal horizontalWithin(int x, int z, double radius) {
		return new Goal() {
			@Override
			public boolean test(int px, int py, int pz) {
				double dx = px - x;
				double dz = pz - z;
				return dx * dx + dz * dz <= radius * radius + 1.0e-9;
			}

			@Override
			public double heuristic(int px, int py, int pz) {
				return Math.max(0.0, Math.abs(px - x) + Math.abs(pz - z) - Math.sqrt(2.0) * radius);
			}

			@Override
			public String toString() {
				return "horizontalWithin(" + x + "," + z + ",r=" + radius + ")";
			}
		};
	}

	/** Cardinal-step distance in blocks with a discounted vertical term. */
	private static double cardinal(int dx, int dy, int dz) {
		return Math.abs(dx) + Math.abs(dz) + 0.85 * Math.abs(dy);
	}
}
