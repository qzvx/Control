package dev.control.client;

import dev.control.core.path.FrontierPath;
import dev.control.core.path.Goal;
import dev.control.core.path.PathSearch;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

/**
 * Walks to an exact block position. When the destination chunk is not loaded
 * yet, the task advances in stages toward a point inside the loaded area; as
 * the player moves and the server sends new chunks, each stage reaches farther
 * until the destination itself is loaded and becomes the exact goal.
 */
public final class GotoTask implements BotTask {
	private final int x;
	private final int y;
	private final int z;
	private final PathSearch.Options options = PathSearch.Options.defaults();

	private PathFollower follower;
	private int reactionTicks = -1;
	private boolean headingToDestination;
	private int waypointX;
	private int waypointZ;
	private double stageAdvance = FrontierPath.DEFAULT_ADVANCE;
	private String failure;

	public GotoTask(int x, int y, int z) {
		this.x = x;
		this.y = y;
		this.z = z;
	}

	@Override
	public TaskStatus tick(TaskContext ctx) {
		if (this.reactionTicks < 0) {
			this.reactionTicks = ctx.timing.reactionTicks();
		}
		if (this.reactionTicks > 0) {
			this.reactionTicks--;
			return TaskStatus.RUNNING;
		}

		ClientLevel level = ctx.level();
		boolean destinationLoaded = chunkLoaded(level, this.x, this.z);
		boolean goalStale = this.follower != null
				&& (this.headingToDestination != destinationLoaded
						|| !chunkLoaded(level,
								this.headingToDestination ? this.x : this.waypointX,
								this.headingToDestination ? this.z : this.waypointZ));
		if (goalStale) {
			this.follower.cancel(ctx);
			this.follower = null;
		}
		if (this.follower == null) {
			BlockPos feet = ctx.player().blockPosition();
			Goal goal;
			if (destinationLoaded) {
				this.headingToDestination = true;
				this.stageAdvance = FrontierPath.DEFAULT_ADVANCE;
				goal = Goal.exact(this.x, this.y, this.z);
			} else {
				FrontierPath.Loaded loaded = (wx, wz, needNeighbors) ->
						loadedForWaypoint(level, wx, wz, needNeighbors);
				FrontierPath.Point waypoint = FrontierPath.choose(
						feet.getX(), feet.getZ(), this.x, this.z, loaded, this.stageAdvance);
				if (waypoint == null) {
					// The loaded area around the player is too small to advance
					// yet; give the client a few ticks to receive chunks.
					return TaskStatus.RUNNING;
				}
				this.headingToDestination = false;
				this.waypointX = waypoint.x();
				this.waypointZ = waypoint.z();
				goal = Goal.column(waypoint.x(), waypoint.z());
			}
			ClientPathWorld world = new ClientPathWorld(level, ctx.player());
			this.follower = new PathFollower(world, goal, this.options);
			this.follower.start(feet);
		}

		PathFollower.Result result = this.follower.tick(ctx);
		if (result == PathFollower.Result.ARRIVED) {
			if (this.headingToDestination) {
				return TaskStatus.DONE;
			}
			this.follower = null;
			this.stageAdvance = FrontierPath.DEFAULT_ADVANCE;
			return TaskStatus.RUNNING;
		}
		if (result == PathFollower.Result.FAILED) {
			String why = this.follower.failure();
			if (!this.headingToDestination && why != null && why.startsWith("no path (no path")
					&& this.stageAdvance > 24.0) {
				// The straight staging point may sit on water or a cliff.
				// Pull the next stage closer and try a reachable spot.
				this.stageAdvance = Math.max(24.0, this.stageAdvance * 0.5);
				this.follower = null;
				return TaskStatus.RUNNING;
			}
			this.failure = why;
			return TaskStatus.FAILED;
		}
		return TaskStatus.RUNNING;
	}

	private static boolean loadedForWaypoint(ClientLevel level, int x, int z, boolean requireNeighbors) {
		int cx = SectionPos.blockToSectionCoord(x);
		int cz = SectionPos.blockToSectionCoord(z);
		if (!level.getChunkSource().hasChunk(cx, cz)) {
			return false;
		}
		if (!requireNeighbors) {
			return true;
		}
		for (int ax = -1; ax <= 1; ax++) {
			for (int az = -1; az <= 1; az++) {
				if (!level.getChunkSource().hasChunk(cx + ax, cz + az)) {
					return false;
				}
			}
		}
		return true;
	}

	private static boolean chunkLoaded(ClientLevel level, int x, int z) {
		return level.getChunkSource().hasChunk(
				SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z));
	}

	@Override
	public void cancel(TaskContext ctx) {
		if (this.follower != null) {
			this.follower.cancel(ctx);
			this.follower = null;
		}
	}

	@Override
	public String describe() {
		String target = this.x + " " + this.y + " " + this.z;
		if (this.follower == null) {
			return "goto " + target + (this.headingToDestination ? "" : " (advancing)");
		}
		if (!this.headingToDestination) {
			return "goto " + target + " (stage to " + this.waypointX + " " + this.waypointZ
					+ ": " + this.follower.detail() + ")";
		}
		return "goto " + target + " (" + this.follower.detail() + ")";
	}

	@Override
	public String failReason() {
		return this.failure;
	}
}
