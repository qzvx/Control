package dev.control.core.path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PathSplineTest {
	private static PathMove walk(int fx, int fy, int fz, int tx, int ty, int tz) {
		return new PathMove(fx, fy, fz, tx, ty, tz, MoveType.WALK, List.of(), 0, 1.0);
	}

	private static List<PathMove> straight(int length) {
		List<PathMove> moves = new ArrayList<>();
		for (int i = 0; i < length; i++) {
			moves.add(walk(i, 64, 0, i + 1, 64, 0));
		}
		return moves;
	}

	@Test
	void straightPathKeepsLengthAndHeading() {
		PathSpline spline = PathSpline.fromMoves(straight(4), 0, 0.72);
		assertFalse(spline.isEmpty());
		assertEquals(4.0, spline.length(), 0.05);
		double[] start = spline.at(0.0);
		assertEquals(0.5, start[0], 1.0e-6);
		assertEquals(64.0, start[1], 1.0e-6);
		double[] end = spline.at(spline.length());
		assertEquals(4.5, end[0], 0.05);
		// Moving +X: yaw is -90 in the LookMath convention (atan2(0, 1) - 90).
		assertEquals(-90.0, spline.yawAt(2.0), 0.5);
		assertEquals(0.0, spline.turnAhead(0.0, 4.0), 0.1);
	}

	@Test
	void cornerIsRoundedAndProjectionTracksProgress() {
		List<PathMove> moves = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			moves.add(walk(i, 64, 0, i + 1, 64, 0));
		}
		for (int i = 0; i < 3; i++) {
			moves.add(walk(3, 64, i, 3, 64, i + 1));
		}
		PathSpline spline = PathSpline.fromMoves(moves, 0, 0.72);
		assertFalse(spline.isEmpty());
		// The rounded corner cuts across the (3.5, 0.5) cell corner, so the
		// curve is slightly shorter than the sharp 6 block polyline.
		assertTrue(spline.length() < 6.0);
		assertTrue(spline.length() > 5.2);
		// There is a real turn ahead of the start.
		assertTrue(Math.abs(spline.turnAhead(0.0, 5.0)) > 45.0);
		// Projection advances monotonically along +X, then along +Z.
		double first = spline.project(0.8, 0.5, 0.0, spline.length());
		double middle = spline.project(3.2, 0.6, 0.0, spline.length());
		double corner = spline.project(3.5, 0.6, 3.4, spline.length());
		double late = spline.project(3.5, 0.6, 5.8, spline.length());
		assertTrue(first < middle);
		assertTrue(middle < corner);
		assertTrue(corner < late);
	}

	@Test
	void slopeAheadReportsElevation() {
		List<PathMove> moves = new ArrayList<>();
		moves.add(new PathMove(0, 64, 0, 1, 65, 0, MoveType.ASCEND, List.of(), 0, 1.0));
		moves.add(new PathMove(1, 65, 0, 2, 65, 0, MoveType.WALK, List.of(), 0, 1.0));
		PathSpline spline = PathSpline.fromMoves(moves, 0, 0.3);
		assertTrue(spline.slopeAhead(0.0, 2.0) > 10.0);
	}

	@Test
	void emptyOrSingleMoveIsEmptySpline() {
		assertTrue(PathSpline.fromMoves(List.of(), 0, 0.72).isEmpty());
		PathMove only = walk(0, 64, 0, 0, 64, 0);
		assertTrue(PathSpline.fromMoves(List.of(only), 0, 0.72).isEmpty());
	}
}
