package dev.control.client;

import dev.control.core.path.PathWorld;
import java.util.Set;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Read-only world view for the planner, backed by the live client level. */
public final class ClientPathWorld implements PathWorld {
	private static final Set<Block> HAZARDS = Set.of(
			Blocks.FIRE, Blocks.SOUL_FIRE, Blocks.MAGMA_BLOCK, Blocks.CACTUS, Blocks.SWEET_BERRY_BUSH,
			Blocks.POWDER_SNOW, Blocks.CAMPFIRE, Blocks.SOUL_CAMPFIRE, Blocks.WITHER_ROSE,
			Blocks.POINTED_DRIPSTONE, Blocks.LAVA_CAULDRON);
	/**
	 * Flush ground blocks a player walks over without jumping. Their collision
	 * top sits a fraction below a full block, so the player's feet cell is the
	 * block's own cell and the planner treats that cell as walkable.
	 */
	private static final Set<Block> GROUND_COVER = Set.of(
			Blocks.FARMLAND, Blocks.DIRT_PATH, Blocks.SOUL_SAND, Blocks.MUD);
	/** Tallest collision top the player auto-steps onto without a jump. */
	private static final double AUTO_STEP_TOP = 0.601;
	/** Collision top at or above this counts as a floor for the cell above. */
	private static final double FLUSH_TOP = 0.99;
	/** Horizontal footprint a walk-over block must cover. */
	private static final double MIN_FOOTPRINT = 0.8;

	private final ClientLevel level;
	private final LocalPlayer player;

	public ClientPathWorld(ClientLevel level, LocalPlayer player) {
		this.level = level;
		this.player = player;
	}

	@Override
	public int minY() {
		return this.level.getMinY();
	}

	@Override
	public int maxY() {
		return this.level.getMaxY();
	}

