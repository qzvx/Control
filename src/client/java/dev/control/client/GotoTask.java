package dev.control.client;

import dev.control.core.path.Goal;
import dev.control.core.path.PathResult;
import dev.control.core.path.PathSearch;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

/**
 * Walks to an exact block position with one persistent {@link PathFollower}.
 *
 * <p>Long trips are covered by chaining legs: while the follower is still
 * finishing the current leg, the next leg is planned in the background from
 * the current route's tail and appended to the same follower. The follower,
 * its smoothed spline, steering state and camera are never rebuilt between
 * legs, so there is no stop, re-aim, or heading snap at a leg boundary.
 */
public final class GotoTask implements BotTask {
	/** Horizontal distance within which the exact destination becomes the goal. */
	private static final double EXACT_RADIUS = 16.0;
	/** First leg advance; short so the first search finishes within a tick or two. */
	private static final double FIRST_STAGE = 16.0;
	private static final double MIN_STAGE = 2.0;
	private static final double MAX_STAGE = 128.0;
	/** Keeps a leg search to a few ticks instead of stalling a walk. */
	private static final int STAGE_MAX_NODES = 3_000;
	/** Node expansions per tick for a background leg planned while walking. */
	private static final int EXTENSION_EXPANSIONS_PER_TICK = 600;
	/** Remaining moves on the current leg that trigger planning the next leg. */
	private static final int EXTEND_WHEN_REMAINING = 5;
	/** Give the client a few seconds to receive chunks before giving up. */
	private static final int LOAD_WAIT_TICKS = 80;
	/** Radius used when the exact cell itself cannot be reached. */
	private static final double FALLBACK_RADIUS = 2.25;

	private record Leg(Goal goal, PathSearch.Options options, boolean finalGoal, boolean fallback) {
	}

	private final int x;
	private final int y;
	private final int z;
	private final PathSearch.Options options = PathSearch.Options.defaults();
	private final PathSearch.Options stageOptions = new PathSearch.Options(
			this.options.maxFall(), false, false, STAGE_MAX_NODES);

	private PathFollower follower;
	private int reactionTicks = -1;
	private double stageAdvance = FIRST_STAGE;
	private int loadWaitTicks;
	private String failure;

	// Current follower leg.
	private boolean finalLeg;
	private boolean fallbackLeg;

