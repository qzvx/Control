package dev.control.core.path;

/**
 * Read-only view of the world used by the planner. Implementations are called
 * from the client thread with small expansion budgets per tick.
 */
public interface PathWorld {
	int minY();

	int maxY();

	/** No collision and not a hazard: a player body can occupy it. Water counts as passable. */
	boolean isPassable(int x, int y, int z);

	/** A full block top that can be stood on. Water is not a support block. */
	boolean isSupport(int x, int y, int z);

	/** True for ordinary water, which the player can wade through or swim across. */
	default boolean isWater(int x, int y, int z) {
		return false;
	}

	/**
	 * Height of a walk-over collision shape inside a passable feet cell:
	 * {@code 0} for air, plants and water, {@code 0.9375} for farmland or a
	 * dirt path on the floor, {@code 0.5} for a bottom slab, and so on. This
	 * is how much higher the player's feet end up when standing in the cell.
	 */
	default double floorOffset(int x, int y, int z) {
		return 0.0;
	}

	/**
	 * True when the feet cell at this position is open and the player can rest
	 * there: either standing on a solid block or swimming at the water surface.
	 */
	default boolean isStandingSpot(int x, int y, int z) {
		if (!isPassable(x, y, z) || !isPassable(x, y + 1, z)) {
			return false;
		}
		if (isWater(x, y, z)) {
			return !isWater(x, y + 1, z)
					&& (isSupport(x, y - 1, z) || isWater(x, y - 1, z))
					&& !isDangerous(x, y - 1, z);
		}
		return isSupport(x, y - 1, z) && !isDangerous(x, y - 1, z);
	}

	/** Blocks or fluids that must not be stood in, touched, or broken into. */
	boolean isDangerous(int x, int y, int z);

	/** True when the block can be mined by the player in survival. */
	boolean isBreakable(int x, int y, int z);

	/** Effort to break the block, expressed in walking-block units. */
	double breakCost(int x, int y, int z);

	/** True while the world data at this column is available. */
	default boolean isLoaded(int x, int z) {
		return true;
	}

	/** True when the inventory currently holds a solid block for pillaring. */
	default boolean hasScaffold() {
		return false;
	}
}
