package dev.control.core.path;

/**
 * Chooses the point a route follower aims at on a given tick.
 *
 * <p>The aim point is where the camera points and, because movement keys are
 * camera relative, also the direction the player walks. One rule keeps the
 * heading steady: the aim point stays a minimum distance horizontally from
 * the player, so the bearing never sweeps around a point that is passing
 * underfoot. Any target closer than that distance is pushed out along the
 * same bearing.
 */
public final class Steering {
	/** Horizontal distance a route aim point keeps from the player, in blocks. */
	public static final double DEFAULT_REACH = 1.3;
	/** Shorter reach used while entering a step, in blocks. */
	public static final double STEP_REACH = 0.9;
	/** Half-width used for sight lines; slightly narrower than the player. */
	private static final double LOS_FOOT = 0.295;
	/** Height difference from the player's feet that still counts as visible. */
	private static final double LEVEL_TOLERANCE = 0.5;
	/** Closest route sample tried when searching for the visibility boundary. */
	private static final double NEAR_MARGIN = 0.2;
	/** Binary search stops once the visibility boundary is this precise. */
	private static final double VISIBLE_TOLERANCE = 0.02;
	private static final int VISIBLE_ITERATIONS = 12;
	/** A fallback sample this close to the player is treated as underfoot. */
	private static final double MIN_BEARING_RANGE = 0.05;
	/** Step used to find a fallback sample that is not underfoot. */
	private static final double FALLBACK_STEP = 0.25;

	private Steering() {
	}

	/**
	 * Aim point for a move's destination centre, kept on the move axis at a
	 * minimum horizontal distance of {@code reach} from the player.
	 *
	 * <p>While the centre is farther than {@code reach} the centre itself is
	 * the aim point. Once the player is close, or has walked past the centre,
	 * the aim point slides ahead along the move axis so the bearing settles on
	 * the axis direction, corrected only for the player's lateral offset from
	 * the axis. This is what keeps a hop or drop from swinging the camera as
	 * the player flies over or lands beside the destination cell centre.
	 */
	public static double[] centreAhead(PathMove move, double px, double pz, double reach) {
		double cx = move.toX() + 0.5;
		double cz = move.toZ() + 0.5;
		double ax = move.toX() - move.fromX();
		double az = move.toZ() - move.fromZ();
		double length = Math.hypot(ax, az);
		if (length < 1.0e-6) {
			return new double[] {cx, cz};
		}
		double ux = ax / length;
		double uz = az / length;
		double rx = cx - px;
		double rz = cz - pz;
		double forward = rx * ux + rz * uz;
		double lateral = Math.abs(rx * uz - rz * ux);
		double wanted = Math.sqrt(Math.max(0.0, reach * reach - lateral * lateral));
		double slide = Math.max(0.0, wanted - forward);
		return new double[] {cx + ux * slide, cz + uz * slide};
	}

	/**
	 * Aim point on the smoothed route for a level move.
	 *
	 * <p>The preferred point is {@code lookahead} blocks ahead of progress,
	 * pulled back to the farthest point that can be reached from the player by
	 * a straight, footprint-clear line on the player's ground level. Around a
	 * corner that stops the aim at the visible part of the bend instead of
	 * cutting through the wall. When no point on that stretch is visible (for
	 * example while swimming, or right beside a gap) the aim falls back to the
	 * route just ahead of the player, so the camera follows the route tangent
	 * instead of a far point that may be around a corner.
	 *
	 * @param blockY the player's feet block level, used for the sight line
	 * @param floor  standing-spot check for the sight line, may be null
	 * @return {x, z} of the aim point, at least {@code reach} from the player
	 *         unless the route itself is closer, or null for an empty spline
	 */
	public static double[] routePoint(PathSpline spline, double progress, double px, double pz, int blockY,
			double lookahead, double reach, PathSmoother.Floor floor) {
		if (spline == null || spline.isEmpty()) {
			return null;
		}
		double length = spline.length();
		double hi = Math.min(length, progress + Math.max(0.0, lookahead));
		double lo = Math.min(hi, progress + NEAR_MARGIN);
		double visibleS = farthestVisible(spline, px, pz, blockY, lo, hi, floor);
		if (visibleS >= 0.0) {
			double[] point = spline.at(visibleS);
			return ray(px, pz, point[0], point[2], reach);
		}
		double fallback = lo;
		double[] point = spline.at(fallback);
		while (fallback < hi - 1.0e-6 && horizontal(px, pz, point[0], point[2]) < MIN_BEARING_RANGE) {
			fallback = Math.min(hi, fallback + FALLBACK_STEP);
			point = spline.at(fallback);
		}
		return ray(px, pz, point[0], point[2], reach);
	}

	/** Farthest route sample in [lo, hi] reachable on foot level, or -1 when none is. */
	private static double farthestVisible(PathSpline spline, double px, double pz, int blockY,
			double lo, double hi, PathSmoother.Floor floor) {
		if (floor == null) {
			return hi;
		}
		if (visible(spline, px, pz, blockY, hi, floor)) {
			return hi;
		}
		if (!visible(spline, px, pz, blockY, lo, floor)) {
			return -1.0;
		}
		// Visibility along a route is monotone in practice: binary search for
		// the visible/invisible boundary instead of testing every sample.
		double good = lo;
		double bad = hi;
		for (int i = 0; i < VISIBLE_ITERATIONS && bad - good > VISIBLE_TOLERANCE; i++) {
			double mid = (good + bad) * 0.5;
			if (visible(spline, px, pz, blockY, mid, floor)) {
				good = mid;
			} else {
				bad = mid;
			}
		}
		return good;
	}

	private static boolean visible(PathSpline spline, double px, double pz, int blockY, double s,
			PathSmoother.Floor floor) {
		double[] point = spline.at(s);
		if (Math.abs(point[1] - blockY) > LEVEL_TOLERANCE) {
			return false;
		}
		return PathSmoother.lineClear(
				new PathSpline.Vec(px, blockY, pz), new PathSpline.Vec(point[0], blockY, point[2]),
				floor, LOS_FOOT);
	}

	/**
	 * Point at {@code reach} from the player along the bearing to (tx, tz), or
	 * (tx, tz) itself when it is already that far away. Only the bearing
	 * matters to the caller; keeping the range fixed stops tiny lateral drift
	 * from swinging the aim around a nearby point.
	 */
	private static double[] ray(double px, double pz, double tx, double tz, double reach) {
		double dx = tx - px;
		double dz = tz - pz;
		double dist = Math.hypot(dx, dz);
		if (dist >= reach || dist < 1.0e-6) {
			return new double[] {tx, tz};
		}
		double scale = reach / dist;
		return new double[] {px + dx * scale, pz + dz * scale};
	}

	private static double horizontal(double ax, double az, double bx, double bz) {
		return Math.hypot(bx - ax, bz - az);
	}
}
