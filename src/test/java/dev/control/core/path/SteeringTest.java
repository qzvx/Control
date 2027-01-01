package dev.control.core.path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.control.core.human.LookMath;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SteeringTest {
	private static PathMove walk(int fx, int fy, int fz, int tx, int ty, int tz) {
		return new PathMove(fx, fy, fz, tx, ty, tz, MoveType.WALK, List.of(), 0, 1.0);
	}

	private static PathMove step(int fx, int fy, int fz, int tx, int ty, int tz, MoveType type) {
		return new PathMove(fx, fy, fz, tx, ty, tz, type, List.of(), 0, 1.0);
	}

	private static long key(int x, int y, int z) {
		return ((long) x << 40) ^ ((long) y << 20) ^ z;
	}

	private static double yawTo(double[] target, double px, double pz) {
		return LookMath.yaw(target[0] - px, 0.0, target[1] - pz);
	}

	private static PathSpline straightEast(int cells) {
		List<PathMove> moves = new ArrayList<>();
		for (int i = 0; i < cells; i++) {
			moves.add(walk(i, 64, 0, i + 1, 64, 0));
		}
		return PathSpline.fromMoves(moves, 0, 0.72);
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
		double[] target = Steering.routePoint(spline, 2.0, 2.5, 0.5, 64, 2.5, Steering.DEFAULT_REACH, null);
		assertEquals(5.0, target[0], 1.0e-6);
		assertEquals(0.5, target[1], 1.0e-6);
		assertEquals(-90.0, yawTo(target, 2.5, 0.5), 1.0e-6);

		PathSmoother.Floor open = (x, y, z) -> y == 64 && z == 0 && x >= 0 && x <= 8;
		double[] visible = Steering.routePoint(spline, 2.0, 2.5, 0.5, 64, 2.5, Steering.DEFAULT_REACH, open);
		assertEquals(target[0], visible[0], 1.0e-6);
		assertEquals(target[1], visible[1], 1.0e-6);
	}

	@Test
	void routePointPushesTheEndOfTheRouteOutToReach() {
		PathSpline spline = straightEast(8);
		double[] nearEnd = Steering.routePoint(spline, 7.0, 7.5, 0.5, 64, 2.5, Steering.DEFAULT_REACH, null);
		assertEquals(-90.0, yawTo(nearEnd, 7.5, 0.5), 1.0e-6);
		assertEquals(Steering.DEFAULT_REACH, Math.hypot(nearEnd[0] - 7.5, nearEnd[1] - 0.5), 1.0e-6);

		double[] pastEnd = Steering.routePoint(spline, 8.0, 8.4, 0.5, 64, 2.5, Steering.DEFAULT_REACH, null);
		assertEquals(-90.0, yawTo(pastEnd, 8.4, 0.5), 1.0e-6);
		assertEquals(Steering.DEFAULT_REACH, Math.hypot(pastEnd[0] - 8.4, pastEnd[1] - 0.5), 1.0e-6);
	}

	@Test
	void routePointStopsAtTheLevelChangeOfADrop() {
		List<PathMove> moves = new ArrayList<>();
		moves.add(walk(4, 64, 0, 3, 64, 0));
		moves.add(walk(3, 64, 0, 2, 64, 0));
		moves.add(walk(2, 64, 0, 1, 64, 0));
		moves.add(step(1, 64, 0, 0, 63, 0, MoveType.DESCEND));
		PathSpline spline = PathSpline.fromMoves(moves, 0, 0.72);
		Set<Long> open = new HashSet<>();
		for (int x = 1; x <= 4; x++) {
			open.add(key(x, 64, 0));
		}
		open.add(key(0, 64, 0));
		open.add(key(0, 63, 0));
		PathSmoother.Floor floor = (x, y, z) -> open.contains(key(x, y, z));

		double[] target = Steering.routePoint(spline, 2.0, 2.5, 0.5, 64, 3.0, Steering.DEFAULT_REACH, floor);
		assertEquals(90.0, yawTo(target, 2.5, 0.5), 1.0e-6, "aim points straight at the drop, not past it");
		assertEquals(0.5, target[1], 1.0e-6);
		assertTrue(target[0] < 1.5, "aim is pulled back to the visible part of the ramp");
		assertTrue(Math.hypot(target[0] - 2.5, target[1] - 0.5) >= Steering.DEFAULT_REACH - 1.0e-9);
	}

	@Test
	void routePointClampsAtTheVisiblePartOfACorner() {
		List<PathMove> moves = new ArrayList<>();
		moves.add(walk(0, 64, 0, 1, 64, 0));
		moves.add(walk(1, 64, 0, 2, 64, 0));
		moves.add(walk(2, 64, 0, 2, 64, -1));
		moves.add(walk(2, 64, -1, 2, 64, -2));
		PathSpline spline = PathSpline.fromMoves(moves, 0, 0.72);
		Set<Long> open = new HashSet<>();
		for (int x = 0; x <= 2; x++) {
			open.add(key(x, 64, 0));
		}
		open.add(key(2, 64, -1));
		open.add(key(2, 64, -2));
		PathSmoother.Floor floor = (x, y, z) -> open.contains(key(x, y, z));

		double px = 0.6;
		double pz = 0.5;
		double[] raw = spline.at(3.1);
		double rawYaw = LookMath.yaw(raw[0] - px, 0.0, raw[2] - pz);
		double[] target = Steering.routePoint(spline, 0.1, px, pz, 64, 3.0, Steering.DEFAULT_REACH, floor);
		double yaw = yawTo(target, px, pz);
		assertTrue(rawYaw < -110.0, "unclamped lookahead would point around the corner: " + rawYaw);
		assertTrue(yaw > rawYaw + 5.0, "clamped aim must stay nearer the visible bend: " + yaw);
		assertTrue(yaw <= -89.0, "clamped aim must not turn backwards: " + yaw);
		assertTrue(Math.hypot(target[0] - px, target[1] - pz) >= Steering.DEFAULT_REACH - 1.0e-9);
	}

	@Test
	void routePointWithoutVisibilityStillFollowsTheRouteTangent() {
		PathSpline spline = straightEast(8);
		PathSmoother.Floor blocked = (x, y, z) -> false;
		double[] target = Steering.routePoint(spline, 2.0, 2.5, 0.5, 64, 2.5, Steering.DEFAULT_REACH, blocked);
		assertEquals(-90.0, yawTo(target, 2.5, 0.5), 1.0e-6);
		assertEquals(Steering.DEFAULT_REACH, Math.hypot(target[0] - 2.5, target[1] - 0.5), 1.0e-6);

		// Standing exactly on the near fallback sample must not produce a NaN bearing.
		double[] standing = Steering.routePoint(spline, 2.0, 2.7, 0.5, 64, 2.5, Steering.DEFAULT_REACH, blocked);
		assertEquals(-90.0, yawTo(standing, 2.7, 0.5), 1.0e-6);
		assertEquals(Steering.DEFAULT_REACH, Math.hypot(standing[0] - 2.7, standing[1] - 0.5), 1.0e-6);
	}

	@Test
	void routePointWithoutSightLineCheckUsesTheFullLookahead() {
		List<PathMove> moves = new ArrayList<>();
		moves.add(walk(0, 64, 0, 1, 64, 0));
		moves.add(walk(1, 64, 0, 2, 64, 0));
		moves.add(walk(2, 64, 0, 2, 64, -1));
		moves.add(walk(2, 64, -1, 2, 64, -2));
		PathSpline spline = PathSpline.fromMoves(moves, 0, 0.72);
		double[] target = Steering.routePoint(spline, 0.1, 0.6, 0.5, 64, 3.0, Steering.DEFAULT_REACH, null);
		// Raw lookahead at s = 3.1 sits on the leg after the rounded corner.
		assertEquals(-123.85, yawTo(target, 0.6, 0.5), 0.3);
	}

	@Test
	void routePointReturnsNullForAnEmptySpline() {
		assertNull(Steering.routePoint(null, 0.0, 0.0, 0.0, 64, 2.5, Steering.DEFAULT_REACH, null));
		assertNull(Steering.routePoint(PathSpline.EMPTY, 0.0, 0.0, 0.0, 64, 2.5, Steering.DEFAULT_REACH, null));
	}
}
