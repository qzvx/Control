package dev.control.client;

import dev.control.core.path.Goal;
import dev.control.core.path.PathSearch;
import net.minecraft.core.BlockPos;

/** Walks to an exact block position. */
public final class GotoTask implements BotTask {
	private final int x;
	private final int y;
	private final int z;
	private final PathSearch.Options options = PathSearch.Options.defaults();

	private PathFollower follower;
	private int reactionTicks = -1;
	private String failure;

	public GotoTask(int x, int y, int z) {
		this.x = x;
		this.y = y;
		this.z = z;
	}

	@Override
	public TaskStatus tick(TaskContext ctx) {
		if (!ctx.level().isLoaded(new BlockPos(this.x, ctx.level().getMinY(), this.z))) {
			this.failure = "destination chunk is not loaded";
			return TaskStatus.FAILED;
		}
		if (this.reactionTicks < 0) {
			this.reactionTicks = ctx.timing.reactionTicks();
		}
		if (this.reactionTicks > 0) {
			this.reactionTicks--;
			return TaskStatus.RUNNING;
		}
		if (this.follower == null) {
			ClientPathWorld world = new ClientPathWorld(ctx.level(), ctx.player());
			this.follower = new PathFollower(world, Goal.exact(this.x, this.y, this.z), this.options);
			this.follower.start(ctx.player().blockPosition());
		}
		PathFollower.Result result = this.follower.tick(ctx);
		if (result == PathFollower.Result.ARRIVED) {
			return TaskStatus.DONE;
		}
		if (result == PathFollower.Result.FAILED) {
			this.failure = this.follower.failure();
			return TaskStatus.FAILED;
		}
		return TaskStatus.RUNNING;
	}

	@Override
	public void cancel(TaskContext ctx) {
		if (this.follower != null) {
			this.follower.cancel(ctx);
		}
	}

	@Override
	public String describe() {
		return this.follower == null ? "goto " + this.x + " " + this.y + " " + this.z
				: "goto " + this.x + " " + this.y + " " + this.z + " (" + this.follower.detail() + ")";
	}

	@Override
	public String failReason() {
		return this.failure;
	}
}
