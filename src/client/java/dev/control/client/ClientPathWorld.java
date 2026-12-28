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

/** Read-only world view for the planner, backed by the live client level. */
public final class ClientPathWorld implements PathWorld {
	private static final Set<Block> HAZARDS = Set.of(
			Blocks.FIRE, Blocks.SOUL_FIRE, Blocks.MAGMA_BLOCK, Blocks.CACTUS, Blocks.SWEET_BERRY_BUSH,
			Blocks.POWDER_SNOW, Blocks.CAMPFIRE, Blocks.SOUL_CAMPFIRE, Blocks.WITHER_ROSE,
			Blocks.POINTED_DRIPSTONE, Blocks.LAVA_CAULDRON);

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
		if (!fluid.isEmpty()) {
			// Water is traversable. Waterlogged solids keep their collision shape
			// and stay blocked, while plain water columns are open.
			return fluid.getType().isSame(Fluids.WATER)
					&& state.getCollisionShape(this.level, new BlockPos(x, y, z)).isEmpty();
		}
		return state.getCollisionShape(this.level, new BlockPos(x, y, z)).isEmpty();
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
		return state.isCollisionShapeFullBlock(this.level, new BlockPos(x, y, z));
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
