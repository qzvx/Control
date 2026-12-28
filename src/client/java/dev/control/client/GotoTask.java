package dev.control.client;

import dev.control.core.path.Goal;
import dev.control.core.path.PathSearch;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

/**
 * Walks to an exact block position. Long trips are split into stages: each
 * stage asks the planner for any standable spot closer to the destination, so
 * the search can take a detour around a gap, a river, or a hill instead of
 * aiming at a fixed waypoint on the straight line. The player starts moving
 * after a small search and distant chunks load while walking. Once the
 * destination is loaded and close, the exact block becomes the goal.
 */
public final class GotoTask implements BotTask {
	/** Horizontal distance within which the exact destination becomes the goal. */
	private static final double EXACT_RADIUS = 16.0;
	/** First stage advance; short so the first search finishes within a tick or two. */
	private static final double FIRST_STAGE = 16.0;
	private static final double MIN_STAGE = 2.0;
	private static final double MAX_STAGE = 128.0;
	/** Keeps a failed stage search to a few ticks instead of stalling a walk. */
	private static final int STAGE_MAX_NODES = 3_000;
	/** Give the client a few seconds to receive chunks before giving up. */
	private static final int LOAD_WAIT_TICKS = 80;

	private final int x;
	private final int y;
	private final int z;
	private final PathSearch.Options options = PathSearch.Options.defaults();
	private final PathSearch.Options stageOptions = new PathSearch.Options(
			this.options.maxFall(), false, false, STAGE_MAX_NODES);

	private PathFollower follower;
	private int reactionTicks = -1;
	private boolean headingToDestination;
	private double stageAdvance = FIRST_STAGE;
	private int loadWaitTicks;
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
		for (int attempt = 0; attempt < 4; attempt++) {
			ClientLevel level = ctx.level();
			LocalPlayer player = ctx.player();
			BlockPos feet = player.blockPosition();

			if (this.follower != null && this.headingToDestination && !chunkLoaded(level, this.x, this.z)) {
				this.follower.cancel(ctx);
				this.follower = null;
			}

			if (this.follower == null) {
				boolean destinationLoaded = chunkLoaded(level, this.x, this.z);
				double remaining = horizontal(feet.getX() - this.x, feet.getZ() - this.z);
				Goal goal;
				if (destinationLoaded && remaining <= EXACT_RADIUS) {
					this.headingToDestination = true;
					goal = Goal.exact(this.x, this.y, this.z);
				} else {
					double advance = this.stageAdvance;
					if (destinationLoaded) {
						// Keep stage goals at least one exact-radius out, so
						// they never turn into a column-wide search for the target.
						advance = Math.min(advance, Math.max(1.0, remaining - EXACT_RADIUS));
					} else {
						advance = loadedAdvance(level, player.getX(), player.getZ(),
								this.x + 0.5, this.z + 0.5, advance);
						advance = Math.min(advance, Math.max(0.0, remaining - 1.0));
					}
					if (advance <= 0.0) {
						if (++this.loadWaitTicks > LOAD_WAIT_TICKS) {
							this.failure = "no loaded chunks toward the destination";
							return TaskStatus.FAILED;
						}
						return TaskStatus.RUNNING;
					}
					this.loadWaitTicks = 0;
					double radius = Math.max(0.0, remaining - advance);
					this.headingToDestination = false;
					goal = Goal.horizontalWithin(this.x, this.z, radius);
				}
				ClientPathWorld world = new ClientPathWorld(level, player);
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
				this.follower = null;
				if (!this.headingToDestination && this.stageAdvance > MIN_STAGE) {
					// The stage may span terrain with no route through it inside
					// the search budget. Pull the next advance closer and retry.
					this.stageAdvance = Math.max(MIN_STAGE, this.stageAdvance * 0.5);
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
		if (expanded <= 600) {
			this.stageAdvance = Math.min(MAX_STAGE, this.stageAdvance * 2.0);
		} else if (expanded > 2_000) {
			this.stageAdvance = Math.max(MIN_STAGE, this.stageAdvance * 0.6);
		}
	}

	/** Walking distance to the destination column. */
	private static double horizontal(int dx, int dz) {
		double ax = Math.abs(dx);
		double az = Math.abs(dz);
		return Math.max(ax, az) + (Math.sqrt(2.0) - 1.0) * Math.min(ax, az);
	}

	/**
	 * Farthest point toward the destination, up to {@code maxAdvance}, that
	 * sits inside chunks already received by the client. Returns zero when the
	 * loaded area does not extend far enough ahead to make any progress.
	 */
	private static double loadedAdvance(ClientLevel level, double px, double pz,
			double tx, double tz, double maxAdvance) {
		double dx = tx - px;
		double dz = tz - pz;
		double distance = Math.hypot(dx, dz);
		if (distance < 1.0) {
			return 0.0;
		}
		double ux = dx / distance;
		double uz = dz / distance;
		double limit = Math.min(maxAdvance, distance);
		for (double d = limit; d >= 1.0; d -= 1.0) {
			int gx = (int) Math.floor(px + ux * d);
			int gz = (int) Math.floor(pz + uz * d);
			if (loadedForPoint(level, gx, gz, true)) {
				return d;
			}
		}
		for (double d = limit; d >= 1.0; d -= 1.0) {
			int gx = (int) Math.floor(px + ux * d);
			int gz = (int) Math.floor(pz + uz * d);
			if (loadedForPoint(level, gx, gz, false)) {
				return d;
			}
		}
		return 0.0;
	}

	private static boolean loadedForPoint(ClientLevel level, int x, int z, boolean requireNeighbors) {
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
			return "goto " + target + " (advancing: " + this.follower.detail() + ")";
		}
		return "goto " + target + " (" + this.follower.detail() + ")";
	}

	@Override
	public String failReason() {
		return this.failure;
	}
}
