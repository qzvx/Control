package dev.control.core.path;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Incremental A* over block positions. A node is the block the player's feet
 * occupy; the player body spans y and y+1. {@link #step(int)} performs a bounded
 * number of expansions so the search can be spread over client ticks.
 */
public final class PathSearch {
	public record Options(int maxFall, boolean allowMining, boolean allowPillar, int maxNodes) {
		public static Options defaults() {
			return new Options(3, true, true, 200_000);
		}

		public Options withPillar(boolean enabled) {
			return new Options(maxFall, allowMining, enabled, maxNodes);
		}
	}

	// Cardinal steps cover walking, step-ups, drops, and mining. Diagonal
	// steps are level walks only: both shared corner columns must be open,
	// supported, and safe, so a diagonal never clips a wall or cuts across a gap.
	private static final int[][] DIRS = {
			{1, 0}, {-1, 0}, {0, 1}, {0, -1}
	};
	private static final int[][] DIAGONALS = {
			{1, 1}, {1, -1}, {-1, 1}, {-1, -1}
	};
	private static final double DIAGONAL_COST = Math.sqrt(2.0);
	private static final double BREAK_PENALTY = 0.18;
	private static final double PLACE_COST = 2.2;

	private record Pos(int x, int y, int z) {
	}

	private record Edge(Pos to, PathMove move) {
	}

	private record Link(Pos parent, PathMove move) {
	}

	private record Open(double f, double h, double g, long order, Pos pos) implements Comparable<Open> {
		@Override
		public int compareTo(Open other) {
			int byF = Double.compare(f, other.f);
			if (byF != 0) return byF;
			int byH = Double.compare(h, other.h);
			if (byH != 0) return byH;
			return Long.compare(order, other.order);
		}
	}

	private final PathWorld world;
	private final Goal goal;
	private final Options options;
	private final Pos start;

	private final PriorityQueue<Open> open = new PriorityQueue<>();
	private final HashMap<Pos, Double> gScore = new HashMap<>();
	private final HashMap<Pos, Link> parents = new HashMap<>();
	private final Set<Pos> closed = new HashSet<>();
	private final List<Edge> edges = new ArrayList<>(24);

	private long order;
	private int expanded;
	private boolean done;
	private boolean found;
	private String failReason = "search not finished";
	private List<PathMove> moves = List.of();

	public PathSearch(PathWorld world, int startX, int startY, int startZ, Goal goal, Options options) {
		this.world = world;
		this.goal = goal;
		this.options = options;
		this.start = new Pos(startX, startY, startZ);
		this.gScore.put(start, 0.0);
		double h = goal.heuristic(startX, startY, startZ);
		this.open.add(new Open(h, h, 0.0, order++, start));
	}

	public boolean isDone() {
		return done;
	}

	/** Runs at most {@code maxExpansions} node expansions. */
	public void step(int maxExpansions) {
		int budget = Math.min(maxExpansions, options.maxNodes - expanded);
		int doneThisStep = 0;
		while (!done && doneThisStep < budget && !open.isEmpty()) {
			Open entry = open.poll();
			if (entry == null) break;
			Pos pos = entry.pos;
			if (closed.contains(pos)) continue;
			Double recorded = gScore.get(pos);
			if (recorded == null || entry.g > recorded + 1.0e-9) continue;

			closed.add(pos);
			expanded++;
			doneThisStep++;

			if (goal.test(pos.x, pos.y, pos.z)) {
				done = true;
				found = true;
				failReason = "ok";
				moves = reconstruct(pos);
				return;
			}

			edges.clear();
			expand(pos);
			for (Edge edge : edges) {
				Pos next = edge.to;
				if (closed.contains(next)) continue;
				double tentative = entry.g + edge.move.cost();
				Double previous = gScore.get(next);
				if (previous != null && tentative >= previous - 1.0e-9) continue;
				gScore.put(next, tentative);
				parents.put(next, new Link(pos, edge.move));
				double h = goal.heuristic(next.x, next.y, next.z);
				open.add(new Open(tentative + h, h, tentative, order++, next));
			}
		}

		if (!done && (open.isEmpty() || expanded >= options.maxNodes)) {
			done = true;
			found = false;
			failReason = expanded >= options.maxNodes ? "node limit reached" : "no path";
		}
	}

	public PathResult result() {
		if (!done) {
			return PathResult.failure(expanded, "search not finished");
		}
		return found ? PathResult.success(moves, expanded) : PathResult.failure(expanded, failReason);
	}

	private List<PathMove> reconstruct(Pos end) {
		LinkedList<PathMove> reversed = new LinkedList<>();
		Pos current = end;
		while (!current.equals(start)) {
			Link link = parents.get(current);
			if (link == null) break;
			reversed.addFirst(link.move);
			current = link.parent;
		}
		return reversed;
	}

	private void expand(Pos p) {
		int x = p.x;
		int y = p.y;
		int z = p.z;

		for (int[] dir : DIRS) {
			int tx = x + dir[0];
			int tz = z + dir[1];
			if (!world.isLoaded(tx, tz)) continue;
			considerLevel(p, tx, y, tz, 1.0);
			considerStepUp(p, tx, tz, 1.0);
			considerFall(p, tx, tz, 1.0);
		}
		for (int[] dir : DIAGONALS) {
			int tx = x + dir[0];
			int tz = z + dir[1];
			if (!world.isLoaded(tx, tz) || !world.isLoaded(tx, z) || !world.isLoaded(x, tz)) continue;
			considerDiagonalWalk(p, tx, y, tz);
		}

		considerPillarUp(p);
		considerMineDown(p);
	}

	/** Level diagonal walk; both shared corner columns must be fully walkable. */
	private void considerDiagonalWalk(Pos p, int tx, int ty, int tz) {
		if (!levelOpen(tx, ty, tz) || !standable(tx, ty, tz)) return;
		int cx = tx;
		int cz = p.z;
		if (!levelOpen(cx, ty, cz) || !standable(cx, ty, cz)) return;
		cx = p.x;
		cz = tz;
		if (!levelOpen(cx, ty, cz) || !standable(cx, ty, cz)) return;
		addEdge(p, tx, ty, tz, MoveType.WALK, List.of(), null, 0, DIAGONAL_COST);
	}

	private boolean levelOpen(int x, int y, int z) {
		return world.isPassable(x, y, z) && world.isPassable(x, y + 1, z);
	}

	/** Same block level; mines blocks in the way when mining is enabled. */
	private void considerLevel(Pos p, int tx, int ty, int tz, double base) {
		boolean feetOpen = world.isPassable(tx, ty, tz);
		boolean headOpen = world.isPassable(tx, ty + 1, tz);
		if (!feetOpen || !headOpen) {
			if (!options.allowMining) return;
			List<BlockTarget> breaks = new ArrayList<>(2);
			if (!feetOpen) {
				if (!canMine(tx, ty, tz)) return;
				breaks.add(new BlockTarget(tx, ty, tz));
			}
			if (!headOpen) {
				if (!canMine(tx, ty + 1, tz)) return;
				breaks.add(new BlockTarget(tx, ty + 1, tz));
			}
			if (breaks.isEmpty()) return;
			if (!standable(tx, ty, tz)) return;
			double cost = base + BREAK_PENALTY + breakCost(breaks);
			addEdge(p, tx, ty, tz, MoveType.MINE, breaks, null, 0, cost);
			return;
		}
		if (!standable(tx, ty, tz)) return;
		addEdge(p, tx, ty, tz, MoveType.WALK, List.of(), null, 0, base);
	}

	/** Jump up one block, clearing or mining the headroom. */
	private void considerStepUp(Pos p, int tx, int tz, double base) {
		int y = p.y;
		int ty = y + 1;
		if (ty + 1 > world.maxY()) return;
		List<BlockTarget> breaks = new ArrayList<>(3);

		if (!world.isPassable(p.x, y + 1, p.z)) {
			if (!canMine(p.x, y + 1, p.z)) return;
			breaks.add(new BlockTarget(p.x, y + 1, p.z));
		}
		if (!world.isSupport(tx, y, tz) || world.isDangerous(tx, y, tz)) {
			return;
		}
		if (!world.isPassable(tx, ty, tz)) {
			if (!canMine(tx, ty, tz)) return;
			breaks.add(new BlockTarget(tx, ty, tz));
		}
		if (!world.isPassable(tx, ty + 1, tz)) {
			if (!canMine(tx, ty + 1, tz)) return;
			breaks.add(new BlockTarget(tx, ty + 1, tz));
		}
		if (!safeAround(tx, ty, tz)) return;
		double cost = base + 0.55 + BREAK_PENALTY * breaks.size() + breakCost(breaks);
		addEdge(p, tx, ty, tz, MoveType.ASCEND, breaks, null, 0, cost);
	}

	/** Walk off the edge and drop into the destination column. */
	private void considerFall(Pos p, int tx, int tz, double base) {
		int y = p.y;
		int lowest = Math.max(world.minY() + 1, y - options.maxFall);
		for (int ty = y - 1; ty >= lowest; ty--) {
			if (!world.isPassable(tx, ty, tz) || !world.isPassable(tx, ty + 1, tz)) {
				return;
			}
			if (!safeAround(tx, ty, tz)) {
				return;
			}
			if (world.isSupport(tx, ty - 1, tz)) {
				int fall = y - ty;
				addEdge(p, tx, ty, tz, MoveType.DESCEND, List.of(), null, fall, base + 0.32 * fall);
				return;
			}
			if (world.isDangerous(tx, ty - 1, tz)) {
				return;
			}
		}
	}

	/** Jump and place a block in the old feet cell to gain one block. */
	private void considerPillarUp(Pos p) {
		if (!options.allowPillar || !world.hasScaffold()) return;
		int x = p.x;
		int y = p.y;
		int z = p.z;
		int ny = y + 1;
		if (ny + 1 > world.maxY()) return;
		if (!world.isPassable(x, y, z)) return;
		if (!pillarBase(x, y, z)) return;
		List<BlockTarget> breaks = new ArrayList<>(1);
		for (int cy = ny; cy <= ny + 1; cy++) {
			if (!world.isPassable(x, cy, z)) {
				if (!canMine(x, cy, z)) return;
				breaks.add(new BlockTarget(x, cy, z));
			}
		}
		if (!safeAround(x, ny, z)) return;
		double cost = PLACE_COST + BREAK_PENALTY * breaks.size() + breakCost(breaks);
		addEdge(p, x, ny, z, MoveType.PILLAR_UP, breaks, new BlockTarget(x, y, z), 0, cost);
	}

	/** Drop one block down the same column, mining the block below if needed. */
	private void considerMineDown(Pos p) {
		int x = p.x;
		int y = p.y;
		int z = p.z;
		int ny = y - 1;
		if (ny <= world.minY()) return;
		boolean belowOpen = world.isPassable(x, ny, z);
		List<BlockTarget> breaks = List.of();
		double breakCost = 0.0;
		if (!belowOpen) {
			if (!canMine(x, ny, z)) return;
			breaks = List.of(new BlockTarget(x, ny, z));
			breakCost = world.breakCost(x, ny, z);
		}
		if (!world.isSupport(x, ny - 1, z) || world.isDangerous(x, ny - 1, z)) return;
		if (!safeAround(x, ny, z)) return;
		double cost = 0.30 + (breaks.isEmpty() ? 0.0 : BREAK_PENALTY + breakCost);
		addEdge(p, x, ny, z, MoveType.MINE_DOWN, breaks, null, 1, cost);
	}

	/**
	 * A pillar tower stands either on a real support block or on the air column
	 * above the ground where previous moves placed scaffold blocks. Nodes with
	 * air below them are only reachable through PILLAR_UP, so continuing up the
	 * same column is the only way this scan is used.
	 */
	private boolean pillarBase(int x, int y, int z) {
		int limit = Math.max(world.minY() + 1, y - 96);
		for (int yy = y - 1; yy >= limit; yy--) {
			if (world.isPassable(x, yy, z)) {
				continue;
			}
			return world.isSupport(x, yy, z) && !world.isDangerous(x, yy, z);
		}
		return false;
	}

	private void addEdge(Pos from, int tx, int ty, int tz, MoveType type,
			List<BlockTarget> breaks, BlockTarget place, int fall, double cost) {
		PathMove move = new PathMove(from.x, from.y, from.z, tx, ty, tz, type, breaks, place, fall, cost);
		edges.add(new Edge(new Pos(tx, ty, tz), move));
	}

	private boolean canMine(int x, int y, int z) {
		return options.allowMining
				&& world.isBreakable(x, y, z)
				&& !world.isDangerous(x, y, z);
	}

	private boolean standable(int x, int y, int z) {
		return world.isSupport(x, y - 1, z)
				&& !world.isDangerous(x, y - 1, z)
				&& safeAround(x, y, z);
	}

	/**
	 * Rejects destinations that touch a hazard in the feet, head, or support
	 * layer, including adjacent cells.
	 */
	private boolean safeAround(int x, int y, int z) {
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				for (int dy = -1; dy <= 1; dy++) {
					if (dx == 0 && dz == 0 && dy == -1) continue;
					if (world.isDangerous(x + dx, y + dy, z + dz)) {
						return false;
					}
				}
			}
		}
		return true;
	}

	private double breakCost(List<BlockTarget> targets) {
		double total = 0.0;
		for (BlockTarget target : targets) {
			total += world.breakCost(target.x(), target.y(), target.z());
		}
		return total;
	}
}
