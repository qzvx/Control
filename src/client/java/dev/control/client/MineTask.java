package dev.control.client;

import dev.control.core.path.Goal;
import dev.control.core.path.PathSearch;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** Approaches a block until it is in reach, then breaks it. */
public final class MineTask implements BotTask {
	private static final double FIRST_APPROACH = 2.5;
	private static final double CLOSE_APPROACH = 1.5;

	private final BlockPos target;
	private final PathSearch.Options options = PathSearch.Options.defaults().withPillar(false);

	private PathFollower follower;
	private MiningAction mining;
	private int reactionTicks = -1;
	private int stage;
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
			PathFollower.Result result = this.follower.tick(ctx);
			if (result == PathFollower.Result.FAILED) {
				this.failure = this.follower.failure();
				return TaskStatus.FAILED;
			}
			if (result != PathFollower.Result.ARRIVED) {
				return TaskStatus.RUNNING;
			}
			this.follower = null;
			if (ctx.keys.isBusy()) {
				return TaskStatus.RUNNING;
			}
			this.mining = new MiningAction(this.target);
			return TaskStatus.RUNNING;
		}

		if (this.stage == 0 && inReach(ctx)) {
			if (ctx.keys.isBusy()) {
				return TaskStatus.RUNNING;
			}
			this.mining = new MiningAction(this.target);
			return TaskStatus.RUNNING;
		}

		ClientPathWorld world = new ClientPathWorld(ctx.level(), ctx.player());
		double radius = this.stage == 0 ? FIRST_APPROACH : CLOSE_APPROACH;
		Goal goal = Goal.within(this.target.getX(), this.target.getY(), this.target.getZ(), radius);
		this.follower = new PathFollower(world, goal, this.options);
		this.follower.start(ctx.player().blockPosition());
		return TaskStatus.RUNNING;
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
