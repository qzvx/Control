package dev.control.core.path;

import java.util.ArrayList;
import java.util.List;

/**
 * Collapses grid staircases into straight walk segments where the ground is
 * open. A block planner can only move cell to cell, so an arbitrary heading
 * comes out as alternating cardinal and diagonal steps. Steering along every
 * cell centre of that staircase makes the camera swing left and right each
 * step. Pulling the route taut removes those artificial wiggles while every
 * shortcut is checked against a full player-sized footprint.
 */
public final class PathSmoother {
	/** Checks whether a player can stand in the cell at the given level. */
	public interface Floor {
		boolean walkable(int x, int y, int z);
	}

	public static final int DEFAULT_MAX_SKIP = 14;
	private static final double SAMPLE_STEP = 0.05;
	/** Half the player's collision width, padded slightly for a safety margin. */
	private static final double FOOT = 0.31;

	private PathSmoother() {
	}

	/**
	 * Builds the centre points of a simplified route from {@code moves}.
	 * Non-walk moves, broken cells and vertical transitions stay exact; runs
	 * of plain level walks are shortened to the farthest visible point.
	 */
	public static List<PathSpline.Vec> simplify(List<PathMove> moves, int fromIndex, int maxSkip, Floor floor) {
		List<PathSpline.Vec> points = new ArrayList<>();
		if (moves == null || fromIndex >= moves.size()) {
			return points;
		}
		PathMove first = moves.get(fromIndex);
		points.add(center(first.fromX(), first.fromY(), first.fromZ()));
		for (int i = fromIndex; i < moves.size(); i++) {
			PathMove move = moves.get(i);
			addUnique(points, center(move.toX(), move.toY(), move.toZ()));
		}
		if (points.size() < 2) {
			return new ArrayList<>(points);
		}
		int moveCount = moves.size() - fromIndex;
		if (points.size() != moveCount + 1) {
			// Duplicate cells make move indices ambiguous; return exact cells.
			return new ArrayList<>(points);
		}

		List<PathSpline.Vec> out = new ArrayList<>();
		out.add(points.get(0));
		int i = 0;
		while (i < moveCount) {
			int best = i + 1;
			PathMove firstMove = moves.get(fromIndex + i);
			if (plainWalk(firstMove)) {
				int y = firstMove.fromY();
				int limit = Math.min(moveCount, i + Math.max(2, maxSkip));
				for (int j = i + 2; j <= limit; j++) {
					PathMove next = moves.get(fromIndex + j - 1);
					if (!plainWalk(next) || next.fromY() != y || next.toY() != y) {
						break;
					}
					if (!lineClear(points.get(i), points.get(j), floor)) {
						break;
					}
					best = j;
				}
			}
			out.add(points.get(best));
			i = best;
		}
		return out;
	}

	private static boolean plainWalk(PathMove move) {
		return move.type() == MoveType.WALK && !move.needsBreaks() && move.fromY() == move.toY();
	}

	private static PathSpline.Vec center(int x, int y, int z) {
		return new PathSpline.Vec(x + 0.5, y, z + 0.5);
	}

	private static void addUnique(List<PathSpline.Vec> points, PathSpline.Vec point) {
		if (points.isEmpty()) {
			points.add(point);
			return;
		}
		PathSpline.Vec last = points.get(points.size() - 1);
		if (Math.abs(point.x() - last.x()) + Math.abs(point.y() - last.y())
				+ Math.abs(point.z() - last.z()) > 1.0e-6) {
			points.add(point);
		}
	}

	/** True when the full straight line fits a player footprint at level y. */
	public static boolean lineClear(PathSpline.Vec a, PathSpline.Vec b, Floor floor) {
		return lineClear(a, b, floor, FOOT);
	}

	/**
	 * True when the straight line fits a footprint of half-width {@code foot}
	 * at the level of {@code a}. A slightly narrower footprint lets steering
	 * test sight lines from a player already resting against a wall.
	 */
	public static boolean lineClear(PathSpline.Vec a, PathSpline.Vec b, Floor floor, double foot) {
		int y = (int) Math.round(a.y());
		double half = Math.max(0.05, foot);
		double dx = b.x() - a.x();
		double dz = b.z() - a.z();
		double length = Math.hypot(dx, dz);
		int steps = Math.max(1, (int) Math.ceil(length / SAMPLE_STEP));
		for (int s = 0; s <= steps; s++) {
			double t = (double) s / steps;
			double x = a.x() + dx * t;
			double z = a.z() + dz * t;
			if (!footOpen(x, z, y, floor, half)) {
				return false;
			}
		}
		return true;
	}

	private static boolean footOpen(double x, double z, int y, Floor floor, double half) {
		int minX = (int) Math.floor(x - half);
		int maxX = (int) Math.floor(x + half);
		int minZ = (int) Math.floor(z - half);
		int maxZ = (int) Math.floor(z + half);
		for (int cx = minX; cx <= maxX; cx++) {
			for (int cz = minZ; cz <= maxZ; cz++) {
				if (!floor.walkable(cx, y, cz)) {
					return false;
				}
			}
		}
		return true;
	}
}
