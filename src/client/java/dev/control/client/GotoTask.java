package dev.control.client;

import dev.control.core.path.FrontierPath;
import dev.control.core.path.Goal;
import dev.control.core.path.PathSearch;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

/**
 * Walks to an exact block position. Long trips are split into short stages
 * toward points on the line to the destination, so the player starts moving
 * after a small search and the next chunks load while walking. Once the
 * destination is loaded and close, the exact block becomes the goal.
 */
public final class GotoTask implements BotTask {
	/** Horizontal distance within which the exact destination becomes the goal. */
	private static final double EXACT_RADIUS = 16.0;
	/** First stage length; short so the first search finishes within a few ticks. */
	private static final double FIRST_STAGE = 16.0;
	private static final double MIN_STAGE = 8.0;
	private static final double MAX_STAGE = FrontierPath.DEFAULT_ADVANCE;
	/** Below the 2-block minimum staging distance, so a fresh stage is never already met. */
	private static final double STAGE_GOAL_RADIUS = 1.5;
	private static final int STAGE_MAX_NODES = 16_000;

	private final int x;
	private final int y;
	private final int z;
	private final PathSearch.Options options = PathSearch.Options.defaults();
	private final PathSearch.Options stageOptions = new PathSearch.Options(
			this.options.maxFall(), this.options.allowMining(), this.options.allowPillar(), STAGE_MAX_NODES);

	private PathFollower follower;
	private int reactionTicks = -1;
	private boolean headingToDestination;
	private int waypointX;
	private int waypointZ;
	private double stageAdvance = FIRST_STAGE;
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

		// A finished stage chains straight into the next one inside the same
		// tick, so held movement keys are never released between stages.
		for (int attempt = 0; attempt < 3; attempt++) {
			ClientLevel level = ctx.level();
			LocalPlayer player = ctx.player();
			BlockPos feet = player.blockPosition();

			if (this.follower != null) {
				boolean stale = this.headingToDestination
						? !chunkLoaded(level, this.x, this.z)
						: !chunkLoaded(level, this.waypointX, this.waypointZ);
				if (stale) {
					this.follower.cancel(ctx);
					this.follower = null;
				}
			}

			if (this.follower == null) {
				boolean destinationLoaded = chunkLoaded(level, this.x, this.z);
				double horizontal = Math.hypot(this.x - (feet.getX() + 0.5), this.z - (feet.getZ() + 0.5));
				ClientPathWorld world = new ClientPathWorld(level, player);
				Goal goal;
				if (destinationLoaded && horizontal <= EXACT_RADIUS) {
					this.headingToDestination = true;
					goal = Goal.exact(this.x, this.y, this.z);
				} else {
					int feetY = feet.getY();
					FrontierPath.Candidate candidate = (wx, wz, strict) ->
							loadedForWaypoint(level, wx, wz, strict)
									&& standableNear(world, wx, wz, feetY);
					FrontierPath.Point waypoint = FrontierPath.choose(
							feet.getX(), feet.getZ(), this.x, this.z, candidate, this.stageAdvance);
					if (waypoint == null && this.stageAdvance < MAX_STAGE) {
						// A river or ravine may cover the whole short stage. Look
						// farther ahead for a standable landing point before waiting.
						waypoint = FrontierPath.choose(
								feet.getX(), feet.getZ(), this.x, this.z, candidate, MAX_STAGE);
						if (waypoint != null) {
							this.stageAdvance = MAX_STAGE;
						}
					}
					if (waypoint == null) {
						if (!destinationLoaded) {
							// The loaded area around the player has no usable point
							// ahead yet; give the client a few ticks to receive chunks.
							return TaskStatus.RUNNING;
						}
						this.headingToDestination = true;
						goal = Goal.exact(this.x, this.y, this.z);
					} else {
						this.headingToDestination = false;
						this.waypointX = waypoint.x();
						this.waypointZ = waypoint.z();
						goal = Goal.horizontalWithin(waypoint.x(), waypoint.z(), STAGE_GOAL_RADIUS);
					}
				}
				this.follower = new PathFollower(world, goal,
						this.headingToDestination ? this.options : this.stageOptions);
				this.follower.start(feet);
			}

			PathFollower.Result result = this.follower.tick(ctx);
			if (result == PathFollower.Result.ARRIVED) {
				if (this.headingToDestination) {
					return TaskStatus.DONE;
				}
				growStage(this.follower.lastExpanded());
				this.follower = null;
				continue;
			}
			if (result == PathFollower.Result.FAILED) {
				String why = this.follower.failure();
				if (!this.headingToDestination && this.stageAdvance > MIN_STAGE) {
					// The straight staging point may sit on water or a cliff.
					// Pull the next stage closer and try a reachable spot.
					this.stageAdvance = Math.max(MIN_STAGE, this.stageAdvance * 0.5);
					this.follower = null;
					continue;
				}
				this.failure = why;
				return TaskStatus.FAILED;
			}
			return TaskStatus.RUNNING;
		}
		return TaskStatus.RUNNING;
	}

	/** Grows the next stage while searches stay cheap and shrinks it when they get expensive. */
	private void growStage(int expanded) {
		if (expanded <= 2_500) {
			this.stageAdvance = Math.min(MAX_STAGE, this.stageAdvance * 2.0);
		} else if (expanded > 8_000) {
			this.stageAdvance = Math.max(MIN_STAGE, this.stageAdvance * 0.6);
		}
	}

	private static boolean standableNear(ClientPathWorld world, int x, int z, int feetY) {
		for (int dy = 0; dy <= 6; dy++) {
			if (standable(world, x, feetY + dy, z) || standable(world, x, feetY - dy, z)) {
				return true;
			}
		}
		return false;
	}

	private static boolean standable(ClientPathWorld world, int x, int y, int z) {
		return world.isSupport(x, y - 1, z) && !world.isDangerous(x, y - 1, z)
				&& world.isPassable(x, y, z) && world.isPassable(x, y + 1, z);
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
