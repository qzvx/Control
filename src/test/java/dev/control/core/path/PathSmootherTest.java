package dev.control.core.path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PathSmootherTest {
	private static PathMove walk(int fx, int fy, int fz, int tx, int ty, int tz) {
		return new PathMove(fx, fy, fz, tx, ty, tz, MoveType.WALK, List.of(), 0, 1.0);
	}

	private static long key(int x, int y, int z) {
		return ((long) x << 40) ^ ((long) y << 20) ^ z;
	}

	@Test
	void straightensADiagonalStaircase() {
		List<PathMove> moves = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			moves.add(walk(i, 0, i, i + 1, 0, i + 1));
		}
		Set<Long> open = new HashSet<>();
		for (int x = -1; x <= 7; x++) {
			for (int z = -1; z <= 7; z++) {
				open.add(key(x, 0, z));
			}
		}
		PathSmoother.Floor floor = (x, y, z) -> open.contains(key(x, y, z));
		List<PathSpline.Vec> points = PathSmoother.simplify(moves, 0, PathSmoother.DEFAULT_MAX_SKIP, floor);
		assertEquals(2, points.size(), "staircase should collapse to one segment");
		assertEquals(0.5, points.get(0).x(), 1.0e-9);
		assertEquals(0.5, points.get(0).z(), 1.0e-9);
		assertEquals(6.5, points.get(1).x(), 1.0e-9);
		assertEquals(6.5, points.get(1).z(), 1.0e-9);
		PathSpline spline = PathSpline.fromCells(points, 0.72);
		assertTrue(Math.abs(spline.turnAhead(0.0, 4.0)) < 0.5);
	}

	@Test
	void doesNotCutAcrossAMissingFloorCell() {
		List<PathMove> moves = new ArrayList<>();
		moves.add(walk(0, 0, 0, 1, 0, 0));
		moves.add(walk(1, 0, 0, 1, 0, 1));
		moves.add(walk(1, 0, 1, 2, 0, 1));
		moves.add(walk(2, 0, 1, 3, 0, 1));
		moves.add(walk(3, 0, 1, 3, 0, 0));
		moves.add(walk(3, 0, 0, 4, 0, 0));
		Set<Long> open = new HashSet<>();
		for (int x = -1; x <= 5; x++) {
			for (int z = -1; z <= 2; z++) {
				open.add(key(x, 0, z));
			}
		}
		// The cell that a straight line from start to end would cross is a hole.
		open.remove(key(2, 0, 0));
		PathSmoother.Floor floor = (x, y, z) -> open.contains(key(x, y, z));
		List<PathSpline.Vec> points = PathSmoother.simplify(moves, 0, PathSmoother.DEFAULT_MAX_SKIP, floor);
		assertTrue(points.size() >= 3, "the detour around the hole must remain");
		assertFalse(PathSmoother.lineClear(points.get(0), points.get(points.size() - 1), floor));
		for (PathSpline.Vec point : points) {
			assertTrue(floor.walkable((int) Math.floor(point.x()), (int) Math.round(point.y()),
					(int) Math.floor(point.z())));
		}
	}

	@Test
	void steeringSightLineWorksWhileTouchingAWall() {
		// Corridor x >= 1, with the player resting against the block at x = 0.
		PathSmoother.Floor floor = (x, y, z) -> x >= 1 && y == 64 && z >= 0 && z <= 2;
		PathSpline.Vec player = new PathSpline.Vec(1.30, 64.0, 0.5);
		PathSpline.Vec target = new PathSpline.Vec(3.5, 64.0, 0.5);
		assertFalse(PathSmoother.lineClear(player, target, floor),
				"padded route footprint overlaps the wall at contact");
		assertTrue(PathSmoother.lineClear(player, target, floor, 0.295),
				"steering sight line should clear from wall contact");
	}

	@Test
	void keepsStepTransitionsExactAndCollapsesOnlyFlatRuns() {
		List<PathMove> moves = new ArrayList<>();
		moves.add(walk(0, 0, 0, 1, 0, 0));
		moves.add(walk(1, 0, 0, 2, 0, 0));
		moves.add(new PathMove(2, 0, 0, 3, 1, 0, MoveType.ASCEND, List.of(), 0, 1.0));
		moves.add(walk(3, 1, 0, 4, 1, 0));
		moves.add(walk(4, 1, 0, 5, 1, 0));
		PathSmoother.Floor floor = (x, y, z) -> x >= -1 && x <= 6 && z >= -1 && z <= 1 && (y == 0 || y == 1);
		List<PathSpline.Vec> points = PathSmoother.simplify(moves, 0, PathSmoother.DEFAULT_MAX_SKIP, floor);
		assertEquals(4, points.size());
		assertEquals(0.5, points.get(0).x(), 1.0e-9);
		assertEquals(2.5, points.get(1).x(), 1.0e-9);
		assertEquals(0.0, points.get(1).y(), 1.0e-9);
		assertEquals(3.5, points.get(2).x(), 1.0e-9);
		assertEquals(1.0, points.get(2).y(), 1.0e-9);
		assertEquals(5.5, points.get(3).x(), 1.0e-9);
		assertEquals(1.0, points.get(3).y(), 1.0e-9);
	}
}
