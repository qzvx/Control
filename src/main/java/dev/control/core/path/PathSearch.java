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
 *
 * <p>World queries are memoized in a {@link Cache} that can be shared across
 * searches for a short time, so a replan does not re-read the whole world.
 * World bits are cached independently of search options; option checks are
 * applied on top.
 */
public final class PathSearch {
	public record Options(int maxFall, boolean allowMining, boolean allowPillar, int maxNodes) {
		/**
		 * Ordinary walking: step-ups, drops, diagonal walks, and water. Mining
		 * and pillaring stay off unless a caller asks for them explicitly.
		 */
		public static Options defaults() {
			return new Options(3, false, false, 12_000);
		}

		public Options withPillar(boolean enabled) {
			return new Options(maxFall, allowMining, enabled, maxNodes);
		}

		public Options withMining(boolean enabled) {
			return new Options(maxFall, enabled, allowPillar, maxNodes);
		}

		public Options withMaxNodes(int nodes) {
			return new Options(maxFall, allowMining, allowPillar, nodes);
		}
	}

	/**
	 * Reusable world-query memo shared by searches. Entries expire after a
	 * short time and are cleared when the backing world changes, so block
	 * edits and chunk loads are reflected quickly.
	 */
	public static final class Cache {
		private static final long TTL_NANOS = 300_000_000L;
		final HashMap<Long, Integer> flags = new HashMap<>();
		final HashMap<Long, Boolean> safe = new HashMap<>();
		final HashMap<Long, Boolean> stand = new HashMap<>();
		final HashMap<Long, Double> cost = new HashMap<>();
		final HashMap<Long, Double> clearance = new HashMap<>();
		final HashMap<Long, Double> offset = new HashMap<>();
		private PathWorld owner;
		private long stamp;

		public void invalidate() {
			this.flags.clear();
			this.safe.clear();
			this.stand.clear();
			this.cost.clear();
			this.clearance.clear();
			this.offset.clear();
			this.owner = null;
		}

		boolean prepare(PathWorld world) {
			long now = System.nanoTime();
			if (this.owner != world || now - this.stamp > TTL_NANOS) {
				invalidate();
				this.owner = world;
				this.stamp = now;
				return false;
			}
			return true;
		}
	}

	// Cardinal steps cover walking, step-ups, drops, water, and the optional
	// mining moves. Diagonal steps cover level walks, diagonal step-ups and
	// diagonal drops: shared corner columns must be clear of walls so a
	// diagonal never clips a wall or cuts across a gap.
	private static final int[][] DIRS = {
			{1, 0}, {-1, 0}, {0, 1}, {0, -1}
	};
	private static final int[][] DIAGONALS = {
			{1, 1}, {1, -1}, {-1, 1}, {-1, -1}
	};
	private static final double DIAGONAL_COST = Math.sqrt(2.0);
	private static final double BREAK_PENALTY = 0.18;
	private static final double PLACE_COST = 2.2;
	private static final double STEP_UP_COST = 0.55;
	private static final double SHALLOW_WATER_COST = 0.6;
	private static final double DEEP_WATER_COST = 3.5;
	private static final double SWIM_OUT_COST = 0.6;
	private static final double CLEARANCE_BLOCKED_COST = 0.12;
	private static final double CLEARANCE_EDGE_COST = 0.08;
	private static final double CLEARANCE_MAX = 0.5;
	/**
	 * Tallest partial block allowed in a destination feet cell during a
	 * one-block jump. The jump apex is about 1.25 blocks, so only snow layers
	 * and carpets (up to 0.16) add little enough height; a path or farmland
	 * block (0.9375) on top of a full block needs nearly two blocks of rise.
	 */
	public static final double JUMPABLE_STEP_OFFSET = 0.16;
	/**
	 * Deepest drop scanned when looking for water. Water breaks any fall, so a
	 * cliff beside a lake or river is a valid way down even when the solid
	 * ground limit would reject the same height; solid landings stay capped at
	 * {@link Options#maxFall()}.
	 */
	private static final int DEEP_WATER_FALL = 48;

