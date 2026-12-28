package dev.control.client;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Hotbar lookups for tools and scaffold blocks. */
public final class InventoryUtil {
	private static final int HOTBAR_SIZE = 9;

	private InventoryUtil() {
	}

	/** Hotbar slot with the fastest break time; stays on the current slot if close enough. */
	public static int bestToolSlot(LocalPlayer player, Level level, BlockState state, int x, int y, int z) {
		float hardness = state.getDestroySpeed(level, new net.minecraft.core.BlockPos(x, y, z));
		if (hardness < 0.0f) {
			return -1;
		}
		int current = player.getInventory().getSelectedSlot();
		double best = breakTicks(player.getInventory().getItem(current), state, hardness);
		int bestSlot = current;
		for (int slot = 0; slot < HOTBAR_SIZE; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			double ticks = breakTicks(stack, state, hardness);
			if (ticks < best * 0.9 - 1.0e-6) {
				best = ticks;
				bestSlot = slot;
			}
		}
		return bestSlot;
	}

	/** Estimated ticks to break one block with the given stack. */
	public static double breakTicks(ItemStack stack, BlockState state, float hardness) {
		if (hardness < 0.0f) {
			return Double.POSITIVE_INFINITY;
		}
		if (hardness == 0.0f) {
			return 1.0;
		}
		float speed = stack.isEmpty() ? 1.0f : stack.getDestroySpeed(state);
		if (speed <= 0.0f) {
			return Double.POSITIVE_INFINITY;
		}
		boolean correct = !stack.isEmpty() && stack.isCorrectToolForDrops(state);
		int divisor = correct ? 30 : 100;
		return hardness * divisor / speed;
	}

	/** First hotbar slot holding a plain full block suitable for pillaring, or -1. */
	public static int findScaffoldSlot(LocalPlayer player, Level level) {
		int current = player.getInventory().getSelectedSlot();
		int bestSlot = -1;
		int bestCount = -1;
		if (isScaffold(player.getInventory().getItem(current), level)) {
			return current;
		}
		for (int slot = 0; slot < HOTBAR_SIZE; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (isScaffold(stack, level) && stack.getCount() > bestCount) {
				bestCount = stack.getCount();
				bestSlot = slot;
			}
		}
		return bestSlot;
	}

	public static boolean isScaffold(ItemStack stack, Level level) {
		if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem blockItem)) {
			return false;
		}
		Block block = blockItem.getBlock();
		if (block instanceof EntityBlock) {
			return false;
		}
		if (block == Blocks.TNT || block == Blocks.SCAFFOLDING || block == Blocks.POWDER_SNOW
				|| block == Blocks.SLIME_BLOCK || block == Blocks.HONEY_BLOCK) {
			return false;
		}
		BlockState state = block.defaultBlockState();
		return state.isCollisionShapeFullBlock(level, net.minecraft.core.BlockPos.ZERO);
	}

	public static void select(LocalPlayer player, int slot) {
		if (slot >= 0 && slot < HOTBAR_SIZE && player.getInventory().getSelectedSlot() != slot) {
			player.getInventory().setSelectedSlot(slot);
		}
	}
}
