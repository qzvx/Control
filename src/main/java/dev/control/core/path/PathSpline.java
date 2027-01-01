package dev.control.core.path;

import java.util.ArrayList;
import java.util.List;

/**
 * Smoothed world-space curve through a walkable block path.
 *
 * <p>The planner emits one move per block cell. Following those cell centers
 * directly traces grid lines with hard corners. This class rounds every
 * interior corner with a quadratic curve and resamples the result into an
 * arc-length parameterized polyline that a steering controller can query at
 * any lookahead distance.
 */
public final class PathSpline {
	public record Vec(double x, double y, double z) {
	}

	public static final PathSpline EMPTY = new PathSpline(new double[0], new double[0], new double[0], new double[0]);

	private final double[] xs;
	private final double[] ys;
	private final double[] zs;
	private final double[] cum;
	private final double length;

	private PathSpline(double[] xs, double[] ys, double[] zs, double[] cum) {
		this.xs = xs;
		this.ys = ys;
		this.zs = zs;
		this.cum = cum;
		this.length = cum.length == 0 ? 0.0 : cum[cum.length - 1];
	}

	/**
	 * Builds a rounded spline through the move destinations, starting from the
	 * first move's origin cell center.
	 */
	public static PathSpline fromMoves(List<PathMove> moves, int fromIndex, double cornerRadius) {
		if (moves == null || fromIndex >= moves.size()) {
			return EMPTY;
		}
		List<Vec> cells = new ArrayList<>(moves.size() - fromIndex + 1);
		PathMove first = moves.get(fromIndex);
		cells.add(center(first.fromX(), first.fromY(), first.fromZ()));
		for (int i = fromIndex; i < moves.size(); i++) {
			PathMove move = moves.get(i);
			Vec next = center(move.toX(), move.toY(), move.toZ());
			Vec last = cells.get(cells.size() - 1);
			if (Math.abs(next.x - last.x) < 1.0e-6 && Math.abs(next.y - last.y) < 1.0e-6
					&& Math.abs(next.z - last.z) < 1.0e-6) {
				continue;
			}
			cells.add(next);
		}
		return build(cells, cornerRadius);
	}

	/**
	 * Builds a rounded spline through explicit world points. Used when a
	 * staircase route has already been simplified to straight segments.
	 */
	public static PathSpline fromCells(List<Vec> cells, double cornerRadius) {
		if (cells == null || cells.size() < 2) {
			return EMPTY;
		}
		return build(new ArrayList<>(cells), cornerRadius);
	}

	private static Vec center(int x, int y, int z) {
		return new Vec(x + 0.5, y, z + 0.5);
	}

