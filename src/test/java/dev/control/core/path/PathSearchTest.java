package dev.control.core.path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PathSearchTest {
	private static final char AIR = '.';
	private static final char STONE = '#';
	private static final char BEDROCK = 'B';
	private static final char PLANK = 'P';
	private static final char LAVA = '~';
	private static final char WATER = 'W';
	/** Walk-over ground cover such as a dirt path on top of a full block. */
	private static final char GROUND = 'G';
	/** A one-layer snow carpet, 0.125 high. */
	private static final char SNOW = 'S';
	/** A bottom slab, 0.5 high. */
	private static final char SLAB = 'L';

	private static final class GridWorld implements PathWorld {
		private final Map<Long, Character> cells = new HashMap<>();
		private boolean scaffold;
		private int minY = -4;
		private int maxY = 20;
		private int loadedMaxX = Integer.MAX_VALUE;

		GridWorld set(int x, int y, int z, char value) {
			if (value == AIR) {
				cells.remove(key(x, y, z));
			} else {
				cells.put(key(x, y, z), value);
			}
			return this;
		}

		GridWorld box(int x1, int y1, int z1, int x2, int y2, int z2, char value) {
			for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++) {
				for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++) {
					for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++) {
						set(x, y, z, value);
					}
				}
			}
			return this;
		}

		GridWorld scaffold(boolean value) {
			this.scaffold = value;
			return this;
		}

		GridWorld loadedMaxX(int x) {
			this.loadedMaxX = x;
			return this;
		}

		@Override
		public boolean isLoaded(int x, int z) {
			return x <= this.loadedMaxX;
		}

		private char cell(int x, int y, int z) {
			return cells.getOrDefault(key(x, y, z), AIR);
		}

		private static long key(int x, int y, int z) {
			return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
		}

		@Override
		public int minY() {
			return minY;
		}

		@Override
		public int maxY() {
			return maxY;
		}

		@Override
		public boolean isPassable(int x, int y, int z) {
			char c = cell(x, y, z);
			return c == AIR || c == WATER || c == GROUND || c == SNOW || c == SLAB;
		}

		@Override
		public boolean isSupport(int x, int y, int z) {
			char c = cell(x, y, z);
			return c == STONE || c == BEDROCK || c == PLANK;
		}

		@Override
		public double floorOffset(int x, int y, int z) {
			return switch (cell(x, y, z)) {
				case GROUND -> 0.9375;
				case SLAB -> 0.5;
				case SNOW -> 0.125;
				default -> 0.0;
			};
		}

		@Override
		public boolean isWater(int x, int y, int z) {
			return cell(x, y, z) == WATER;
		}

		@Override
		public boolean isDangerous(int x, int y, int z) {
			return cell(x, y, z) == LAVA;
		}

		@Override
		public boolean isBreakable(int x, int y, int z) {
			char c = cell(x, y, z);
			return c == STONE || c == PLANK;
		}

		@Override
		public double breakCost(int x, int y, int z) {
			char c = cell(x, y, z);
			if (c == PLANK) return 0.3;
			if (c == STONE) return 1.0;
			return 0.0;
		}

		@Override
		public boolean hasScaffold() {
			return scaffold;
		}
	}

	private static PathResult solve(PathWorld world, int sx, int sy, int sz, Goal goal, PathSearch.Options options) {
		PathSearch search = new PathSearch(world, sx, sy, sz, goal, options);
		int guard = 0;
		while (!search.isDone() && guard++ < 10_000) {
			search.step(2_000);
		}
		return search.result();
	}

	/** A flat stone floor at y=-1 with air above. */
	private static GridWorld flatWorld() {
		return new GridWorld().box(-20, -1, -20, 40, -1, 20, STONE);
	}

	@Test
	void walksAcrossFlatGround() {
		GridWorld world = flatWorld();
		PathResult result = solve(world, 0, 0, 0, Goal.exact(6, 0, 0), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertEquals(6, result.moves().size());
		assertTrue(result.moves().stream().allMatch(m -> m.type() == MoveType.WALK && !m.needsBreaks()));
	}

	@Test
	void avoidsHazardCompletely() {
		GridWorld world = flatWorld();
		// A one block wide safe corridor edged by lava on both sides, ending at lava.
		world.box(-1, -1, -1, 6, 3, 1, AIR);
		world.box(-6, 0, -1, 10, 2, 1, STONE);
		world.box(-6, 0, -3, 10, 2, -2, LAVA);
		world.box(-6, 0, 2, 10, 2, 3, LAVA);
		world.box(7, 0, -1, 7, 2, 1, LAVA);
		// Clear the corridor interior again above the floor.
		world.box(-6, 0, -1, 6, 2, 1, AIR);
		PathSearch.Options options = PathSearch.Options.defaults();
		PathResult result = solve(world, 0, 0, 0, Goal.exact(6, 0, 0), options);
		assertFalse(result.found(), "corridor ends at lava and edges are hazards");
	}

	@Test
	void walksASafeCorridorBesideLava() {
		GridWorld world = flatWorld();
		world.box(-1, 0, -1, 6, 2, 1, AIR);
		world.box(0, 0, 2, 6, 2, 4, LAVA);
		PathSearch.Options options = PathSearch.Options.defaults();
		PathResult result = solve(world, 0, 0, 0, Goal.exact(6, 0, 0), options);
		assertTrue(result.found(), result.reason());
		// Lava at z=2 touches z=1, so the path must keep to z=0 or z=-1.
		assertTrue(result.moves().stream().allMatch(m -> m.toZ() <= 0));
	}

	@Test
	void stepsUpAndDrops() {
		GridWorld world = flatWorld().box(3, 0, -5, 5, 0, 5, STONE);
		PathResult up = solve(world, 0, 0, 0, Goal.exact(4, 1, 0), PathSearch.Options.defaults());
		assertTrue(up.found(), up.reason());
		assertTrue(up.moves().stream().anyMatch(m -> m.type() == MoveType.ASCEND));

		GridWorld dropWorld = flatWorld().box(3, 0, -5, 5, 2, 5, STONE);
		PathResult down = solve(dropWorld, 4, 3, 0, Goal.exact(0, 0, 0), PathSearch.Options.defaults());
		assertTrue(down.found(), down.reason());
		assertTrue(down.moves().stream().anyMatch(m -> m.type() == MoveType.DESCEND && m.fall() == 3));
	}

	@Test
	void refusesFallsOverTheConfiguredLimit() {
		GridWorld world = new GridWorld();
		world.box(-2, -1, -2, 8, -1, 2, STONE);
		// High platform at y=4, destination 5 blocks lower.
		world.box(-2, 4, -2, 1, 4, 2, STONE);
		world.box(-2, 0, -3, 8, 0, 3, AIR);
		PathSearch.Options options = PathSearch.Options.defaults().withMining(true).withMaxNodes(50_000);
		PathResult result = solve(world, 0, 5, 0, Goal.exact(6, 0, 0), options);
		assertFalse(result.found());
	}

	@Test
	void fallsFromAnyHeightIntoWater() {
		GridWorld world = new GridWorld();
		// A cliff top at y=40 above a pool whose surface is at y=0 and bed at y=-3.
		world.box(0, 40, 0, 2, 40, 2, STONE);
		world.box(3, -3, 0, 8, -3, 2, STONE);
		world.box(3, -2, 0, 8, 0, 2, WATER);
		PathResult result = solve(world, 1, 41, 1, Goal.exact(5, 0, 1), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		PathMove fall = result.moves().stream().filter(m -> m.type() == MoveType.DESCEND)
				.findFirst().orElseThrow();
		assertEquals(41, fall.fall());
		assertEquals(0, fall.toY());
	}

	@Test
	void diagonalFallIntoWaterIgnoresSolidFallLimit() {
		GridWorld world = new GridWorld();
		world.box(0, 40, 0, 2, 40, 2, STONE);
		// The pool only touches the cliff diagonally; walls close the cardinal sides.
		world.box(3, -3, 3, 8, -3, 8, STONE);
		world.box(3, -2, 3, 8, 0, 8, WATER);
		world.box(3, 1, 0, 3, 40, 2, STONE);
		world.box(0, 1, 3, 2, 40, 3, STONE);
		PathResult result = solve(world, 2, 41, 2, Goal.exact(5, 0, 5), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		PathMove fall = result.moves().stream().filter(m -> m.type() == MoveType.DESCEND)
				.findFirst().orElseThrow();
		assertTrue(fall.isDiagonal());
		assertEquals(0, fall.toY());
	}

	@Test
	void minesThroughWallOnlyWhenAllowed() {
		GridWorld world = flatWorld();
		// Workroom: interior x in [-2, 2], z in [-2, 2], y in [0, 3].
		world.box(-3, 0, -3, 2, 4, 3, BEDROCK);
		world.box(-2, 0, -2, 2, 3, 2, AIR);
		// Stone wall closing the room on the +x side.
		world.box(3, 0, -3, 3, 4, 3, STONE);
		world.box(2, 0, -2, 2, 3, 2, AIR);

		PathSearch.Options mining = PathSearch.Options.defaults().withMining(true).withMaxNodes(50_000);
		PathResult tunnel = solve(world, 0, 0, 0, Goal.exact(6, 0, 0), mining);
		assertTrue(tunnel.found(), tunnel.reason());
		assertTrue(tunnel.moves().stream().anyMatch(PathMove::needsBreaks));

		PathSearch.Options noMining = PathSearch.Options.defaults().withMaxNodes(50_000);
		PathResult blocked = solve(world, 0, 0, 0, Goal.exact(6, 0, 0), noMining);
		assertFalse(blocked.found());
	}

	@Test
	void pillarsUpWithScaffold() {
		GridWorld world = flatWorld().box(4, 0, -4, 4, 5, 4, STONE);
		world.box(-1, 0, -1, 2, 6, 1, AIR);
		PathSearch.Options options = PathSearch.Options.defaults().withPillar(true).withMaxNodes(50_000);

		GridWorld withBlocks = world.scaffold(true);
		PathResult result = solve(withBlocks, 0, 0, 0, Goal.exact(0, 3, 0), options);
		assertTrue(result.found(), result.reason());
		assertEquals(3, result.moves().stream().filter(m -> m.type() == MoveType.PILLAR_UP).count());

		GridWorld withoutBlocks = world.scaffold(false);
		PathResult failed = solve(withoutBlocks, 0, 0, 0, Goal.exact(0, 3, 0), options);
		assertFalse(failed.found());
	}

	@Test
	void minesDownAShaft() {
		GridWorld world = new GridWorld();
		world.box(-4, -1, -4, 4, -1, 4, STONE);
		// Roof platform at y=6, with the player starting on top at feet y=7.
		world.box(-4, 6, -4, 4, 6, 4, STONE);
		// Bedrock ring around the central column, from the floor to the roof.
		world.box(-1, 0, -1, 1, 6, 1, BEDROCK);
		world.box(0, 0, 0, 0, 6, 0, STONE);
		world.box(0, 0, 0, 0, 0, 0, STONE);
		// The ring is solid, so the interior must be restored around the column.
		// Only the central column can be entered, from above.
		PathSearch.Options options = PathSearch.Options.defaults().withMining(true).withMaxNodes(50_000);
		PathResult result = solve(world, 0, 7, 0, Goal.exact(0, 1, 0), options);
		assertTrue(result.found(), result.reason());
		assertEquals(6, result.moves().stream().filter(m -> m.type() == MoveType.MINE_DOWN).count());
		assertTrue(result.moves().stream().allMatch(m -> m.type() == MoveType.MINE_DOWN && m.needsBreaks()));
	}

	@Test
	void doesNotPlanIntoUnloadedColumns() {
		GridWorld world = flatWorld().loadedMaxX(3);
		PathResult blocked = solve(world, 0, 0, 0, Goal.exact(6, 0, 0), PathSearch.Options.defaults());
		assertFalse(blocked.found());
		PathResult staged = solve(world, 0, 0, 0, Goal.exact(3, 0, 0), PathSearch.Options.defaults());
		assertTrue(staged.found(), staged.reason());
	}

	@Test
	void walksDiagonallyAcrossOpenGround() {
		GridWorld world = flatWorld();
		PathResult result = solve(world, 0, 0, 0, Goal.exact(4, 0, 4), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertEquals(4, result.moves().size());
		assertTrue(result.moves().stream().allMatch(m -> m.type() == MoveType.WALK && m.isDiagonal()));
	}

	@Test
	void doesNotCutDiagonallyAcrossAMissingCorner() {
		GridWorld world = flatWorld();
		// The corner cell beside the diagonal has no floor.
		world.set(1, -1, 0, AIR);
		PathResult result = solve(world, 0, 0, 0, Goal.exact(1, 0, 1), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertEquals(2, result.moves().size());
		assertTrue(result.moves().stream().noneMatch(PathMove::isDiagonal));
	}

	@Test
	void doesNotCutDiagonallyPastABlockedCorner() {
		GridWorld world = flatWorld();
		world.set(1, 0, 0, STONE).set(1, 1, 0, STONE);
		PathResult result = solve(world, 0, 0, 0, Goal.exact(1, 0, 1), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertEquals(2, result.moves().size());
		assertTrue(result.moves().stream().noneMatch(PathMove::isDiagonal));
	}

	@Test
	void doesNotStepUpFromUnderALowCeiling() {
		GridWorld world = flatWorld().box(3, 0, -2, 5, 0, 2, STONE);
		// A two block high gap over the natural jump-off cell (2, 0, 0):
		// feet and head fit, but the jump itself has no room to rise.
		world.set(2, 2, 0, STONE);
		PathResult result = solve(world, 0, 0, 0, Goal.exact(3, 1, 0), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertTrue(result.moves().stream().noneMatch(m ->
				m.type() == MoveType.ASCEND && m.fromX() == 2 && m.fromZ() == 0));
		// The plateau is still reachable by stepping up from open sky beside it.
		assertTrue(result.moves().stream().anyMatch(m -> m.type() == MoveType.ASCEND));
	}

	@Test
	void refusesToJumpOntoAPillarFromUnderALowCeiling() {
		GridWorld world = flatWorld();
		// A single block pillar at (2, 0, 2), with a two block high gap over
		// every neighbour: the body fits beside the pillar but cannot jump.
		world.set(2, 0, 2, STONE);
		world.box(1, 2, 1, 3, 2, 3, STONE);
		world.set(2, 2, 2, AIR);
		PathResult result = solve(world, 0, 0, 0, Goal.exact(2, 1, 2), PathSearch.Options.defaults());
		assertFalse(result.found(), "a jump under a two block gap cannot reach the pillar");
	}

	@Test
	void expandsFewNodesOnALongDiagonalTrip() {
		GridWorld world = flatWorld();
		PathResult result = solve(world, 0, 0, 0, Goal.exact(20, 0, 20), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertEquals(20, result.moves().size());
		assertTrue(result.moves().stream().allMatch(m -> m.type() == MoveType.WALK && m.isDiagonal()));
		assertTrue(result.expandedNodes() < 200, "expanded " + result.expandedNodes());
	}

	@Test
	void detoursAroundATwoBlockGap() {
		GridWorld world = flatWorld();
		// Two missing floor columns straight ahead, with solid ground around them.
		world.box(3, -4, -1, 4, -1, 1, AIR);
		PathResult result = solve(world, 0, 0, 0, Goal.exact(7, 0, 0), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertTrue(result.moves().stream().allMatch(m -> m.toY() == 0));
		assertTrue(result.moves().stream().noneMatch(m ->
				m.toX() >= 3 && m.toX() <= 4 && m.toZ() >= -1 && m.toZ() <= 1));
		assertTrue(result.moves().size() <= 10, "moves " + result.moves().size());
		assertTrue(result.expandedNodes() < 300, "expanded " + result.expandedNodes());
	}

	@Test
	void crossesWaterDirectlyInsteadOfDetouring() {
		GridWorld world = flatWorld();
		// A one block deep river running across the whole loaded area.
		world.box(2, -2, -20, 4, -2, 20, STONE);
		world.box(2, -1, -20, 4, -1, 20, WATER);
		PathResult result = solve(world, 0, 0, 0, Goal.exact(6, 0, 0), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertTrue(result.moves().stream().anyMatch(m -> m.toX() >= 2 && m.toX() <= 4 && m.toY() == -1));
		assertTrue(result.moves().stream().noneMatch(m -> m.toZ() != 0));
		assertTrue(result.expandedNodes() < 100, "expanded " + result.expandedNodes());
	}

	@Test
	void swimsAcrossDeepWaterAtTheSurface() {
		GridWorld world = flatWorld();
		// A two block deep river: water surface at y=-1, bed at y=-3.
		world.box(2, -2, -20, 4, -1, 20, AIR);
		world.box(2, -3, -20, 4, -3, 20, STONE);
		world.box(2, -2, -20, 4, -1, 20, WATER);
		PathResult result = solve(world, 0, 0, 0, Goal.exact(6, 0, 0), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertTrue(result.moves().stream().anyMatch(m -> m.toX() >= 2 && m.toX() <= 4 && m.toY() == -1 && m.toZ() == 0));
		assertTrue(result.moves().stream().noneMatch(m -> m.toY() < -1));
		assertTrue(result.expandedNodes() < 150, "expanded " + result.expandedNodes());
	}

	@Test
	void progressGoalDetoursAroundAGap() {
		GridWorld world = flatWorld();
		world.box(3, -4, -1, 4, -1, 1, AIR);
		PathResult result = solve(world, 0, 0, 0, Goal.horizontalWithin(20, 0, 15.0),
				PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertTrue(result.moves().stream().noneMatch(m ->
				m.toX() >= 3 && m.toX() <= 4 && m.toZ() >= -1 && m.toZ() <= 1));
		assertTrue(result.moves().size() <= 10, "moves " + result.moves().size());
		assertTrue(result.expandedNodes() < 300, "expanded " + result.expandedNodes());
	}

	@Test
	void liftsASubmergedWaterStartToTheSurface() {
		GridWorld world = flatWorld();
		// A two block deep channel with the water surface at y=-1 and the bed at y=-3.
		world.box(1, -1, -20, 3, -1, 20, AIR);
		world.box(1, -3, -20, 3, -3, 20, STONE);
		world.box(1, -2, -20, 3, -1, 20, WATER);
		PathResult result = solve(world, 2, -2, 0, Goal.exact(6, 0, 0), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertEquals(-1, result.moves().get(0).fromY());
		assertTrue(result.moves().stream().anyMatch(m -> m.type() == MoveType.ASCEND && m.toY() == 0));
	}

	@Test
	void doesNotStepUpOntoARaisedGroundCoverCell() {
		// A dirt path sitting on a full block raises the step to almost two
		// blocks: same cell model as a normal step, but out of jump reach.
		GridWorld world = flatWorld();
		world.box(-1, 0, -1, 6, 3, -1, STONE);
		world.box(-1, 0, 1, 6, 3, 1, STONE);
		world.set(3, 0, 0, STONE);
		world.set(3, 1, 0, GROUND);
		PathResult result = solve(world, 0, 0, 0, Goal.exact(3, 1, 0), PathSearch.Options.defaults());
		assertFalse(result.found(), "a 1.94 block rise must not be planned as a step-up");
	}

	@Test
	void walksAcrossGroundCoverAtTheSameLevel() {
		GridWorld world = flatWorld();
		world.box(-1, 0, -1, 6, 3, -1, STONE);
		world.box(-1, 0, 1, 6, 3, 1, STONE);
		world.set(3, 0, 0, GROUND);
		PathResult result = solve(world, 0, 0, 0, Goal.exact(5, 0, 0), PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertTrue(result.moves().stream().anyMatch(m -> m.toX() == 3 && m.toY() == 0
				&& m.type() == MoveType.WALK && !m.needsBreaks()));
	}

	@Test
	void stepsUpOntoALowCoverButNotASlab() {
		GridWorld low = flatWorld();
		low.box(-1, 0, -1, 6, 3, -1, STONE);
		low.box(-1, 0, 1, 6, 3, 1, STONE);
		low.set(3, 0, 0, STONE);
		low.set(3, 1, 0, SNOW);
		PathResult snow = solve(low, 0, 0, 0, Goal.exact(3, 1, 0), PathSearch.Options.defaults());
		assertTrue(snow.found(), snow.reason());
		assertTrue(snow.moves().stream().anyMatch(m -> m.type() == MoveType.ASCEND && m.toY() == 1));

		GridWorld tall = flatWorld();
		tall.box(-1, 0, -1, 6, 3, -1, STONE);
		tall.box(-1, 0, 1, 6, 3, 1, STONE);
		tall.set(3, 0, 0, STONE);
		tall.set(3, 1, 0, SLAB);
		PathResult slab = solve(tall, 0, 0, 0, Goal.exact(3, 1, 0), PathSearch.Options.defaults());
		assertFalse(slab.found(), "stepping from 0 onto a 0.5 slab in the next cell is a 1.5 rise");
	}

	@Test
	void progressGoalStopsAfterMakingAdvance() {
		GridWorld world = flatWorld();
		PathResult result = solve(world, 0, 0, 0, Goal.horizontalWithin(20, 0, 16.0),
				PathSearch.Options.defaults());
		assertTrue(result.found(), result.reason());
		assertTrue(result.moves().size() <= 5, "moves " + result.moves().size());
		assertTrue(result.expandedNodes() < 50, "expanded " + result.expandedNodes());
	}
}
