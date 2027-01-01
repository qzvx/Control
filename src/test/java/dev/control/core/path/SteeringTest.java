package dev.control.core.path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.control.core.human.LookMath;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SteeringTest {
	private static PathMove walk(int fx, int fy, int fz, int tx, int ty, int tz) {
		return new PathMove(fx, fy, fz, tx, ty, tz, MoveType.WALK, List.of(), 0, 1.0);
	}

	private static PathMove step(int fx, int fy, int fz, int tx, int ty, int tz, MoveType type) {
		return new PathMove(fx, fy, fz, tx, ty, tz, type, List.of(), 0, 1.0);
	}

	private static boolean isStep(PathMove move) {
		return move.type() == MoveType.ASCEND || move.type() == MoveType.DESCEND;
	}

	private static double yawTo(double[] target, double px, double pz) {
		return LookMath.yaw(target[0] - px, 0.0, target[1] - pz);
	}

	private static double wrap(double degrees) {
		double w = degrees % 360.0;
		if (w >= 180.0) {
			w -= 360.0;
		}
		if (w < -180.0) {
			w += 360.0;
		}
		return w;
	}

	private static PathSpline straightEast(int cells) {
		List<PathMove> moves = new ArrayList<>();
		for (int i = 0; i < cells; i++) {
			moves.add(walk(i, 64, 0, i + 1, 64, 0));
		}
		return PathSpline.fromMoves(moves, 0, 0.72);
	}

	/** One simulated tick of steering along the route, mirroring PathFollower. */
	private record Tick(double progress, double yaw, double stepWeight, double holdWeight, int index, boolean onStep) {
	}

	/**
	 * Walks the smoothed curve in small progress steps and computes the
	 * desired heading with the same advance, step scan and release state the
	 * follower keeps. The player is offset from the curve by (offX, offZ).
	 */
	private static List<Tick> follow(List<PathMove> moves, double offX, double offZ, double stepLen) {
		PathSpline spline = PathSpline.fromMoves(moves, 0, 0.72);
		double[] moveS = new double[moves.size()];
		double cursor = 0.0;
		for (int i = 0; i < moves.size(); i++) {
			PathMove m = moves.get(i);
			double target = spline.project(m.toX() + 0.5, m.toZ() + 0.5, cursor,
					Math.min(spline.length(), cursor + 3.0));
			if (target < cursor) {
				target = cursor;
			}
			moveS[i] = target;
			cursor = target;
		}
		List<Tick> out = new ArrayList<>();
		int index = 0;
		PathMove release = null;
		double releaseAt = 0.0;
		for (double s = 0.0; s <= spline.length() + 1.0e-9; s += stepLen) {
			while (index < moves.size() && s >= moveS[index] - 0.35) {
				PathMove done = moves.get(index);
				index++;
				if (isStep(done)) {
					release = null;
					if (index < moves.size() && !isStep(moves.get(index))) {
						release = done;
						releaseAt = s;
					}
				}
			}
			if (index >= moves.size()) {
				break;
			}
			PathMove move = moves.get(index);
			double[] p = spline.at(s);
			double px = p[0] + offX;
			double pz = p[2] + offZ;
			PathMove nextStep = null;
			boolean onStep = false;
			for (int j = index; j < Math.min(moves.size(), index + 6); j++) {
				if (isStep(moves.get(j))) {
					nextStep = moves.get(j);
					onStep = j == index;
					break;
				}
			}
			double stepWeight = nextStep == null ? 0.0
					: (onStep ? 1.0 : Steering.approachWeight(nextStep, px, pz));
			double releaseWeight = 0.0;
			if (release != null) {
				releaseWeight = Steering.releaseWeight(s, releaseAt);
				if (releaseWeight <= 0.0) {
					release = null;
				}
			}
			double[] target = Steering.aimPoint(spline, s, px, pz, 2.5, move, nextStep, onStep, release, releaseWeight);
			double yaw = yawTo(target, px, pz);
			out.add(new Tick(s, yaw, stepWeight, releaseWeight * (1.0 - stepWeight), index, onStep));
		}
		return out;
	}

	/** The descending diagonal staircase from the 20270101-063523 trace, shifted to local coordinates. */
	private static List<PathMove> staircase() {
		List<PathMove> moves = new ArrayList<>();
		moves.add(walk(0, 0, 0, 0, 0, -1));
		moves.add(step(0, 0, -1, 1, -1, -2, MoveType.DESCEND));
		moves.add(walk(1, -1, -2, 2, -1, -3));
		moves.add(step(2, -1, -3, 3, -2, -4, MoveType.DESCEND));
		moves.add(walk(3, -2, -4, 3, -2, -5));
		moves.add(walk(3, -2, -5, 3, -2, -6));
		moves.add(walk(3, -2, -6, 3, -2, -7));
		moves.add(walk(3, -2, -7, 3, -2, -8));
		moves.add(walk(3, -2, -8, 3, -2, -9));
		moves.add(step(3, -2, -9, 4, -3, -10, MoveType.DESCEND));
		moves.add(walk(4, -3, -10, 5, -3, -11));
		moves.add(walk(5, -3, -11, 5, -3, -12));
		moves.add(walk(5, -3, -12, 5, -3, -13));
		moves.add(step(5, -3, -13, 5, -4, -14, MoveType.DESCEND));
		moves.add(walk(5, -4, -14, 5, -4, -15));
		return moves;
	}

	@Test
	void stepAimStaysAheadOnTheAxisWhilePassingTheCentre() {
		PathMove east = step(0, 64, 0, 1, 64, 0, MoveType.WALK);
		for (double px : new double[] {0.2, 0.5, 1.0, 1.4, 1.5, 1.7, 2.1}) {
			double[] target = Steering.centreAhead(east, px, 0.5, Steering.STEP_REACH);
			double dx = target[0] - px;
			double dz = target[1] - 0.5;
			assertEquals(0.5, target[1], 1.0e-9, "aim stays on the move axis");
			assertTrue(dx > 0.0, "aim point is ahead of the player at px=" + px);
			assertTrue(Math.hypot(dx, dz) >= Steering.STEP_REACH - 1.0e-9,
					"aim point keeps the minimum reach at px=" + px);
			assertEquals(-90.0, LookMath.yaw(dx, 0.0, dz), 1.0e-6);
		}
	}

	@Test
	void stepAimBearingIsConstantForALateralOffsetInsideReach() {
		PathMove east = step(0, 64, 0, 1, 64, 0, MoveType.WALK);
		double reach = Steering.STEP_REACH;
		double pz = 0.5 + 0.4;
		double lateral = 0.4;
		double along = Math.sqrt(reach * reach - lateral * lateral);
		double expected = LookMath.yaw(along, 0.0, -lateral);
		for (double px : new double[] {0.75, 1.0, 1.3, 1.5, 1.8, 2.2}) {
			double[] target = Steering.centreAhead(east, px, pz, reach);
			double dx = target[0] - px;
			double dz = target[1] - pz;
			assertEquals(reach, Math.hypot(dx, dz), 1.0e-9, "aim sits on the reach circle");
			assertEquals(expected, LookMath.yaw(dx, 0.0, dz), 1.0e-6,
					"bearing must not swing as the player walks past the centre at px=" + px);
		}
	}

	@Test
	void diagonalStepAimsAlongItsAxisBeforeAndAfterTheCentre() {
		PathMove diagonal = step(0, 64, 0, 1, 65, 1, MoveType.ASCEND);
		for (double p : new double[] {0.6, 1.0, 1.4, 1.5, 1.8, 2.2}) {
			double[] target = Steering.centreAhead(diagonal, p, p, Steering.STEP_REACH);
			double dx = target[0] - p;
			double dz = target[1] - p;
			assertTrue(dx > 0.0 && dz > 0.0, "aim point stays ahead along the diagonal");
			assertEquals(-45.0, LookMath.yaw(dx, 0.0, dz), 1.0e-6);
		}
	}

	@Test
	void routePointAimsAheadOnAStraightRun() {
		PathSpline spline = straightEast(8);
		double[] target = Steering.routePoint(spline, 2.0, 2.5, 0.5, 2.5, Steering.DEFAULT_REACH);
		assertEquals(5.0, target[0], 1.0e-6);
		assertEquals(0.5, target[1], 1.0e-6);
		assertEquals(-90.0, yawTo(target, 2.5, 0.5), 1.0e-6);
	}

	@Test
	void routePointPushesNearPointsOutToReach() {
		PathSpline spline = straightEast(8);
		// Standing beside the route, inside reach of the lookahead point.
		double[] target = Steering.routePoint(spline, 2.0, 4.2, 0.9, 0.5, Steering.DEFAULT_REACH);
		assertEquals(Steering.DEFAULT_REACH, Math.hypot(target[0] - 4.2, target[1] - 0.9), 1.0e-6);
		double[] look = spline.at(2.5);
		double expected = LookMath.yaw(look[0] - 4.2, 0.0, look[2] - 0.9);
		assertEquals(expected, yawTo(target, 4.2, 0.9), 1.0e-6);
	}

	@Test
	void routePointExtrapolatesPastTheEndAlongTheExitTangent() {
		PathSpline spline = straightEast(8);
		// The lookahead passes the end (length 8) and keeps going along the exit tangent.
		double[] nearEnd = Steering.routePoint(spline, 7.0, 7.5, 0.5, 2.5, Steering.DEFAULT_REACH);
		assertEquals(-90.0, yawTo(nearEnd, 7.5, 0.5), 1.0e-6);
		assertEquals(10.0, nearEnd[0], 1.0e-6, "lookahead 1.5 blocks past the end");
		assertEquals(0.5, nearEnd[1], 1.0e-6);

		double[] pastEnd = Steering.routePoint(spline, 8.0, 8.4, 0.5, 2.5, Steering.DEFAULT_REACH);
		assertEquals(-90.0, yawTo(pastEnd, 8.4, 0.5), 1.0e-6);
		assertEquals(11.0, pastEnd[0], 1.0e-6, "lookahead 2.5 blocks past the end");
		assertEquals(0.5, pastEnd[1], 1.0e-6);

		// A past-end lookahead that lands inside reach is pushed out along the tangent.
		double[] pushed = Steering.routePoint(spline, 8.0, 8.4, 0.5, 0.2, Steering.DEFAULT_REACH);
		assertEquals(-90.0, yawTo(pushed, 8.4, 0.5), 1.0e-6);
		assertEquals(Steering.DEFAULT_REACH, Math.hypot(pushed[0] - 8.4, pushed[1] - 0.5), 1.0e-6);
		assertEquals(0.5, pushed[1], 1.0e-6);
	}

	@Test
	void routePointFollowsTheExitTangentAroundABend() {
		List<PathMove> moves = new ArrayList<>();
		moves.add(walk(0, 64, 0, 1, 64, 0));
		moves.add(walk(1, 64, 0, 2, 64, 0));
		moves.add(walk(2, 64, 0, 2, 64, -1));
		moves.add(walk(2, 64, -1, 2, 64, -2));
		moves.add(walk(2, 64, -2, 2, 64, -3));
		PathSpline spline = PathSpline.fromMoves(moves, 0, 0.72);
		for (double s = 2.6; s <= spline.length() + 1.0e-9; s += 0.05) {
			double[] target = Steering.routePoint(spline, s, 2.5, -0.8, 2.5, Steering.DEFAULT_REACH);
			// On the final north leg, and past its end, the camera points north (yaw 180).
			assertEquals(180.0, Math.abs(yawTo(target, 2.5, -0.8)), 1.0e-6, "at progress " + s);
		}
		// Past the end the aim point keeps going north along the exit tangent
		// instead of collapsing onto the last cell centre.
		double len = spline.length();
		double px = 2.5;
		double pz = -1.0;
		double[] target = Steering.routePoint(spline, len, px, pz, 2.5, Steering.DEFAULT_REACH);
		assertEquals(180.0, Math.abs(yawTo(target, px, pz)), 1.0e-6);
		assertEquals(2.5, target[0], 1.0e-6, "extrapolated point stays on the exit line");
		assertEquals(-5.0, target[1], 1.0e-6, "lookahead 2.5 blocks past the last cell centre");

		// Standing close to the extrapolated point, the aim is pushed out to reach.
		double[] pushed = Steering.routePoint(spline, len, 2.5, -4.5, 2.5, Steering.DEFAULT_REACH);
		assertEquals(180.0, Math.abs(yawTo(pushed, 2.5, -4.5)), 1.0e-6);
		assertEquals(Steering.DEFAULT_REACH, Math.hypot(pushed[0] - 2.5, pushed[1] + 4.5), 1.0e-6);
	}

	@Test
	void routePointReturnsNullForAnEmptySpline() {
		assertNull(Steering.routePoint(null, 0.0, 0.0, 0.0, 2.5, Steering.DEFAULT_REACH));
		assertNull(Steering.routePoint(PathSpline.EMPTY, 0.0, 0.0, 0.0, 2.5, Steering.DEFAULT_REACH));
	}

	@Test
	void approachWeightRampsInBeforeTheStep() {
		PathMove east = step(0, 64, 0, 1, 65, 0, MoveType.ASCEND);
		// Distance along the axis to the destination centre (1.5, 0.5).
		assertEquals(0.0, Steering.approachWeight(east, -1.5, 0.5), 1.0e-9);
		assertEquals(0.0, Steering.approachWeight(east, -1.5, 2.5), 1.0e-9, "lateral offset does not start the ramp");
		assertEquals(1.0, Steering.approachWeight(east, 0.2, 0.5), 1.0e-9);
		assertEquals(1.0, Steering.approachWeight(east, 1.0, 0.9), 1.0e-9);
		double mid = Steering.approachWeight(east, 1.5 - 2.15, 0.5);
		assertEquals(0.5, mid, 1.0e-9);
		double prev = 0.0;
		for (double px = -1.5; px <= 0.2; px += 0.05) {
			double w = Steering.approachWeight(east, px, 0.5);
			assertTrue(w >= prev - 1.0e-12, "weight never falls as the player walks toward the step");
			prev = w;
		}
	}

	@Test
	void releaseWeightFadesOverTheReleaseRamp() {
		assertEquals(1.0, Steering.releaseWeight(3.0, 3.0), 1.0e-9);
		assertEquals(1.0, Steering.releaseWeight(2.5, 3.0), 1.0e-9);
		assertEquals(0.5, Steering.releaseWeight(3.0 + Steering.STEP_RELEASE * 0.5, 3.0), 1.0e-9);
		assertEquals(0.0, Steering.releaseWeight(3.0 + Steering.STEP_RELEASE, 3.0), 1.0e-9);
		assertEquals(0.0, Steering.releaseWeight(9.0, 3.0), 1.0e-9);
	}

	@Test
	void desiredHeadingStaysContinuousAlongADiagonalStaircase() {
		List<Tick> ticks = follow(staircase(), 0.0, 0.0, 0.05);
		assertTrue(ticks.size() > 100);
		double worst = 0.0;
		double worstAt = 0.0;
		for (int i = 1; i < ticks.size(); i++) {
			double d = Math.abs(wrap(ticks.get(i).yaw() - ticks.get(i - 1).yaw()));
			if (d > worst) {
				worst = d;
				worstAt = ticks.get(i).progress();
			}
		}
		assertTrue(worst < 5.0, "desired heading jumped " + worst + " deg at progress " + worstAt);
		boolean sawStepHold = false;
		for (Tick t : ticks) {
			if (t.onStep()) {
				assertEquals(1.0, t.stepWeight(), 1.0e-9);
			}
			if (t.holdWeight() > 0.0) {
				sawStepHold = true;
			}
		}
		assertTrue(sawStepHold, "the axis of a finished step should be held for a moment");
	}

	@Test
	void desiredHeadingStaysContinuousWithSidewaysDriftBesideAStepCorner() {
		// The player is 0.27 east of the curve, the drift that made the old
		// sight-line clamp snap between the far lookahead and the near fallback.
		List<PathMove> moves = new ArrayList<>();
		moves.add(walk(0, 0, 0, 0, 0, -1));
		moves.add(step(0, 0, -1, 1, -1, -2, MoveType.DESCEND));
		moves.add(walk(1, -1, -2, 2, -1, -3));
		List<Tick> ticks = follow(moves, 0.27, 0.0, 0.05);
		double worst = 0.0;
		double worstAt = 0.0;
		for (int i = 1; i < ticks.size(); i++) {
			double d = Math.abs(wrap(ticks.get(i).yaw() - ticks.get(i - 1).yaw()));
			if (d > worst) {
				worst = d;
				worstAt = ticks.get(i).progress();
			}
		}
		assertTrue(worst < 5.0, "desired heading jumped " + worst + " deg at progress " + worstAt);
	}

	@Test
	void onAStepTheAimPointIsExactlyTheStepAxisCentreAhead() {
		List<PathMove> moves = staircase();
		PathSpline spline = PathSpline.fromMoves(moves, 0, 0.72);
		PathMove descend = moves.get(1);
		double px = 0.62;
		double pz = -1.34;
		double[] expected = Steering.centreAhead(descend, px, pz, Steering.STEP_REACH);
		double[] target = Steering.aimPoint(spline, 0.9, px, pz, 2.5, descend, descend, true, null, 0.0);
		assertEquals(expected[0], target[0], 1.0e-9);
		assertEquals(expected[1], target[1], 1.0e-9);

		// Even while a previous step's axis is still fading, the coming step wins.
		PathMove finished = moves.get(0);
		double slided = Steering.approachWeight(descend, px, pz);
		assertTrue(slided > 0.0);
		// On step (weight 1) the release hold contributes nothing.
		double[] held = Steering.aimPoint(spline, 0.9, px, pz, 2.5, descend, descend, true, finished, 1.0);
		assertEquals(expected[0], held[0], 1.0e-9);
		assertEquals(expected[1], held[1], 1.0e-9);
	}
}
