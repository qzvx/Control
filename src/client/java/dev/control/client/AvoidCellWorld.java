package dev.control.client;

import dev.control.core.path.PathWorld;
import net.minecraft.core.BlockPos;

/**
 * Wraps a planner world so one cell cannot be entered. Used while placing a
 * block: the target cell itself is where the new block goes, so the approach
 * route may walk beside or above it but never through it.
 */
final class AvoidCellWorld implements PathWorld {
	private final PathWorld delegate;
	private final int blockedX;
	private final int blockedY;
	private final int blockedZ;

	AvoidCellWorld(PathWorld delegate, BlockPos blocked) {
		this(delegate, blocked.getX(), blocked.getY(), blocked.getZ());
	}

	AvoidCellWorld(PathWorld delegate, int blockedX, int blockedY, int blockedZ) {
		this.delegate = delegate;
		this.blockedX = blockedX;
		this.blockedY = blockedY;
		this.blockedZ = blockedZ;
	}

	private boolean blocked(int x, int y, int z) {
		return x == this.blockedX && y == this.blockedY && z == this.blockedZ;
	}

	@Override
	public int minY() {
		return this.delegate.minY();
	}

	@Override
	public int maxY() {
		return this.delegate.maxY();
	}

	@Override
	public boolean isPassable(int x, int y, int z) {
		if (blocked(x, y, z)) {
			return false;
		}
		return this.delegate.isPassable(x, y, z);
	}

	@Override
	public boolean isSupport(int x, int y, int z) {
		return this.delegate.isSupport(x, y, z);
	}

	@Override
	public boolean isWater(int x, int y, int z) {
		return this.delegate.isWater(x, y, z);
	}

	@Override
	public double floorOffset(int x, int y, int z) {
		return this.delegate.floorOffset(x, y, z);
	}

	@Override
	public boolean isDangerous(int x, int y, int z) {
		return this.delegate.isDangerous(x, y, z);
	}

	@Override
	public boolean isBreakable(int x, int y, int z) {
		return this.delegate.isBreakable(x, y, z);
	}

	@Override
	public double breakCost(int x, int y, int z) {
		return this.delegate.breakCost(x, y, z);
	}

	@Override
	public boolean isLoaded(int x, int z) {
		return this.delegate.isLoaded(x, z);
	}

	@Override
	public boolean hasScaffold() {
		return this.delegate.hasScaffold();
	}
}