	private static final int PASSABLE = 1;
	private static final int SUPPORT = 2;
	private static final int WATER = 4;
	private static final int DANGEROUS = 8;
	private static final int BREAKABLE = 16;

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
	private final Cache cache;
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
		this(world, startX, startY, startZ, goal, options, new Cache());
	}

	public PathSearch(PathWorld world, int startX, int startY, int startZ, Goal goal, Options options, Cache cache) {
		this.world = world;
		this.goal = goal;
		this.options = options;
		this.cache = cache == null ? new Cache() : cache;
		this.cache.prepare(world);
		// A swimmer's feet may sit below the surface while the body floats.
		// Navigation nodes for water columns always live at the surface cell,
		// so lift a water start to the top water cell before planning.
		int startNodeY = startY;
		if (world.isWater(startX, startNodeY, startZ)) {
			int limit = world.maxY() - 1;
			while (startNodeY < limit
					&& world.isWater(startX, startNodeY + 1, startZ)
					&& world.isPassable(startX, startNodeY + 2, startZ)) {
				startNodeY++;
			}
		}
		this.start = new Pos(startX, startNodeY, startZ);
		this.gScore.put(start, 0.0);
		double h = goal.heuristic(startX, startNodeY, startZ);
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
		boolean swimming = water(x, y, z) && !water(x, y + 1, z);

		for (int[] dir : DIRS) {
			int tx = x + dir[0];
			int tz = z + dir[1];
			if (!world.isLoaded(tx, tz)) continue;
			considerLevel(p, tx, y, tz, 1.0);
			considerStepUp(p, tx, tz, 1.0);
			if (swimming) {
				considerSwimOut(p, tx, tz, 1.0);
			}
			considerFall(p, tx, tz, 1.0);
		}
		for (int[] dir : DIAGONALS) {
			int tx = x + dir[0];
			int tz = z + dir[1];
			if (!world.isLoaded(tx, tz) || !world.isLoaded(tx, z) || !world.isLoaded(x, tz)) continue;
			considerDiagonalWalk(p, tx, y, tz);
			considerDiagonalStepUp(p, tx, tz);
			considerDiagonalDrop(p, tx, tz);
		}

		considerPillarUp(p);
		considerMineDown(p);
	}

	/** Level diagonal walk; both shared corner columns must be fully walkable. */
	private void considerDiagonalWalk(Pos p, int tx, int ty, int tz) {
		if (!columnClear(tx, ty, tz) || !standable(tx, ty, tz)) return;
		int cx = tx;
		int cz = p.z;
		if (!columnClear(cx, ty, cz) || !standable(cx, ty, cz)) return;
		cx = p.x;
		cz = tz;
		if (!columnClear(cx, ty, cz) || !standable(cx, ty, cz)) return;
		double cost = DIAGONAL_COST + waterPenalty(tx, ty, tz) + clearance(tx, ty, tz);
		addEdge(p, tx, ty, tz, MoveType.WALK, List.of(), 0, cost);
	}

	/** Diagonal jump up one block; shared corners must not form walls above the step. */
	private void considerDiagonalStepUp(Pos p, int tx, int tz) {
		int y = p.y;
		int ty = y + 1;
		if (ty + 1 > world.maxY()) return;
		if (!columnClear(p.x, y, p.z)) return;
		// The jump itself happens in the source column: the body rises into
		// y+1 and y+2, so a low ceiling above the head makes this step
		// impossible even when the destination column is open.
		if (!passable(p.x, y + 2, p.z)) return;
		if (!passable(tx, ty, tz) || !passable(tx, ty + 1, tz)) return;
		if (floorOffset(tx, ty, tz) > JUMPABLE_STEP_OFFSET) return;
		if (!support(tx, y, tz) || dangerous(tx, y, tz)) return;
		if (!safeAround(tx, ty, tz)) return;
		if (!diagonalStepUpCorner(tx, p.z, y) || !diagonalStepUpCorner(p.x, tz, y)) return;
		double cost = DIAGONAL_COST + STEP_UP_COST + waterPenalty(tx, ty, tz) + clearance(tx, ty, tz);
		addEdge(p, tx, ty, tz, MoveType.ASCEND, List.of(), 0, cost);
	}

	private boolean diagonalStepUpCorner(int cx, int cz, int y) {
		if (!columnClear(cx, y + 1, cz)) return false;
		if (dangerous(cx, y + 1, cz) || dangerous(cx, y + 2, cz)) return false;
		if (support(cx, y, cz)) return true;
		return columnClear(cx, y, cz) && support(cx, y - 1, cz) && !dangerous(cx, y - 1, cz);
	}

	/** Diagonal walk off an edge into a lower cell or water. */
	private void considerDiagonalDrop(Pos p, int tx, int tz) {
		int y = p.y;
		int lowest = Math.max(world.minY() + 1, y - DEEP_WATER_FALL);
		if (!columnClear(tx, y, p.z) || !columnClear(p.x, y, tz)) return;
		for (int ty = y - 1; ty >= lowest; ty--) {
			if (!passable(tx, ty, tz) || !passable(tx, ty + 1, tz)) return;
			if (!safeAround(tx, ty, tz)) return;
			if (water(tx, ty, tz)) {
				// Water breaks any fall; the surface cell is the first water met.
				if (!water(tx, ty + 1, tz)) {
					int fall = y - ty;
					double cost = DIAGONAL_COST + 0.32 * fall + waterPenalty(tx, ty, tz) + clearance(tx, ty, tz);
					addEdge(p, tx, ty, tz, MoveType.DESCEND, List.of(), fall, cost);
				}
				return;
			}
			if (support(tx, ty - 1, tz)) {
				if (dangerous(tx, ty - 1, tz)) return;
				int fall = y - ty;
				if (fall <= options.maxFall) {
					double cost = DIAGONAL_COST + 0.32 * fall + waterPenalty(tx, ty, tz) + clearance(tx, ty, tz);
					addEdge(p, tx, ty, tz, MoveType.DESCEND, List.of(), fall, cost);
				}
				return;
			}
			if (dangerous(tx, ty - 1, tz)) {
				return;
			}
		}
	}

	private boolean columnClear(int x, int y, int z) {
		return passable(x, y, z) && passable(x, y + 1, z);
	}

	/** Same block level; mines blocks in the way only when mining is enabled. */
	private void considerLevel(Pos p, int tx, int ty, int tz, double base) {
		boolean feetOpen = passable(tx, ty, tz);
		boolean headOpen = passable(tx, ty + 1, tz);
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
			addEdge(p, tx, ty, tz, MoveType.MINE, breaks, 0, cost);
			return;
		}
		if (!standable(tx, ty, tz)) return;
		double cost = base + waterPenalty(tx, ty, tz) + clearance(tx, ty, tz);
		addEdge(p, tx, ty, tz, MoveType.WALK, List.of(), 0, cost);
	}

	/** Jump up one block. Headroom must already be open, never mined. */
	private void considerStepUp(Pos p, int tx, int tz, double base) {
		int y = p.y;
		int ty = y + 1;
		if (ty + 1 > world.maxY()) return;
		if (!passable(p.x, y + 1, p.z)) return;
		// Jumping in place needs the cell above the head open too: a two
		// block high gap (feet + head) leaves no vertical room to rise onto
		// the step, so the player would just bump the ceiling forever.
		if (!passable(p.x, y + 2, p.z)) return;
		if (!passable(tx, ty, tz) || !passable(tx, ty + 1, tz)) return;
		if (floorOffset(tx, ty, tz) > JUMPABLE_STEP_OFFSET) return;
		int step = flags(tx, y, tz);
		if ((step & SUPPORT) == 0 || (step & DANGEROUS) != 0) return;
		if (!safeAround(tx, ty, tz)) return;
		double cost = base + STEP_UP_COST + waterPenalty(tx, ty, tz) + clearance(tx, ty, tz);
		addEdge(p, tx, ty, tz, MoveType.ASCEND, List.of(), 0, cost);
	}

	/** From a water surface cell, climb out onto a bank one block above the water surface. */
	private void considerSwimOut(Pos p, int tx, int tz, double base) {
		int y = p.y;
		int ty = y + 2;
		if (ty + 1 > world.maxY()) return;
		if (!passable(p.x, y + 1, p.z)) return;
		if (!passable(p.x, y + 2, p.z)) return;
		int bank = flags(tx, y + 1, tz);
		if ((bank & SUPPORT) == 0 || (bank & DANGEROUS) != 0) return;
		if (!passable(tx, ty, tz) || !passable(tx, ty + 1, tz)) return;
		if (floorOffset(tx, ty, tz) > JUMPABLE_STEP_OFFSET) return;
		if (!safeAround(tx, ty, tz)) return;
		addEdge(p, tx, ty, tz, MoveType.ASCEND, List.of(), 0, base + SWIM_OUT_COST);
	}

	/** Walk off the edge and drop into the destination column or water. */
	private void considerFall(Pos p, int tx, int tz, double base) {
		int y = p.y;
		int lowest = Math.max(world.minY() + 1, y - DEEP_WATER_FALL);
		for (int ty = y - 1; ty >= lowest; ty--) {
			if (!passable(tx, ty, tz) || !passable(tx, ty + 1, tz)) {
				return;
			}
			if (!safeAround(tx, ty, tz)) {
				return;
			}
			if (water(tx, ty, tz)) {
				// The first water cell met from above is the surface cell.
				// Water breaks the fall, so any drop within the scan is safe.
				if (!water(tx, ty + 1, tz)) {
					int fall = y - ty;
					double cost = base + 0.32 * fall + waterPenalty(tx, ty, tz) + clearance(tx, ty, tz);
					addEdge(p, tx, ty, tz, MoveType.DESCEND, List.of(), fall, cost);
				}
				return;
			}
			if (support(tx, ty - 1, tz)) {
				if (dangerous(tx, ty - 1, tz)) {
					return;
				}
				int fall = y - ty;
				if (fall <= options.maxFall) {
					double cost = base + 0.32 * fall + waterPenalty(tx, ty, tz) + clearance(tx, ty, tz);
					addEdge(p, tx, ty, tz, MoveType.DESCEND, List.of(), fall, cost);
				}
				return;
			}
			if (dangerous(tx, ty - 1, tz)) {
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
		if (!passable(x, y, z)) return;
		if (!pillarBase(x, y, z)) return;
		if (!passable(x, ny, z) || !passable(x, ny + 1, z)) return;
		if (floorOffset(x, ny, z) > JUMPABLE_STEP_OFFSET) return;
		if (!safeAround(x, ny, z)) return;
		addEdge(p, x, ny, z, MoveType.PILLAR_UP, List.of(), 0, PLACE_COST);
	}

	/** Drop one block down the same column; only when mining is enabled. */
	private void considerMineDown(Pos p) {
		if (!options.allowMining) return;
		int x = p.x;
		int y = p.y;
		int z = p.z;
		int ny = y - 1;
		if (ny <= world.minY()) return;
		List<BlockTarget> breaks = List.of();
		double breakCost = 0.0;
		if (!passable(x, ny, z)) {
			if (!canMine(x, ny, z)) return;
			breaks = List.of(new BlockTarget(x, ny, z));
			breakCost = breakCost(x, ny, z);
		}
		if (!support(x, ny - 1, z) || dangerous(x, ny - 1, z)) return;
		if (!safeAround(x, ny, z)) return;
		double cost = 0.30 + (breaks.isEmpty() ? 0.0 : BREAK_PENALTY + breakCost);
		addEdge(p, x, ny, z, MoveType.MINE_DOWN, breaks, 1, cost);
	}

	/** True when a solid support block lies below the feet cell within pillar range. */
	private boolean pillarBase(int x, int y, int z) {
		int limit = Math.max(world.minY() + 1, y - 96);
		for (int yy = y - 1; yy >= limit; yy--) {
			if (passable(x, yy, z)) {
				continue;
			}
			return support(x, yy, z) && !dangerous(x, yy, z);
		}
		return false;
	}

	private void addEdge(Pos from, int tx, int ty, int tz, MoveType type,
			List<BlockTarget> breaks, int fall, double cost) {
		PathMove move = new PathMove(from.x, from.y, from.z, tx, ty, tz, type, breaks, fall, cost);
		edges.add(new Edge(new Pos(tx, ty, tz), move));
	}

	private static long packed(int x, int y, int z) {
		return ((long) (x & 0x3FFFFFF) << 38)
				| ((long) (z & 0x3FFFFFF) << 12)
				| (y & 0xFFF);
	}

	private int flags(int x, int y, int z) {
		long key = packed(x, y, z);
		Integer cached = cache.flags.get(key);
		if (cached != null) {
			return cached;
		}
		int value = 0;
		if (world.isPassable(x, y, z)) value |= PASSABLE;
		if (world.isSupport(x, y, z)) value |= SUPPORT;
		if (world.isWater(x, y, z)) value |= WATER;
		if (world.isDangerous(x, y, z)) value |= DANGEROUS;
		if (world.isBreakable(x, y, z)) value |= BREAKABLE;
		cache.flags.put(key, value);
		return value;
	}

	private boolean passable(int x, int y, int z) {
		return (flags(x, y, z) & PASSABLE) != 0;
	}

	private boolean support(int x, int y, int z) {
		return (flags(x, y, z) & SUPPORT) != 0;
	}

	private boolean water(int x, int y, int z) {
		return (flags(x, y, z) & WATER) != 0;
	}

	private boolean dangerous(int x, int y, int z) {
		return (flags(x, y, z) & DANGEROUS) != 0;
	}

	private boolean canMine(int x, int y, int z) {
		return options.allowMining
				&& (flags(x, y, z) & BREAKABLE) != 0
				&& !dangerous(x, y, z);
	}

	/**
	 * Extra cost for entering a water cell: wading is cheap, swimming in deep
	 * water is expensive so routes prefer a bank unless the crossing is short.
	 */
	private double waterPenalty(int x, int y, int z) {
		if (!water(x, y, z)) {
			return 0.0;
		}
		return SHALLOW_WATER_COST + (water(x, y - 1, z) ? DEEP_WATER_COST : 0.0);
	}

	/**
	 * Penalty for walking right against walls or along drop edges. Keeps routes
	 * a little off obstacles and cliff rims instead of scraping them.
	 */
	private double clearance(int x, int y, int z) {
		long key = packed(x, y, z);
		Double cached = cache.clearance.get(key);
		if (cached != null) {
			return cached;
		}
		double value = 0.0;
		for (int[] dir : DIRS) {
			int nx = x + dir[0];
			int nz = z + dir[1];
			if (!world.isLoaded(nx, nz)) {
				continue;
			}
			if (!columnClear(nx, y, nz)) {
				value += CLEARANCE_BLOCKED_COST;
			} else if (!water(nx, y, nz) && !support(nx, y - 1, nz) && !water(nx, y - 1, nz)) {
				value += CLEARANCE_EDGE_COST;
			}
		}
		value = Math.min(CLEARANCE_MAX, value);
		cache.clearance.put(key, value);
		return value;
	}

	/**
	 * Checks the floor and surroundings of a destination. Passability of the
	 * feet and head cells is checked by the caller, so mined destinations can
	 * be tested before their blocking cells are removed.
	 */
	private boolean standable(int x, int y, int z) {
		long key = packed(x, y, z);
		Boolean cached = cache.stand.get(key);
		if (cached != null) {
			return cached;
		}
		boolean ok;
		int feet = flags(x, y, z);
		int below = flags(x, y - 1, z);
		if ((feet & WATER) != 0) {
			// Water nodes sit at the top water cell of a column, so the player
			// swims at the surface instead of planning along the river bed.
			int head = flags(x, y + 1, z);
			ok = (head & WATER) == 0
					&& (below & (SUPPORT | WATER)) != 0
					&& (below & DANGEROUS) == 0
					&& safeAround(x, y, z);
		} else {
			ok = (below & SUPPORT) != 0
					&& (below & DANGEROUS) == 0
					&& safeAround(x, y, z);
		}
		cache.stand.put(key, ok);
		return ok;
	}

	/**
	 * Rejects destinations that touch a hazard in the feet, head, or support
	 * layer, including adjacent cells.
	 */
	private boolean safeAround(int x, int y, int z) {
		long key = packed(x, y, z);
		Boolean cached = cache.safe.get(key);
		if (cached != null) {
			return cached;
		}
		boolean safe = true;
		for (int dx = -1; dx <= 1 && safe; dx++) {
			for (int dz = -1; dz <= 1 && safe; dz++) {
				for (int dy = -1; dy <= 1; dy++) {
					if (dx == 0 && dz == 0 && dy == -1) continue;
					if (dangerous(x + dx, y + dy, z + dz)) {
						safe = false;
						break;
					}
				}
			}
		}
		cache.safe.put(key, safe);
		return safe;
	}

	private double floorOffset(int x, int y, int z) {
		long key = packed(x, y, z);
		Double cached = cache.offset.get(key);
		if (cached != null) {
			return cached;
		}
		double value = world.floorOffset(x, y, z);
		cache.offset.put(key, value);
		return value;
	}

	private double breakCost(int x, int y, int z) {
		long key = packed(x, y, z);
		Double cached = cache.cost.get(key);
		if (cached != null) {
			return cached;
		}
		double cost = world.breakCost(x, y, z);
		cache.cost.put(key, cost);
		return cost;
	}

	private double breakCost(List<BlockTarget> targets) {
		double total = 0.0;
		for (BlockTarget target : targets) {
			total += breakCost(target.x(), target.y(), target.z());
		}
		return total;
	}
}
