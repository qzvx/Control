package dev.control.client;

import dev.control.core.path.Goal;
import dev.control.core.path.PathSearch;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Approaches a block until a visible face is in reach, then breaks it.
 *
 * <p>The approach goal only accepts standing cells that can reach and see a
 * face of the target, so the walk ends where the interaction can start. The
 * best tool is selected during the last blocks of approach, the gaze shifts to
 * the block before arrival, and breaking starts as soon as the block is in
 * reach, without waiting for every movement key to be released first.
 */
public final class MineTask implements BotTask {
	/** Horizontal distance at which the tool is swapped while still walking. */
	private static final double EQUIP_DISTANCE = 3.6;
	/** Width of the approach ring used when no directly visible cell is reachable. */
	private static final double FALLBACK_APPROACH = 1.5;

	private final BlockPos target;
	private final PathSearch.Options options = PathSearch.Options.defaults();

	private PathFollower follower;
	private MiningAction mining;
	private int reactionTicks = -1;
	private int stage;
	private boolean equipped;
	private String failure;

	public MineTask(BlockPos target) {
		this.target = target;
	}

	@Override
	public TaskStatus tick(TaskContext ctx) {
		if (!ctx.level().isLoaded(this.target)) {
			this.failure = "target chunk is not loaded";
			return TaskStatus.FAILED;
		}
		if (ctx.level().getBlockState(this.target).isAir()) {
			if (this.mining != null) {
				return TaskStatus.DONE;
			}
			this.failure = "there is no block at " + format();
			return TaskStatus.FAILED;
		}
		if (this.reactionTicks < 0) {
			this.reactionTicks = ctx.timing.reactionTicks();
		}
		if (this.reactionTicks > 0) {
			this.reactionTicks--;
			return TaskStatus.RUNNING;
		}

		if (this.mining != null) {
			MiningAction.Status status = this.mining.tick(ctx);
			if (status == MiningAction.Status.DONE) {
				return TaskStatus.DONE;
			}
			if (status == MiningAction.Status.FAILED) {
				String why = this.mining.failure();
				this.mining = null;
				if (this.stage == 0 && why != null && why.startsWith("no visible face")) {
					this.stage = 1;
					return TaskStatus.RUNNING;
				}
				this.failure = why;
				return TaskStatus.FAILED;
			}
			return TaskStatus.RUNNING;
		}

		if (this.follower != null) {
			this.equipDuringApproach(ctx);
			if (this.stage == 0 && inReach(ctx)) {
				// Close enough to interact: start acting while the player is
				// still settling instead of waiting for a full stop.
				this.follower.cancel(ctx);
				this.follower = null;
				this.mining = new MiningAction(this.target);
				return TaskStatus.RUNNING;
			}
			PathFollower.Result result = this.follower.tick(ctx);
			if (result == PathFollower.Result.FAILED) {
				String why = this.follower.failure();
				this.follower = null;
				if (this.stage == 0) {
					this.stage = 1;
					return TaskStatus.RUNNING;
				}
				this.failure = why;
				return TaskStatus.FAILED;
			}
			if (result != PathFollower.Result.ARRIVED) {
				return TaskStatus.RUNNING;
			}
			this.follower = null;
			this.mining = new MiningAction(this.target);
			return TaskStatus.RUNNING;
		}

		if (this.stage == 0 && inReach(ctx)) {
			this.mining = new MiningAction(this.target);
			return TaskStatus.RUNNING;
		}

		ClientPathWorld world = new ClientPathWorld(ctx.level(), ctx.player());
		Goal goal = this.stage == 0
				? new TargetApproachGoal(ctx.level(), ctx.player(), this.target, false)
				: Goal.within(this.target.getX(), this.target.getY(), this.target.getZ(), FALLBACK_APPROACH);
		this.follower = new PathFollower(world, goal, this.options);
		Vec3 focus = Vec3.atCenterOf(this.target);
		this.follower.setFocus(focus.x, focus.y, focus.z);
		this.follower.start(ctx.player().blockPosition());
		return TaskStatus.RUNNING;
	}

	/** Swaps to the best tool for the target while the approach is still walking. */
	private void equipDuringApproach(TaskContext ctx) {
		if (this.equipped) {
			return;
		}
		Vec3 center = Vec3.atCenterOf(this.target);
		if (ctx.player().getEyePosition().distanceTo(center) > EQUIP_DISTANCE) {
			return;
		}
		BlockState state = ctx.level().getBlockState(this.target);
		int slot = InventoryUtil.bestToolSlot(ctx.player(), ctx.level(), state,
				this.target.getX(), this.target.getY(), this.target.getZ());
		if (slot < 0) {
			return;
		}
		this.equipped = true;
		if (slot != ctx.player().getInventory().getSelectedSlot()) {
			InventoryUtil.select(ctx.player(), slot);
		}
	}

	private boolean inReach(TaskContext ctx) {
		return ctx.player().getEyePosition().distanceTo(Vec3.atCenterOf(this.target))
				<= InteractionUtil.reach(ctx.player()) - 0.35;
	}

	@Override
	public void cancel(TaskContext ctx) {
		if (this.mining != null) {
			this.mining.cancel(ctx);
			this.mining = null;
		}
		if (this.follower != null) {
			this.follower.cancel(ctx);
			this.follower = null;
		}
	}

	@Override
	public String describe() {
		String prefix = "mine " + format();
		if (this.mining != null) {
			return prefix + " (breaking)";
		}
		if (this.follower != null) {
			return prefix + " (" + this.follower.detail() + ")";
		}
		return prefix + (this.stage == 0 ? " (approaching)" : " (moving closer)");
	}

	@Override
	public String failReason() {
		return this.failure;
	}

	private String format() {
		return this.target.getX() + " " + this.target.getY() + " " + this.target.getZ();
	}
}
