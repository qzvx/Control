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
 * swap, aims at a point on the face nearest the current view, waits only a
 * short dwell before the first click, then holds the vanilla attack key while
 * the crosshair stays on the block.
 *
 * <p>Once breaking has started the camera keeps aiming at the same sampled
 * point. A brief loss of the crosshair (one or two ticks of aim residual or a
 * shove) does not release attack; only a sustained miss does. When a retry is
 * needed the same point is reused with a much shorter dwell, so the server does
 * not see a start/abort/start flicker.
 */
public final class MiningAction {
	public enum Status { RUNNING, DONE, FAILED }

	private static final int MAX_REACQUIRE = 4;

	private final BlockPos target;
	private final InteractionGate gate = new InteractionGate();
	private AimPoints.FaceAim sample;
	private boolean started;
	private int toolWait;
	private int holdTicks;
	private int holdLimit;
	private int offTargetTicks;
	private int graceTicks;
	private int startAttempts;
	private int pauseTicks;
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

		if (this.pauseTicks > 0) {
			this.pauseTicks--;
			return Status.RUNNING;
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
				// Choose the face and point nearest the current view so the
				// camera turns as little as possible from where it already is.
				this.sample = AimPoints.sampleBlock(level, player, this.target, ctx.timing,
						InteractionUtil.reach(player));
				if (this.sample == null) {
					if (this.startAttempts < 2) {
						// One more look after a short beat in case the angle
						// was momentarily blocked.
						this.startAttempts++;
						this.pauseTicks = ctx.timing.reaimPauseTicks();
						return Status.RUNNING;
					}
					this.failure = "no visible face on " + format(this.target);
					return Status.FAILED;
				}
				this.startAttempts = 0;
				// Only the very first click needs a full settle and quiet
				// cursor; a re-acquire after a shove is much faster.
				if (this.holdTicks == 0) {
					this.gate.arm(ctx.timing.dwellTicks());
				} else {
					this.gate.arm(ctx.timing.range(1, 2));
				}
				this.graceTicks = ctx.timing.range(2, 3);
			} else if (!this.gate.isArmed()) {
				// Reusing the same point after a release: short dwell only.
				this.gate.arm(this.holdTicks == 0 ? ctx.timing.dwellTicks() : ctx.timing.range(1, 2));
				this.graceTicks = ctx.timing.range(2, 3);
			}
			ctx.aim.request(this.sample.yaw(), this.sample.pitch());
			BlockHitResult hit = InteractionUtil.viewHit(level, player);
			boolean onTarget = InteractionUtil.hitsBlock(hit, this.target);
			if (this.gate.tick(onTarget, ctx.aim.isQuiet())) {
				double expected = InventoryUtil.breakTicks(player.getMainHandItem(), state,
						state.getDestroySpeed(level, this.target));
				this.holdLimit = (int) Math.min(1200.0, Math.max(80.0, expected * 2.5 + 60.0));
				this.holdTicks = 0;
				this.offTargetTicks = 0;
				this.started = true;
				this.gate.disarm();
			}
			return Status.RUNNING;
		}

		// Started: keep the same sampled point and hold attack through brief
		// off-target ticks instead of releasing the key on a single miss.
		ctx.aim.request(this.sample.yaw(), this.sample.pitch());
		BlockHitResult hit = InteractionUtil.viewHit(level, player);
		boolean onTarget = InteractionUtil.hitsBlock(hit, this.target);
		if (onTarget && ctx.mc.mouseHandler.isMouseGrabbed()) {
			this.offTargetTicks = 0;
			ctx.keys.attack(true);
			this.holdTicks++;
			if (this.holdTicks > this.holdLimit) {
				this.started = false;
				this.sample = null;
				this.failure = "block at " + format(this.target) + " did not break";
				return Status.FAILED;
			}
		} else {
			this.offTargetTicks++;
			if (this.offTargetTicks <= this.graceTicks && ctx.mc.mouseHandler.isMouseGrabbed()) {
				// Keep the key down across the grace window: the crosshair is
				// still settling and releasing here would abort the break.
				ctx.keys.attack(true);
				return Status.RUNNING;
			}
			// Sustained miss: release attack and re-acquire on the same point,
			// dropping it after MAX_REACQUIRE misses so a fresh sample is picked.
			this.started = false;
			this.gate.disarm();
			this.offTargetTicks = 0;
			if (++this.startAttempts >= MAX_REACQUIRE) {
				this.sample = null;
				this.startAttempts = 0;
			}
		}
		return Status.RUNNING;
	}

	public void cancel(TaskContext ctx) {
		this.started = false;
		this.gate.disarm();
		ctx.keys.attack(false);
	}

	private static String format(BlockPos pos) {
		return pos.getX() + " " + pos.getY() + " " + pos.getZ();
	}
}
