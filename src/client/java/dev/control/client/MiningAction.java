package dev.control.client;

import dev.control.core.human.InteractionGate;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

/**
 * Breaks one block position: picks the best hotbar tool, waits out a tool
 * swap, aims at a sampled point on a visible face until the dwell gate opens,
 * then holds the vanilla attack key while the crosshair stays on the block.
 * Block breaking runs through the ordinary keybind path, so start, continue,
 * swing, and abort packets keep their vanilla order.
 */
public final class MiningAction {
	public enum Status { RUNNING, DONE, FAILED }

	private final BlockPos target;
	private final InteractionGate gate = new InteractionGate();
	private AimPoints.FaceAim sample;
	private boolean started;
	private int toolWait;
	private int holdTicks;
	private int holdLimit;
	private String failure;

	public MiningAction(BlockPos target) {
		this.target = target;
	}

	public BlockPos target() {
		return this.target;
	}

	public String failure() {
		return this.failure;
	}

	public Status tick(TaskContext ctx) {
		ClientLevel level = ctx.level();
		LocalPlayer player = ctx.player();
		BlockState state = level.getBlockState(this.target);
		if (state.isAir()) {
			this.started = false;
			return Status.DONE;
		}
		if (!state.getFluidState().isEmpty() || state.is(BlockTags.WITHER_IMMUNE)
				|| state.getDestroySpeed(level, this.target) < 0.0f) {
			cancel(ctx);
			this.failure = "block at " + format(this.target) + " is no longer breakable";
			return Status.FAILED;
		}

		if (!this.started) {
			if (this.toolWait > 0) {
				this.toolWait--;
				return Status.RUNNING;
			}
			int toolSlot = InventoryUtil.bestToolSlot(player, level, state,
					this.target.getX(), this.target.getY(), this.target.getZ());
			if (toolSlot < 0) {
				this.failure = "no tool can break " + format(this.target);
				return Status.FAILED;
			}
			if (toolSlot != player.getInventory().getSelectedSlot()) {
				InventoryUtil.select(player, toolSlot);
				this.toolWait = ctx.timing.toolSwapTicks();
				return Status.RUNNING;
			}
			if (this.sample == null) {
				this.sample = AimPoints.sampleBlock(level, player, this.target, ctx.timing, InteractionUtil.reach(player));
				if (this.sample == null) {
					this.failure = "no visible face on " + format(this.target);
					return Status.FAILED;
				}
				this.gate.arm(ctx.timing.dwellTicks());
			}
			ctx.aim.request(this.sample.yaw(), this.sample.pitch());
			BlockHitResult hit = InteractionUtil.viewHit(level, player);
			boolean onTarget = InteractionUtil.hitsBlock(hit, this.target);
			if (this.gate.tick(onTarget, ctx.aim.isQuiet())) {
				double expected = InventoryUtil.breakTicks(player.getMainHandItem(), state,
						state.getDestroySpeed(level, this.target));
				this.holdLimit = (int) Math.min(1200.0, Math.max(80.0, expected * 2.5 + 60.0));
				this.holdTicks = 0;
				this.started = true;
				this.gate.disarm();
			}
			return Status.RUNNING;
		}

		// Started: keep the sampled aim point and hold attack only while the
		// crosshair is still on the target block and the window can take input.
		ctx.aim.request(this.sample.yaw(), this.sample.pitch());
		BlockHitResult hit = InteractionUtil.viewHit(level, player);
		if (InteractionUtil.hitsBlock(hit, this.target) && ctx.mc.mouseHandler.isMouseGrabbed()) {
			ctx.keys.attack(true);
			this.holdTicks++;
			if (this.holdTicks > this.holdLimit) {
				this.started = false;
				this.sample = null;
				this.failure = "block at " + format(this.target) + " did not break";
				return Status.FAILED;
			}
		} else {
			// The vanilla keybind path aborts the break when the key is up next
			// tick, so go back to aiming and dwell again.
			this.started = false;
			this.sample = null;
			this.gate.disarm();
		}
		return Status.RUNNING;
	}

	public void cancel(TaskContext ctx) {
		this.started = false;
		this.gate.disarm();
	}

	private static String format(BlockPos pos) {
		return pos.getX() + " " + pos.getY() + " " + pos.getZ();
	}
}
