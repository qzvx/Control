package dev.control.client;

import dev.control.core.human.InteractionGate;
import java.util.List;
import java.util.Set;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CakeBlock;
import net.minecraft.world.level.block.CandleCakeBlock;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.JukeboxBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;

/**
 * Places one block into a target cell by clicking a sampled point on a sturdy
 * neighbour face. The scaffold block is selected first, then the cursor has to
 * rest on the support face through the dwell gate before the use packet fires.
 */
public final class PlacementAction {
	public enum Status { RUNNING, DONE, FAILED }

	private record Support(BlockPos pos, AimPoints.FaceAim aim) {
	}

	/** Full blocks that open a menu or trigger an action when right-clicked. */
	private static final Set<Block> INTERACTIVE = Set.of(
			Blocks.CRAFTING_TABLE, Blocks.COMPOSTER, Blocks.LOOM, Blocks.CARTOGRAPHY_TABLE,
			Blocks.SMITHING_TABLE, Blocks.STONECUTTER, Blocks.GRINDSTONE, Blocks.FLETCHING_TABLE,
			Blocks.ENCHANTING_TABLE, Blocks.ENDER_CHEST, Blocks.BEACON, Blocks.CHISELED_BOOKSHELF);

	private final BlockPos placePos;
	private final InteractionGate gate = new InteractionGate();

	private Support support;
	private int toolWait;
	private int pauseTicks;
	private int settleTicks;
	private int attempts;
	private String failure;

	public PlacementAction(BlockPos placePos) {
		this.placePos = placePos;
	}

	public String failure() {
		return this.failure;
	}

	public Status tick(TaskContext ctx) {
		ClientLevel level = ctx.level();
		LocalPlayer player = ctx.player();
		if (isPlaced(level, this.placePos)) {
			return Status.DONE;
		}
		BlockState current = level.getBlockState(this.placePos);
		boolean fluid = !current.getFluidState().isEmpty();
		if (!current.isAir() && !current.canBeReplaced() && !fluid) {
			this.failure = "target cell " + format(this.placePos) + " is occupied";
			return Status.FAILED;
		}
		if (fluid && current.getFluidState().getType().isSame(Fluids.LAVA)) {
			this.failure = "target cell " + format(this.placePos) + " contains lava";
			return Status.FAILED;
		}
		if (overlapsPlayer(player, this.placePos)) {
			this.failure = "placement cell " + format(this.placePos) + " overlaps the player";
			return Status.FAILED;
		}

		if (this.pauseTicks > 0) {
			this.pauseTicks--;
			return Status.RUNNING;
		}
		if (this.settleTicks > 0) {
			this.settleTicks--;
			if (this.settleTicks == 0) {
				if (isPlaced(level, this.placePos)) {
					return Status.DONE;
				}
				this.attempts++;
				if (this.attempts >= 6) {
					this.failure = "placement at " + format(this.placePos) + " did not register";
					return Status.FAILED;
				}
				this.support = null;
				this.gate.disarm();
				this.pauseTicks = ctx.timing.retryPauseTicks();
			}
			return Status.RUNNING;
		}

		if (this.toolWait > 0) {
			this.toolWait--;
			return Status.RUNNING;
		}
		int slot = InventoryUtil.findScaffoldSlot(player, level);
		if (slot < 0) {
			this.failure = "no full building block in the hotbar";
			return Status.FAILED;
		}
		if (slot != player.getInventory().getSelectedSlot()) {
			InventoryUtil.select(player, slot);
			this.toolWait = ctx.timing.toolSwapTicks();
			return Status.RUNNING;
		}

		if (this.support == null) {
			this.support = sampleSupport(ctx);
			if (this.support == null) {
				this.failure = "no usable support face for " + format(this.placePos);
				return Status.FAILED;
			}
			this.gate.arm(ctx.timing.dwellTicks());
		}

		ctx.aim.request(this.support.aim.yaw(), this.support.aim.pitch());
		BlockHitResult hit = InteractionUtil.viewHit(level, player);
		boolean onFace = InteractionUtil.hitsFace(hit, this.support.pos, this.support.aim.face());
		if (this.gate.tick(onFace, ctx.aim.isQuiet())) {
			InteractionUtil.useOn(ctx, hit);
			this.settleTicks = Math.max(2, ctx.timing.placePauseTicks());
		}
		return Status.RUNNING;
	}

	public void cancel(TaskContext ctx) {
		this.gate.disarm();
		this.support = null;
		this.settleTicks = 0;
		this.pauseTicks = 0;
	}

	private Support sampleSupport(TaskContext ctx) {
		List<Direction> offsets = List.of(
				Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST, Direction.UP);
		ClientLevel level = ctx.level();
		LocalPlayer player = ctx.player();
		double reach = InteractionUtil.reach(player);
		for (Direction offset : offsets) {
			BlockPos supportPos = this.placePos.relative(offset);
			Direction face = offset.getOpposite();
			if (!InteractionUtil.isUsableSupport(level, supportPos, face)) {
				continue;
			}
			if (!isSafeSupport(level, supportPos)) {
				continue;
			}
			AimPoints.FaceAim aim = AimPoints.sampleFace(level, player, supportPos, face, ctx.timing, reach);
			if (aim != null) {
				return new Support(supportPos, aim);
			}
		}
		return null;
	}

	private static boolean isPlaced(ClientLevel level, BlockPos pos) {
		BlockState state = level.getBlockState(pos);
		return !state.isAir() && state.getFluidState().isEmpty() && state.isCollisionShapeFullBlock(level, pos);
	}

	private static boolean isSafeSupport(ClientLevel level, BlockPos pos) {
		BlockState state = level.getBlockState(pos);
		Block block = state.getBlock();
		if (block instanceof EntityBlock) {
			return false;
		}
		if (state.is(BlockTags.DOORS) || state.is(BlockTags.TRAPDOORS) || state.is(BlockTags.BUTTONS)
				|| state.is(BlockTags.FENCE_GATES) || state.is(BlockTags.BEDS) || state.is(BlockTags.CANDLES)
				|| state.is(BlockTags.ANVIL)) {
			return false;
		}
		if (block instanceof LeverBlock || block instanceof NoteBlock || block instanceof JukeboxBlock
				|| block instanceof CakeBlock || block instanceof CandleCakeBlock || block instanceof FlowerPotBlock
				|| block instanceof RespawnAnchorBlock) {
			return false;
		}
		return !INTERACTIVE.contains(block);
	}

	private static boolean overlapsPlayer(LocalPlayer player, BlockPos pos) {
		AABB cell = new AABB(pos.getX(), pos.getY(), pos.getZ(), pos.getX() + 1.0, pos.getY() + 1.0, pos.getZ() + 1.0);
		return player.getBoundingBox().intersects(cell);
	}

	private static String format(BlockPos pos) {
		return pos.getX() + " " + pos.getY() + " " + pos.getZ();
	}
}
