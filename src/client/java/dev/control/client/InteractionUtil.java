package dev.control.client;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Raycast helpers that read the current camera rotation directly. */
public final class InteractionUtil {
	private InteractionUtil() {
	}

	/** Block reach with a small margin so the server's check always passes. */
	public static double reach(LocalPlayer player) {
		return Math.max(1.5, player.blockInteractionRange() - 0.12);
	}

	/** Raycast along the player's actual view vector. */
	public static BlockHitResult viewHit(Level level, LocalPlayer player) {
		Vec3 eye = player.getEyePosition();
		Vec3 end = eye.add(player.getViewVector(1.0f).scale(reach(player) + 0.5));
		return level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
	}

	/** Raycast from the eye to a point, returning what the crosshair would hit. */
	public static BlockHitResult raycastTo(Level level, LocalPlayer player, Vec3 target) {
		Vec3 eye = player.getEyePosition();
		return level.clip(new ClipContext(eye, target, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
	}

	public static boolean hitsBlock(BlockHitResult hit, BlockPos pos) {
		return hit != null && hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos);
	}

	public static boolean hitsFace(BlockHitResult hit, BlockPos pos, Direction face) {
		return hitsBlock(hit, pos) && hit.getDirection() == face;
	}

	/** True when a block face can be clicked to place a block against it. */
	public static boolean isUsableSupport(Level level, BlockPos supportPos, Direction face) {
		BlockState state = level.getBlockState(supportPos);
		if (state.isAir() || !state.getFluidState().isEmpty()) {
			return false;
		}
		return state.isFaceSturdy(level, supportPos, face);
	}

	/** Calls useItemOn and mirrors vanilla swing and item-use feedback. */
	public static InteractionResult useOn(TaskContext ctx, BlockHitResult hit) {
		LocalPlayer player = ctx.player();
		ItemStack held = player.getMainHandItem();
		int oldCount = held.getCount();
		InteractionResult result = ctx.mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
		if (result instanceof InteractionResult.Success success) {
			if (success.swingSource() == InteractionResult.SwingSource.PREDICTED) {
				player.swing(InteractionHand.MAIN_HAND, held.getInteractAnimation(), false);
				if (!held.isEmpty() && (held.getCount() != oldCount || player.hasInfiniteMaterials())) {
					player.itemUsed(InteractionHand.MAIN_HAND);
				}
			}
		}
		return result;
	}
}
