package dev.control.core.path;

/**
 * Read-only view of the world used by the planner. Implementations are called
 * from the client thread with small expansion budgets per tick.
 */
public interface PathWorld {
	int minY();

	int maxY();

	/** No collision and not a fluid or hazard: a player body can occupy it. */
	boolean isPassable(int x, int y, int z);

	/** A full block top that can be stood on. */
	boolean isSupport(int x, int y, int z);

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