	private static PathSpline build(List<Vec> cells, double radius) {
		if (cells.size() < 2) {
			return EMPTY;
		}
		List<Vec> points = new ArrayList<>(cells.size() * 6);
		points.add(cells.get(0));
		for (int i = 1; i < cells.size() - 1; i++) {
			Vec prev = cells.get(i - 1);
			Vec cur = cells.get(i);
			Vec next = cells.get(i + 1);
			double inX = cur.x - prev.x;
			double inY = cur.y - prev.y;
			double inZ = cur.z - prev.z;
			double outX = next.x - cur.x;
			double outY = next.y - cur.y;
			double outZ = next.z - cur.z;
			double inLen = Math.hypot(inX, inZ);
			double outLen = Math.hypot(outX, outZ);
			double turn = 0.0;
			if (inLen > 1.0e-6 && outLen > 1.0e-6) {
				double cos = (inX * outX + inZ * outZ) / (inLen * outLen);
				turn = Math.acos(Math.max(-1.0, Math.min(1.0, cos)));
			}
			if (turn < Math.toRadians(4.0) || radius <= 1.0e-6) {
				points.add(cur);
				continue;
			}
			double r = Math.min(radius, Math.min(inLen, outLen) * 0.45);
			if (r < 0.05) {
				points.add(cur);
				continue;
			}
			double in3 = Math.sqrt(inX * inX + inY * inY + inZ * inZ);
			double out3 = Math.sqrt(outX * outX + outY * outY + outZ * outZ);
			Vec entry = new Vec(cur.x - inX / in3 * r, cur.y - inY / in3 * r, cur.z - inZ / in3 * r);
			Vec exit = new Vec(cur.x + outX / out3 * r, cur.y + outY / out3 * r, cur.z + outZ / out3 * r);
			points.add(entry);
			int steps = Math.max(3, (int) Math.ceil(r * 2.0 / 0.25));
			for (int s = 1; s < steps; s++) {
				double t = (double) s / steps;
				double a = (1.0 - t) * (1.0 - t);
				double b = 2.0 * (1.0 - t) * t;
				double c = t * t;
				points.add(new Vec(
						a * entry.x + b * cur.x + c * exit.x,
						a * entry.y + b * cur.y + c * exit.y,
						a * entry.z + b * cur.z + c * exit.z));
			}
			points.add(exit);
		}
		points.add(cells.get(cells.size() - 1));

		// Drop consecutive duplicates before resampling.
		List<Vec> unique = new ArrayList<>(points.size());
		for (Vec p : points) {
			if (unique.isEmpty()) {
				unique.add(p);
				continue;
			}
			Vec last = unique.get(unique.size() - 1);
			if (Math.abs(p.x - last.x) + Math.abs(p.y - last.y) + Math.abs(p.z - last.z) > 1.0e-6) {
				unique.add(p);
			}
		}
		if (unique.size() < 2) {
			return EMPTY;
		}

		// Resample at <= 0.25 blocks so arc-length queries are smooth.
		List<Vec> samples = new ArrayList<>(unique.size() * 3);
		samples.add(unique.get(0));
		for (int i = 1; i < unique.size(); i++) {
			Vec a = unique.get(i - 1);
			Vec b = unique.get(i);
			double dx = b.x - a.x;
			double dy = b.y - a.y;
			double dz = b.z - a.z;
			double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
			int steps = Math.max(1, (int) Math.ceil(dist / 0.25));
			for (int s = 1; s <= steps; s++) {
				double t = (double) s / steps;
				samples.add(new Vec(a.x + dx * t, a.y + dy * t, a.z + dz * t));
			}
		}
		int n = samples.size();
		double[] xs = new double[n];
		double[] ys = new double[n];
		double[] zs = new double[n];
		double[] cum = new double[n];
		for (int i = 0; i < n; i++) {
			Vec p = samples.get(i);
			xs[i] = p.x;
			ys[i] = p.y;
			zs[i] = p.z;
			if (i > 0) {
				double dx = xs[i] - xs[i - 1];
				double dy = ys[i] - ys[i - 1];
				double dz = zs[i] - zs[i - 1];
				cum[i] = cum[i - 1] + Math.sqrt(dx * dx + dy * dy + dz * dz);
			}
		}
		return new PathSpline(xs, ys, zs, cum);
	}

	public boolean isEmpty() {
		return this.cum.length == 0;
	}

	public double length() {
		return this.length;
	}

	private int sampleIndex(double s) {
		if (s <= 0.0) return 0;
		if (s >= this.length) return this.cum.length - 1;
		int lo = 0;
		int hi = this.cum.length - 1;
		while (lo + 1 < hi) {
			int mid = (lo + hi) >>> 1;
			if (this.cum[mid] <= s) lo = mid;
			else hi = mid;
		}
		return lo;
	}

	/** Point at arc length {@code s}, linearly interpolated. */
	public double[] at(double s) {
		if (this.cum.length == 0) {
			return new double[] {0.0, 0.0, 0.0};
		}
		if (s <= 0.0) {
			return new double[] {this.xs[0], this.ys[0], this.zs[0]};
		}
		if (s >= this.length) {
			int last = this.cum.length - 1;
			return new double[] {this.xs[last], this.ys[last], this.zs[last]};
		}
		int i = sampleIndex(s);
		double span = this.cum[i + 1] - this.cum[i];
		double t = span < 1.0e-9 ? 0.0 : (s - this.cum[i]) / span;
		return new double[] {
				this.xs[i] + (this.xs[i + 1] - this.xs[i]) * t,
				this.ys[i] + (this.ys[i + 1] - this.ys[i]) * t,
				this.zs[i] + (this.zs[i + 1] - this.zs[i]) * t};
	}

