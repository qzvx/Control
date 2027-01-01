package dev.control.core.path;

/**
 * Chooses the point a route follower aims at on a given tick.
 *
 * <p>The aim point is where the camera points and, because movement keys are
 * camera relative, also the direction the player walks. On the open route that
 * is plain pure pursuit: a point a little way ahead on the smoothed curve,
 * never pulled back to a nearer "visible" point, because a sight line tested
 * from the player's jittery position flickers and snaps the bearing by large
 * amounts. Because the curve usually bends gently, the bearing changes little
 * from tick to tick.
 *
 * <p>Steps and drops are the exception: a hop needs the player lined up with
 * the step's own axis, and the player has to keep that heading while flying
 * and landing. So the heading blends smoothly toward the step axis as the
 * player approaches along it, stays fully on the axis while the step move is
 * current, and holds the axis briefly after landing before easing back to the
 * route. All aim points stay a minimum distance from the player, so tiny
 * lateral drift cannot swing the bearing around a point passing underfoot.
 */
public final class Steering {
	/** Horizontal distance a route aim point keeps from the player, in blocks. */
	public static final double DEFAULT_REACH = 1.3;
	/** Shorter reach used while entering a step, in blocks. */
	public static final double STEP_REACH = 0.9;
	/** Distance along a step's axis where the heading starts leaning toward it, in blocks. */
	public static final double STEP_RAMP_START = 3.0;
	/** Distance along a step's axis where the heading is fully on the step axis, in blocks. */
	public static final double STEP_RAMP_FULL = 1.3;
	/** Route progress a finished step's axis is held for, in blocks. */
	public static final double STEP_RELEASE = 1.4;
	/** Spline length behind the route end used to measure the exit tangent. */
	private static final double EXIT_TANGENT = 0.3;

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
	 * Pure-pursuit aim point on the smoothed route.
	 *
	 * <p>The point is {@code lookahead} blocks ahead of {@code progress} on
	 * the curve. When that passes the end of the route the point continues
	 * along the route's exit tangent, so a route that stops mid-run still
	 * points ahead of the player instead of collapsing onto the last cell.
	 * Points closer than {@code reach} are pushed out along the same bearing.
	 *
	 * @return {x, z} of the aim point, or null for an empty spline
	 */
	public static double[] routePoint(PathSpline spline, double progress, double px, double pz, double lookahead,
			double reach) {
		if (spline == null || spline.isEmpty()) {
			return null;
		}
		double length = spline.length();
		double ahead = Math.max(0.0, progress) + Math.max(0.0, lookahead);
		double tx;
		double tz;
		if (ahead <= length) {
			double[] point = spline.at(ahead);
			tx = point[0];
			tz = point[2];
		} else {
			double[] end = spline.at(length);
			double[] back = spline.at(Math.max(0.0, length - Math.min(EXIT_TANGENT, length)));
			double dx = end[0] - back[0];
			double dz = end[2] - back[2];
			double len = Math.hypot(dx, dz);
			if (len < 1.0e-6) {
				tx = end[0];
				tz = end[2];
			} else {
				double extra = ahead - length;
				tx = end[0] + dx / len * extra;
				tz = end[2] + dz / len * extra;
			}
		}
		return ray(px, pz, tx, tz, reach);
	}

	/**
	 * How strongly the heading should lean onto a step's axis, from 0 on the
	 * open route to 1 at the destination centre. The weight depends on the
	 * player's distance to the destination centre along the step axis (the
	 * projection of the offset onto the source-to-destination direction), so
	 * stepping sideways off the line barely changes it and the weight changes
	 * smoothly as the player walks toward the step.
	 */
	public static double approachWeight(PathMove step, double px, double pz) {
		double ax = step.toX() - step.fromX();
		double az = step.toZ() - step.fromZ();
		double len = Math.hypot(ax, az);
		if (len < 1.0e-6) {
			return 1.0;
		}
		double ux = ax / len;
		double uz = az / len;
		double along = (step.toX() + 0.5 - px) * ux + (step.toZ() + 0.5 - pz) * uz;
		return smoothstep((STEP_RAMP_START - along) / (STEP_RAMP_START - STEP_RAMP_FULL));
	}

	/**
	 * Hold strength for a just-finished step: 1 right after advancing, easing
	 * to 0 over {@link #STEP_RELEASE} blocks of route progress so the camera
	 * finishes the step before turning toward the next leg.
	 */
	public static double releaseWeight(double progress, double releaseAt) {
		return 1.0 - smoothstep((progress - releaseAt) / STEP_RELEASE);
	}

	/** Hermite ease between 0 and 1, clamped outside [0, 1]. */
	public static double smoothstep(double t) {
		double c = Math.max(0.0, Math.min(1.0, t));
		return c * c * (3.0 - 2.0 * c);
	}

	/** Point between a and b, weight w of b. */
	public static double[] blend(double[] a, double[] b, double w) {
		if (w <= 0.0) {
			return a;
		}
		if (w >= 1.0) {
			return b;
		}
		return new double[] {a[0] + (b[0] - a[0]) * w, a[1] + (b[1] - a[1]) * w};
	}

	/**
	 * Aim point for this tick, combining pure pursuit with step handling.
	 *
	 * <p>The base is the pure-pursuit point on the route. While a step move is
	 * current the aim sits on that step's axis; before it, the heading leans
	 * onto the axis as the player gets close ({@link #approachWeight}); after a
	 * finished step, the finished step's axis is held and then eased out
	 * ({@link #releaseWeight}) so the camera does not swing back while the
	 * player is still carrying the hop's momentum.
	 *
	 * @param move        the current move, used when the route has no curve yet
	 * @param step        the next step move at or after the current one, or null
	 * @param onStep      true when {@code step} is the current move
	 * @param releaseMove the step move just completed, or null
	 * @param release     hold strength 0..1 for {@code releaseMove}
	 * @return {x, z} of the aim point
	 */
	public static double[] aimPoint(PathSpline spline, double progress, double px, double pz, double lookahead,
			PathMove move, PathMove step, boolean onStep, PathMove releaseMove, double release) {
		double[] point = routePoint(spline, progress, px, pz, lookahead, DEFAULT_REACH);
		if (point == null) {
			return centreAhead(move, px, pz, STEP_REACH);
		}
		double weight = 0.0;
		if (step != null) {
			weight = onStep ? 1.0 : approachWeight(step, px, pz);
			if (weight > 0.0) {
				point = blend(point, centreAhead(step, px, pz, STEP_REACH), weight);
			}
		}
		// A step coming up always wins over a release that is still fading, so
		// consecutive steps in a staircase never pull the heading two ways.
		double hold = release * (1.0 - weight);
		if (releaseMove != null && hold > 0.0) {
			point = blend(point, centreAhead(releaseMove, px, pz, STEP_REACH), hold);
		}
		return point;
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
}