	@Override
	public boolean isLoaded(int x, int z) {
		return this.level.getChunkSource().hasChunk(
				SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z));
	}

	private BlockState state(int x, int y, int z) {
		if (y < this.level.getMinY() || y > this.level.getMaxY()) {
			return Blocks.AIR.defaultBlockState();
		}
		return this.level.getBlockState(new BlockPos(x, y, z));
	}

	@Override
	public boolean isPassable(int x, int y, int z) {
		if (!isLoaded(x, z)) {
			return false;
		}
		BlockState state = state(x, y, z);
		if (state.isAir()) {
			return true;
		}
		if (isDangerousState(state)) {
			return false;
		}
		if (state.is(Blocks.COBWEB) || state.is(Blocks.SCAFFOLDING)) {
			return false;
		}
		FluidState fluid = state.getFluidState();
		VoxelShape shape = state.getCollisionShape(this.level, new BlockPos(x, y, z));
		if (!fluid.isEmpty()) {
			// Water is traversable. Waterlogged solids keep their collision shape
			// and stay blocked, while plain water columns are open.
			return fluid.getType().isSame(Fluids.WATER) && shape.isEmpty();
		}
		if (shape.isEmpty()) {
			return true;
		}
		// Low blocks the player steps straight over: bottom slabs, beds, carpets,
		// low snow layers and flush ground blocks such as farmland and paths.
		// Their cell is the cell the player's feet occupy while walking over them.
		AABB box = shape.bounds();
		if (box.minY > 0.05) {
			return false;
		}
		if (box.maxX - box.minX < MIN_FOOTPRINT || box.maxZ - box.minZ < MIN_FOOTPRINT) {
			return false;
		}
		if (box.maxY <= AUTO_STEP_TOP) {
			return true;
		}
		return GROUND_COVER.contains(state.getBlock());
	}

	@Override
	public double floorOffset(int x, int y, int z) {
		if (y < this.level.getMinY() || y > this.level.getMaxY() || !isLoaded(x, z)) {
			return 0.0;
		}
		if (!isPassable(x, y, z)) {
			return 0.0;
		}
		BlockState state = state(x, y, z);
		if (state.isAir() || !state.getFluidState().isEmpty()) {
			return 0.0;
		}
		VoxelShape shape = state.getCollisionShape(this.level, new BlockPos(x, y, z));
		if (shape.isEmpty()) {
			return 0.0;
		}
		AABB box = shape.bounds();
		if (box.minY > 0.05) {
			return 0.0;
		}
		return Math.max(0.0, Math.min(1.0, box.maxY));
	}

	@Override
	public boolean isSupport(int x, int y, int z) {
		if (!isLoaded(x, z)) {
			return false;
		}
		BlockState state = state(x, y, z);
		if (state.isAir() || isDangerousState(state) || !state.getFluidState().isEmpty()) {
			return false;
		}
		// A floor is any non-fluid block whose collision reaches the top of its
		// cell: full blocks, top slabs, stairs and similar. Flush ground blocks
		// that sit slightly below the top are walked on in their own cell
		// instead, so they do not support a cell above them.
		VoxelShape shape = state.getCollisionShape(this.level, new BlockPos(x, y, z));
		if (shape.isEmpty()) {
			return false;
		}
		AABB box = shape.bounds();
		return box.maxY >= FLUSH_TOP && box.maxY <= 1.01;
	}

	@Override
	public boolean isWater(int x, int y, int z) {
		if (!isLoaded(x, z)) {
			return false;
		}
		BlockState state = state(x, y, z);
		FluidState fluid = state.getFluidState();
		return !fluid.isEmpty()
				&& fluid.getType().isSame(Fluids.WATER)
				&& state.getCollisionShape(this.level, new BlockPos(x, y, z)).isEmpty();
	}

	@Override
	public boolean isDangerous(int x, int y, int z) {
		if (!isLoaded(x, z)) {
			// Unknown columns are not hazards; the planner simply cannot enter
			// or stand on them, so an unloaded neighbor never leaks in as air.
			return false;
		}
		BlockState state = state(x, y, z);
		if (state.isAir()) {
			return false;
		}
		return isDangerousState(state);
	}

	private static boolean isDangerousState(BlockState state) {
		if (HAZARDS.contains(state.getBlock())) {
			return true;
		}
		FluidState fluid = state.getFluidState();
		return !fluid.isEmpty() && fluid.getType().isSame(Fluids.LAVA);
	}

	@Override
	public boolean isBreakable(int x, int y, int z) {
		if (y <= this.level.getMinY() || y > this.level.getMaxY() || !isLoaded(x, z)) {
			return false;
		}
		BlockState state = state(x, y, z);
		if (state.isAir() || !state.getFluidState().isEmpty()) {
			return false;
		}
		if (state.is(BlockTags.WITHER_IMMUNE)) {
			return false;
		}
		float hardness = state.getDestroySpeed(this.level, new BlockPos(x, y, z));
		return hardness >= 0.0f;
	}

	@Override
	public double breakCost(int x, int y, int z) {
		if (!isLoaded(x, z)) {
			return 1000.0;
		}
		BlockPos pos = new BlockPos(x, y, z);
		BlockState state = this.level.getBlockState(pos);
		float hardness = state.getDestroySpeed(this.level, pos);
		if (hardness < 0.0f) {
			return 1000.0;
		}
		double best = InventoryUtil.breakTicks(ItemStack.EMPTY, state, hardness);
		for (int slot = 0; slot < 9; slot++) {
			ItemStack stack = this.player.getInventory().getItem(slot);
			if (!stack.isEmpty()) {
				best = Math.min(best, InventoryUtil.breakTicks(stack, state, hardness));
			}
		}
		if (!Double.isFinite(best)) {
			return 1000.0;
		}
		// Five ticks of walking per block, plus overhead for aiming and swapping.
		return Math.min(60.0, 0.6 + best / 5.0);
	}

	@Override
	public boolean hasScaffold() {
		for (int slot = 0; slot < 9; slot++) {
			ItemStack stack = this.player.getInventory().getItem(slot);
			if (InventoryUtil.isScaffold(stack, this.level)) {
				return true;
			}
		}
		return false;
	}
}
