package dev.control.client;

import dev.control.core.path.Goal;
import dev.control.core.path.PathSearch;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** Approaches a cell until it is in reach, then places one block into it. */
public final class PlaceTask implements BotTask {
	private static final double FIRST_APPROACH = 2.2;
	private static final double CLOSE_APPROACH = 1.2;

	private final BlockPos target;
	private final PathSearch.Options options = PathSearch.Options.defaults().withPillar(false);

	private PathFollower follower;
	private PlacementAction placement;
	private int reactionTicks = -1;
	private int stage;
	private String failure;

	public PlaceTask(BlockPos target) {
		this.target = target;
	}

	@Override
	public TaskStatus tick(TaskContext ctx) {
		if (!ctx.level().isLoaded(this.target)) {
			this.failure = "target chunk is not loaded";
			return TaskStatus.FAILED;
		}
		if (this.reactionTicks < 0) {
			this.reactionTicks = ctx.timing.reactionTicks();
		}
		if (this.reactionTicks > 0) {
			this.reactionTicks--;
			return TaskStatus.RUNNING;
		}

		if (this.placement != null) {
			PlacementAction.Status status = this.placement.tick(ctx);
			if (status == PlacementAction.Status.DONE) {
				return TaskStatus.DONE;
			}
			if (status == PlacementAction.Status.FAILED) {
				String why = this.placement.failure();
				this.placement = null;
				if (this.stage == 0 && why != null && why.startsWith("no usable support face")) {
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
			this.placement = new PlacementAction(this.target);
			return TaskStatus.RUNNING;
		}

		if (this.stage == 0 && closeEnough(ctx)) {
			if (ctx.keys.isBusy()) {
				return TaskStatus.RUNNING;
			}
			this.placement = new PlacementAction(this.target);
			return TaskStatus.RUNNING;
		}

		ClientPathWorld world = new ClientPathWorld(ctx.level(), ctx.player());
		double radius = this.stage == 0 ? FIRST_APPROACH : CLOSE_APPROACH;
		Goal goal = Goal.within(this.target.getX(), this.target.getY(), this.target.getZ(), radius);
		this.follower = new PathFollower(world, goal, this.options);
		this.follower.start(ctx.player().blockPosition());
		return TaskStatus.RUNNING;
	}

	private boolean closeEnough(TaskContext ctx) {
		double allow = InteractionUtil.reach(ctx.player()) - 0.45;
		return ctx.player().getEyePosition().distanceTo(Vec3.atCenterOf(this.target)) <= allow;
	}

	@Override
	public void cancel(TaskContext ctx) {
		if (this.placement != null) {
			this.placement.cancel(ctx);
			this.placement = null;
		}
		if (this.follower != null) {
			this.follower.cancel(ctx);
			this.follower = null;
		}
	}

	@Override
	public String describe() {
		String prefix = "place " + this.target.getX() + " " + this.target.getY() + " " + this.target.getZ();
		if (this.placement != null) {
			return prefix + " (placing)";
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
}