	// Background leg planning.
	private PathSearch extension;
	private boolean extensionFinal;
	private boolean extensionFallback;
	private int extensionAttempts;
	private boolean exactFailed;
	private int legFailures;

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
			ctx.trace.phase("react");
			return TaskStatus.RUNNING;
		}
		ClientLevel level = ctx.level();
		LocalPlayer player = ctx.player();

		// Advance a background leg search. The follower keeps walking its
		// current leg while this runs.
		if (this.extension != null) {
			this.extension.step(EXTENSION_EXPANSIONS_PER_TICK);
			if (this.extension.isDone()) {
				TaskStatus done = finishExtension(ctx);
				if (done != null) {
					return done;
				}
			}
		}

		if (this.follower == null) {
			BlockPos feet = player.blockPosition();
			Leg leg = chooseLeg(level, feet);
			if (leg == null) {
				if (++this.loadWaitTicks > LOAD_WAIT_TICKS) {
					this.failure = "no loaded chunks toward the destination";
					return TaskStatus.FAILED;
				}
				return TaskStatus.RUNNING;
			}
			this.loadWaitTicks = 0;
			ClientPathWorld world = new ClientPathWorld(level, player);
			this.follower = new PathFollower(world, leg.goal(), leg.options());
			this.finalLeg = leg.finalGoal();
			this.fallbackLeg = leg.fallback();
			this.follower.start(feet);
			this.legFailures = 0;
		}

		PathFollower.Result result = this.follower.tick(ctx);
		if (result == PathFollower.Result.ARRIVED) {
			if (this.finalLeg) {
				return TaskStatus.DONE;
			}
			if (this.extension == null) {
				startExtension(level, player, player.blockPosition(), true);
				if (this.extension == null && ++this.loadWaitTicks > LOAD_WAIT_TICKS) {
					this.failure = "no loaded chunks toward the destination";
					return TaskStatus.FAILED;
				}
			}
			this.follower.holdAim(ctx);
			return TaskStatus.RUNNING;
		}
		if (result == PathFollower.Result.FAILED) {
			String why = this.follower.failure();
			this.follower = null;
			this.extension = null;
			if (this.finalLeg) {
				if (!this.exactFailed && !this.fallbackLeg) {
					// The exact cell is not reachable; accept the nearest
					// standable spot around it instead of failing outright.
					this.exactFailed = true;
					return TaskStatus.RUNNING;
				}
				this.failure = why;
				return TaskStatus.FAILED;
			}
			if (this.fallbackLeg) {
				this.failure = why;
				return TaskStatus.FAILED;
			}
			if (this.stageAdvance > MIN_STAGE && ++this.legFailures < 8) {
				// The leg may span terrain with no route through it inside the
				// search budget. Pull the next leg closer and retry.
				this.stageAdvance = Math.max(MIN_STAGE, this.stageAdvance * 0.5);
				return TaskStatus.RUNNING;
			}
			this.failure = why;
			return TaskStatus.FAILED;
		}

		// Prefetch the next leg from the current route's tail before the
		// follower runs out of path.
		if (!this.finalLeg && this.extension == null && this.follower.hasPath()
				&& this.follower.remainingMoves() <= EXTEND_WHEN_REMAINING) {
			BlockPos tail = this.follower.tail();
			if (tail != null) {
				startExtension(level, player, tail, false);
			}
		}
		return TaskStatus.RUNNING;
	}

	/**
	 * Chooses the goal for a leg starting at {@code from}, or null when no
	 * loaded chunks extend far enough toward the destination to make progress.
	 */
	private Leg chooseLeg(ClientLevel level, BlockPos from) {
		boolean destinationLoaded = chunkLoaded(level, this.x, this.z);
		double remaining = horizontal(from.getX() - this.x, from.getZ() - this.z);
		if (destinationLoaded && remaining <= EXACT_RADIUS) {
			if (!this.exactFailed) {
				return new Leg(Goal.exact(this.x, this.y, this.z), this.options, true, false);
			}
			return new Leg(Goal.within(this.x, this.y, this.z, FALLBACK_RADIUS), this.options, true, true);
		}
		double advance = this.stageAdvance;
		if (destinationLoaded) {
			// Keep leg goals at least one exact-radius out, so they never turn
			// into a column-wide search for the target.
			advance = Math.min(advance, Math.max(1.0, remaining - EXACT_RADIUS));
		} else {
			advance = loadedAdvance(level, from.getX() + 0.5, from.getZ() + 0.5,
					this.x + 0.5, this.z + 0.5, advance);
			advance = Math.min(advance, Math.max(0.0, remaining - 1.0));
		}
		if (advance <= 0.0) {
			return null;
		}
		double radius = Math.max(0.0, remaining - advance);
		return new Leg(Goal.horizontalWithin(this.x, this.z, radius), this.stageOptions, false, false);
	}

	private void startExtension(ClientLevel level, LocalPlayer player, BlockPos from, boolean afterArrival) {
		Leg leg = chooseLeg(level, from);
		if (leg == null) {
			return;
		}
		this.extension = new PathSearch(new ClientPathWorld(level, player), from.getX(), from.getY(),
				from.getZ(), leg.goal(), leg.options());
		this.extensionFinal = leg.finalGoal();
		this.extensionFallback = leg.fallback();
		if (afterArrival) {
			this.loadWaitTicks = 0;
		}
	}

	/**
	 * Applies a finished background leg. Returns a terminal status when the
	 * task is done or failed, otherwise null to keep running.
	 */
	private TaskStatus finishExtension(TaskContext ctx) {
		PathSearch search = this.extension;
		this.extension = null;
		PathResult result = search.result();
		this.extensionAttempts++;
		if (!result.found()) {
			if (this.extensionFinal) {
				if (!this.exactFailed && !this.extensionFallback && this.extensionAttempts < 6) {
					this.exactFailed = true;
					return null;
				}
				this.failure = "no path (" + result.reason() + ")";
				return TaskStatus.FAILED;
			}
			if (this.stageAdvance > MIN_STAGE) {
				this.stageAdvance = Math.max(MIN_STAGE, this.stageAdvance * 0.5);
				return null;
			}
			if (this.extensionAttempts < 6) {
				return null;
			}
			this.failure = "no path (" + result.reason() + ")";
			return TaskStatus.FAILED;
		}
		if (result.moves().isEmpty()) {
			if (this.extensionFinal) {
				// The route's tail already satisfies the final goal; the
				// follower arrives on its own after the last appended move.
				this.finalLeg = true;
				this.fallbackLeg = this.extensionFallback;
				return null;
			}
			// Already inside the leg's ring: widen the next leg and retry.
			this.stageAdvance = Math.min(MAX_STAGE, this.stageAdvance * 2.0);
			return null;
		}
		this.extensionAttempts = 0;
		this.legFailures = 0;
		growStage(result.expandedNodes());
		if (this.extensionFinal) {
			this.finalLeg = true;
			this.fallbackLeg = this.extensionFallback;
		}
		this.follower.appendPath(result.moves());
		ctx.trace.event("append " + result.moves().size() + " moves; remaining=" + this.follower.remainingMoves());
		return null;
	}

	/** Grows the next leg while searches stay cheap and shrinks it when they get expensive. */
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
		this.extension = null;
		if (this.follower != null) {
			this.follower.cancel(ctx);
			this.follower = null;
		}
	}

	@Override
	public String describe() {
		String target = this.x + " " + this.y + " " + this.z;
		if (this.follower == null) {
			return "goto " + target;
		}
		String phase = this.finalLeg ? "" : (this.extension != null ? " (advancing, planning)" : " (advancing)");
		return "goto " + target + phase + ": " + this.follower.detail();
	}

	@Override
	public String failReason() {
		return this.failure;
	}
}