	/** Yaw in degrees along the tangent at {@code s}, using the LookMath convention. */
	public double yawAt(double s) {
		double[] a = at(Math.max(0.0, s - 0.25));
		double[] b = at(Math.min(this.length, s + 0.25));
		double dx = b[0] - a[0];
		double dz = b[2] - a[2];
		if (Math.hypot(dx, dz) < 1.0e-6) {
			return Double.NaN;
		}
		return Math.toDegrees(Math.atan2(dz, dx)) - 90.0;
	}

	/** Finds the closest point on the curve to (px, pz) within [minS, maxS]. */
	public double project(double px, double pz, double minS, double maxS) {
		if (this.cum.length == 0) {
			return 0.0;
		}
		double lo = Math.max(0.0, minS);
		double hi = Math.min(this.length, maxS);
		if (hi <= lo) {
			return lo;
		}
		int startIdx = Math.max(0, sampleIndex(lo) - 1);
		int endIdx = Math.min(this.cum.length - 2, sampleIndex(hi));
		if (endIdx < startIdx) {
			return lo;
		}
		double bestS = lo;
		double bestDist = Double.POSITIVE_INFINITY;
		for (int i = startIdx; i <= endIdx; i++) {
			double ax = this.xs[i];
			double az = this.zs[i];
			double bx = this.xs[i + 1];
			double bz = this.zs[i + 1];
			double dx = bx - ax;
			double dz = bz - az;
			double lenSq = dx * dx + dz * dz;
			double t = lenSq < 1.0e-12 ? 0.0 : ((px - ax) * dx + (pz - az) * dz) / lenSq;
			t = Math.max(0.0, Math.min(1.0, t));
			double s = this.cum[i] + (this.cum[i + 1] - this.cum[i]) * t;
			s = Math.max(lo, Math.min(hi, s));
			double qx = ax + dx * t;
			double qz = az + dz * t;
			double dist = (px - qx) * (px - qx) + (pz - qz) * (pz - qz);
			if (dist < bestDist - 1.0e-9) {
				bestDist = dist;
				bestS = s;
			}
		}
		return bestS;
	}

	/** Total absolute heading change over the next {@code distance} blocks, in degrees. */
	public double turnAhead(double s, double distance) {
		if (this.cum.length < 2) {
			return 0.0;
		}
		double start = Math.max(0.0, Math.min(this.length, s));
		double end = Math.min(this.length, start + Math.max(0.0, distance));
		if (end - start < 0.1) {
			return 0.0;
		}
		double total = 0.0;
		double prev = this.yawAt(start);
		for (double d = 0.5; d < end - start; d += 0.5) {
			double cur = this.yawAt(start + d);
			if (!Double.isNaN(prev) && !Double.isNaN(cur)) {
				total += Math.abs(wrap(cur - prev));
			}
			prev = cur;
		}
		double last = this.yawAt(end);
		if (!Double.isNaN(prev) && !Double.isNaN(last)) {
			total += Math.abs(wrap(last - prev));
		}
		return total;
	}

		/** Vertical slope ahead in degrees, using a longer window for smooth pitch. */
	public double slopeAhead(double s, double distance) {
		double[] a = at(Math.max(0.0, Math.min(this.length, s)));
		double[] b = at(Math.max(0.0, Math.min(this.length, s + distance)));
		double horizontal = Math.hypot(b[0] - a[0], b[2] - a[2]);
		if (horizontal < 0.75) {
			return 0.0;
		}
		return Math.toDegrees(Math.atan2(b[1] - a[1], horizontal));
	}

	private static double wrap(double degrees) {
		double w = degrees % 360.0;
		if (w >= 180.0) w -= 360.0;
		if (w < -180.0) w += 360.0;
		return w;
	}
}
