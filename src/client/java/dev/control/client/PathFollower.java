package dev.control.client;

import dev.control.core.human.LookMath;
import dev.control.core.path.BlockTarget;
import dev.control.core.path.Goal;
import dev.control.core.path.MoveType;
import dev.control.core.path.PathMove;
import dev.control.core.path.PathResult;
import dev.control.core.path.PathSearch;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;

/**
 * Follows a planned list of block moves on the client. The search itself is
 * incremental (a bounded number of node expansions per tick). Movement is
 * continuous: the forward key stays down while the route has a clear step
 * ahead, strafing fills in during turns, and the camera leads a look-ahead
 * point along the remaining path. Step-ups become running jumps and drops are
 * taken with the forward key held, the way a player crosses ordinary terrain.
 */
public final class PathFollower {
	public enum Result { RUNNING, ARRIVED, FAILED }

	private static final int EXPANSIONS_PER_TICK = 350;
	private static final int MAX_REPLANS = 16;
	private static final int MAX_MOVE_TICKS = 200;
	private static final int MAX_STUCK_TICKS = 14;

	/** How far ahead along the path the keys and the camera look. */
	private static final double STEER_LOOKAHEAD = 2.2;
	private static final double YAW_LOOKAHEAD = 2.6;
	private static final double PITCH_LOOKAHEAD = 4.2;
	/** Height above the path surface the camera rests on when looking down the route. */
	private static final double PITCH_LIFT = 0.55;

	/** Distance to a step-up target at which a running jump starts. */
	private static final double JUMP_DISTANCE = 1.38;
	/** Distance at which a stop against a step still triggers a jump. */
	private static final double JUMP_RECOVER_DISTANCE = 1.08;

	/** Samples along a proposed movement direction, as fractions of its lead distance. */
	private static final double[] DIRECTION_SAMPLES = {0.4, 0.72, 1.0};
	/** Yaw offset from the camera for each key combination: W, W+A, W+D, A, D. */
	private static final double[] KEY_OFFSETS = {0.0, -45.0, 45.0, -90.0, 90.0};
	private static final double YAW_SWAY_LIMIT = 1.4;
	private static final double PITCH_SWAY_LIMIT = 3.5;

	private final ClientPathWorld world;
	private final Goal goal;
	private final PathSearch.Options options;

	private PathSearch search;
	private List<PathMove> path = List.of();
	private int index;
	private String failure;
	private String replanReason = "";
	private int replans;
	private int lastExpanded;
	private boolean needReplan;

	private int afterBreakPause;
	private int moveTicks;
	private int stuckTicks;
	private double anchorX = Double.NaN;
	private double anchorZ;
	private int breakMoveIndex = -1;
	private final List<BlockTarget> pendingBreaks = new ArrayList<>();
	private MiningAction mining;
	private PillarHelper pillar;

	/** Look-ahead points on the remaining route, refreshed every walking tick. */
	private double steerX;
	private double steerZ;
	private double yawX;
	private double yawZ;
	private double yawDirX;
	private double yawDirZ;
	private double pitchX;
	private double pitchY;
	private double pitchZ;
	private float lastAimYaw;

	/** Slow camera sway and small pitch glances so the head is never frozen. */
	private double yawSway;
	private double pitchSway;
	private double glanceOffset;
	private double glanceTarget;
	private int glanceTicks;
	private int glanceCooldown;

	public PathFollower(ClientPathWorld world, Goal goal, PathSearch.Options options) {
		this.world = world;
		this.goal = goal;
		this.options = options;
	}

	public void start(BlockPos feet) {
		this.replans = 0;
		this.failure = null;
		this.lastExpanded = 0;
		this.needReplan = false;
		this.mining = null;
		this.pillar = null;
		beginSearch(feet);
	}

	private void beginSearch(BlockPos feet) {
		this.search = new PathSearch(this.world, feet.getX(), feet.getY(), feet.getZ(), this.goal, this.options);
		this.path = List.of();
		this.index = 0;
		this.afterBreakPause = 0;
		this.moveTicks = 0;
		this.breakMoveIndex = -1;
		this.pendingBreaks.clear();
		this.pillar = null;
		this.anchorX = Double.NaN;
		this.anchorZ = 0.0;
		this.stuckTicks = 0;
	}

	private void resetMoveTracking() {
		this.anchorX = Double.NaN;
		this.anchorZ = 0.0;
		this.stuckTicks = 0;
		this.moveTicks = 0;
		this.breakMoveIndex = -1;
		this.pendingBreaks.clear();
		this.afterBreakPause = 0;
	}

	public Result tick(TaskContext ctx) {
		LocalPlayer player = ctx.player();
		if (this.needReplan) {
			if (!player.onGround()) {
				return Result.RUNNING;
			}
			beginSearch(player.blockPosition());
			this.needReplan = false;
		}

		if (!this.search.isDone()) {
			this.search.step(EXPANSIONS_PER_TICK);
			if (!this.search.isDone()) {
				return Result.RUNNING;
			}
			PathResult result = this.search.result();
			this.lastExpanded = result.expandedNodes();
			if (!result.found()) {
				this.failure = "no path (" + result.reason() + ")";
				return Result.FAILED;
			}
			this.path = result.moves();
			this.index = 0;
			resetMoveTracking();
			this.pillar = null;
			if (this.path.isEmpty()) {
				return Result.ARRIVED;
			}
		}

		for (int guard = 0; guard < 8; guard++) {
			if (this.index >= this.path.size()) {
				return Result.ARRIVED;
			}
			PathMove move = this.path.get(this.index);
			BlockPos feet = player.blockPosition();
			if (player.onGround() && !atDestination(feet, move)) {
				int ahead = catchUpIndex(feet);
				if (ahead > this.index) {
					this.index = ahead;
					resetMoveTracking();
					move = this.path.get(this.index);
				}
			}
			if (atDestination(feet, move) && player.onGround()) {
				Result advanced = advance(ctx);
				if (advanced == Result.ARRIVED) {
					return Result.ARRIVED;
				}
				continue;
			}

			boolean atOrigin = feet.getX() == move.fromX() && feet.getY() == move.fromY() && feet.getZ() == move.fromZ();
			if (!atOrigin && !offPathAllowed(player, move, feet)) {
				return requestReplan(ctx, "off path at " + format(feet));
			}

			if (this.breakMoveIndex != this.index) {
				this.breakMoveIndex = this.index;
				this.pendingBreaks.clear();
				for (BlockTarget target : move.breaks()) {
					if (!ctx.level().getBlockState(pos(target)).isAir()) {
						this.pendingBreaks.add(target);
					}
				}
				String invalid = validate(ctx, move);
				if (invalid != null) {
					return requestReplan(ctx, invalid);
				}
				this.afterBreakPause = 0;
			}
			if (this.afterBreakPause > 0) {
				this.afterBreakPause--;
				return Result.RUNNING;
			}

			if (!this.pendingBreaks.isEmpty() || this.mining != null) {
				Result mined = tickMining(ctx);
				if (mined != null) {
					return mined;
				}
				return Result.RUNNING;
			}

			if (move.type() == MoveType.PILLAR_UP) {
				if (this.pillar == null) {
					if (ctx.keys.isBusy()) {
						return Result.RUNNING;
					}
					this.pillar = new PillarHelper(move.fromX(), move.fromY(), move.fromZ());
				}
				PillarHelper.Status status = this.pillar.tick(ctx);
				if (status == PillarHelper.Status.RUNNING) {
					return Result.RUNNING;
				}
				if (status == PillarHelper.Status.FAILED) {
					String why = this.pillar.failure();
					this.pillar = null;
					return requestReplan(ctx, "pillar failed: " + why);
				}
				this.pillar = null;
				Result advanced = advance(ctx);
				if (advanced == Result.ARRIVED) {
					return Result.ARRIVED;
				}
				continue;
			}

			return walk(ctx, move, player);
		}
		return Result.RUNNING;
	}

	/** Handles the mining action for pending obstacles; returns null while it owns the tick. */
	private Result tickMining(TaskContext ctx) {
		if (this.mining == null) {
			if (ctx.keys.isBusy()) {
				return null;
			}
			BlockTarget target = this.pendingBreaks.get(0);
			BlockPos targetPos = pos(target);
			if (ctx.level().getBlockState(targetPos).isAir()) {
				this.pendingBreaks.remove(0);
				return null;
			}
			this.mining = new MiningAction(targetPos);
		}
		MiningAction.Status status = this.mining.tick(ctx);
		if (status == MiningAction.Status.RUNNING) {
			return null;
		}
		if (status == MiningAction.Status.FAILED) {
			String why = this.mining.failure();
			this.mining = null;
			return requestReplan(ctx, "mining failed: " + why);
		}
		this.mining = null;
		if (!this.pendingBreaks.isEmpty()) {
			this.pendingBreaks.remove(0);
		}
		resetMoveTracking();
		this.afterBreakPause = ctx.timing.breakPauseTicks();
		return null;
	}

	/**
	 * Steers the player toward a look-ahead point on the route. The camera
	 * aims along the route with a small low-frequency sway, and the keys pick
	 * the WASD combination whose world direction is closest to the route while
	 * the next fraction of a second stays inside the planned path columns.
	 */
	private Result walk(TaskContext ctx, PathMove move, LocalPlayer player) {
		this.moveTicks++;
		if (this.moveTicks > MAX_MOVE_TICKS) {
			return requestReplan(ctx, "move timed out");
		}
		traceRope(player);

		double px = player.getX();
		double pz = player.getZ();
		double steerDx = this.steerX - px;
		double steerDz = this.steerZ - pz;
		float travelYaw;
		if (Math.hypot(steerDx, steerDz) > 0.12) {
			travelYaw = LookMath.yaw(steerDx, 0.0, steerDz);
		} else if (this.yawDirX != 0.0 || this.yawDirZ != 0.0) {
			travelYaw = LookMath.yaw(this.yawDirX, 0.0, this.yawDirZ);
		} else {
			travelYaw = this.lastAimYaw;
		}
		this.lastAimYaw = travelYaw;

		updateSway(ctx);
		boolean drives = move.type() == MoveType.WALK || move.type() == MoveType.MINE
				|| move.type() == MoveType.ASCEND || move.type() == MoveType.DESCEND;
		if (drives) {
			double yawDx = this.yawX - player.getX();
			double yawDz = this.yawZ - player.getZ();
			float aimBase = Math.hypot(yawDx, yawDz) > 0.12
					? LookMath.yaw(yawDx, 0.0, yawDz)
					: travelYaw;
			float aimYaw = aimBase + (float) this.yawSway;
			float aimPitch = (float) Math.max(-20.0, Math.min(65.0, terrainPitch(player)
					+ this.pitchSway + this.glanceOffset));
			ctx.aim.request(aimYaw, aimPitch);
		}

		boolean forward = false;
		boolean backward = false;
		boolean left = false;
		boolean right = false;
		boolean jump = false;
		boolean sprint = false;
		double inputDirX = 0.0;
		double inputDirZ = 0.0;
		if (drives) {
			int choice = chooseKeys(player, travelYaw);
			switch (choice) {
				case 0 -> forward = true;
				case 1 -> {
					forward = true;
					left = true;
				}
				case 2 -> {
					forward = true;
					right = true;
				}
				case 3 -> left = true;
				case 4 -> right = true;
				default -> {
				}
			}
			if (choice >= 0) {
				double[] input = keyDirection(player.getYRot(), choice);
				inputDirX = input[0];
				inputDirZ = input[1];
			}
			if (move.type() == MoveType.ASCEND && player.onGround()) {
				double tx = move.toX() + 0.5 - px;
				double tz = move.toZ() + 0.5 - pz;
				double horizontal = Math.hypot(tx, tz);
				double inv = horizontal > 1.0e-6 ? 1.0 / horizontal : 0.0;
				double towardSpeed = (player.getDeltaMovement().x * tx + player.getDeltaMovement().z * tz) * inv;
				double inputToward = (inputDirX * tx + inputDirZ * tz) * inv;
				jump = horizontal <= JUMP_DISTANCE
						&& (towardSpeed > 0.08 || (horizontal <= JUMP_RECOVER_DISTANCE && inputToward > 0.5));
			}
			sprint = forward && hasRunway();
		}
		ctx.keys.forward(forward);
		ctx.keys.backward(backward);
		ctx.keys.left(left);
		ctx.keys.right(right);
		ctx.keys.jump(jump);
		ctx.keys.sprint(sprint);

		if (drives && stuck(player, forward || left || right)) {
			return requestReplan(ctx, "stuck at " + format(player.blockPosition()));
		}
		return Result.RUNNING;
	}

	/**
	 * Walks the remaining path from the player's current position and records
	 * the steering point, the camera point, and the ground point used for
	 * pitch. Past the end of the path each point extends along the last
	 * segment so the bearing stays stable on the final approach.
	 */
	private void traceRope(LocalPlayer player) {
		double rx = player.getX();
		double ry = player.getY();
		double rz = player.getZ();
		double dirX = 0.0;
		double dirZ = 0.0;
		double steerRemain = STEER_LOOKAHEAD;
		double yawRemain = YAW_LOOKAHEAD;
		double pitchRemain = PITCH_LOOKAHEAD;
		boolean haveSteer = false;
		boolean haveYaw = false;
		boolean havePitch = false;
		int end = Math.min(this.path.size(), this.index + 12);
		for (int i = this.index; i < end; i++) {
			PathMove move = this.path.get(i);
			if (move.toX() == move.fromX() && move.toZ() == move.fromZ()) {
				ry = move.toY();
				continue;
			}
			double nx = move.toX() + 0.5;
			double ny = move.toY();
			double nz = move.toZ() + 0.5;
			double dx = nx - rx;
			double dz = nz - rz;
			double length = Math.hypot(dx, dz);
			if (length < 1.0e-6) {
				ry = ny;
				continue;
			}
			dirX = dx / length;
			dirZ = dz / length;
			if (!haveSteer) {
				if (steerRemain <= length) {
					double t = steerRemain / length;
					this.steerX = rx + dx * t;
					this.steerZ = rz + dz * t;
					haveSteer = true;
				} else {
					steerRemain -= length;
				}
			}
			if (!haveYaw) {
				if (yawRemain <= length) {
					double t = yawRemain / length;
					this.yawX = rx + dx * t;
					this.yawZ = rz + dz * t;
					this.yawDirX = dirX;
					this.yawDirZ = dirZ;
					haveYaw = true;
				} else {
					yawRemain -= length;
				}
			}
			if (!havePitch) {
				if (pitchRemain <= length) {
					double t = pitchRemain / length;
					this.pitchX = rx + dx * t;
					this.pitchY = ry + (ny - ry) * t;
					this.pitchZ = rz + dz * t;
					havePitch = true;
				} else {
					pitchRemain -= length;
				}
			}
			rx = nx;
			ry = ny;
			rz = nz;
			if (haveSteer && haveYaw && havePitch) {
				break;
			}
		}
		if (dirX == 0.0 && dirZ == 0.0) {
			PathMove move = this.path.get(this.index);
			this.steerX = move.toX() + 0.5;
			this.steerZ = move.toZ() + 0.5;
			this.yawX = this.steerX;
			this.yawZ = this.steerZ;
			this.yawDirX = 0.0;
			this.yawDirZ = 0.0;
			this.pitchX = this.steerX;
			this.pitchY = move.toY();
			this.pitchZ = this.steerZ;
			return;
		}
		if (!haveSteer) {
			this.steerX = rx + dirX * steerRemain;
			this.steerZ = rz + dirZ * steerRemain;
		}
		if (!haveYaw) {
			this.yawX = rx + dirX * yawRemain;
			this.yawZ = rz + dirZ * yawRemain;
			this.yawDirX = dirX;
			this.yawDirZ = dirZ;
		}
		if (!havePitch) {
			this.pitchX = rx + dirX * pitchRemain;
			this.pitchY = ry;
			this.pitchZ = rz + dirZ * pitchRemain;
		}
	}

	/** Picks the key combination closest to the route that stays on planned columns. */
	private int chooseKeys(LocalPlayer player, float travelYaw) {
		float yaw = player.getYRot();
		float error = LookMath.delta(yaw, travelYaw);
		double speed = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z);
		double lead = Math.max(0.65, Math.min(1.0, 0.45 + speed * 1.4));
		int best = -1;
		double bestScore = Double.MAX_VALUE;
		for (int candidate = 0; candidate < KEY_OFFSETS.length; candidate++) {
			double diff = Math.abs(LookMath.wrapDegrees((float) (error - KEY_OFFSETS[candidate])));
			if (diff > 100.0) {
				continue;
			}
			double score = diff + (candidate == 0 ? -0.01 : 0.0);
			if (score >= bestScore) {
				continue;
			}
			double[] dir = keyDirection(yaw, candidate);
			if (!directionClear(player, dir[0], dir[1], lead)) {
				continue;
			}
			bestScore = score;
			best = candidate;
		}
		return best;
	}

	/** World-space unit heading of a key combination at the given camera yaw. */
	private static double[] keyDirection(float yaw, int candidate) {
		double radians = Math.toRadians(yaw + KEY_OFFSETS[candidate]);
		return new double[] {-Math.sin(radians), Math.cos(radians)};
	}

	private boolean directionClear(LocalPlayer player, double ux, double uz, double lead) {
		double px = player.getX();
		double pz = player.getZ();
		for (double fraction : DIRECTION_SAMPLES) {
			double distance = lead * fraction;
			int cx = (int) Math.floor(px + ux * distance);
			int cz = (int) Math.floor(pz + uz * distance);
			if (!columnAllowed(cx, cz, player)) {
				return false;
			}
		}
		return true;
	}

	private boolean columnAllowed(int cx, int cz, LocalPlayer player) {
		if (cx == (int) Math.floor(player.getX()) && cz == (int) Math.floor(player.getZ())) {
			return true;
		}
		int end = Math.min(this.path.size(), this.index + 4);
		for (int i = this.index; i < end; i++) {
			PathMove move = this.path.get(i);
			if (move.toX() == cx && move.toZ() == cz) {
				return true;
			}
			if (move.fromX() == cx && move.fromZ() == cz) {
				return true;
			}
			if (move.isDiagonal()) {
				if (move.toX() == cx && move.fromZ() == cz) {
					return true;
				}
				if (move.fromX() == cx && move.toZ() == cz) {
					return true;
				}
			}
		}
		return false;
	}

	private float terrainPitch(LocalPlayer player) {
		double dx = this.pitchX - player.getX();
		double dz = this.pitchZ - player.getZ();
		double dy = this.pitchY + PITCH_LIFT - player.getEyeY();
		if (Math.hypot(dx, dz) < 0.25) {
			return 15.0f;
		}
		return LookMath.pitch(dx, dy, dz);
	}

	private void updateSway(TaskContext ctx) {
		SplittableRandom random = ctx.timing.random();
		this.yawSway = clamp(this.yawSway * 0.95 + (random.nextDouble() - 0.5) * 0.34,
				-YAW_SWAY_LIMIT, YAW_SWAY_LIMIT);
		this.pitchSway = clamp(this.pitchSway * 0.94 + (random.nextDouble() - 0.5) * 0.55,
				-PITCH_SWAY_LIMIT, PITCH_SWAY_LIMIT);
		if (this.glanceTicks > 0) {
			this.glanceTicks--;
			if (this.glanceTicks == 0) {
				this.glanceTarget = 0.0;
			}
		} else if (this.glanceCooldown > 0) {
			this.glanceCooldown--;
		} else {
			this.glanceCooldown = ctx.timing.range(30, 110);
			this.glanceTarget = (random.nextBoolean() ? 1.0 : -1.0) * ctx.timing.range(2.5, 7.0);
			this.glanceTicks = ctx.timing.range(6, 16);
		}
		this.glanceOffset += (this.glanceTarget - this.glanceOffset) * 0.18;
	}

	private boolean stuck(LocalPlayer player, boolean driving) {
		if (!driving || !player.onGround()) {
			this.anchorX = Double.NaN;
			this.stuckTicks = 0;
			return false;
		}
		if (Double.isNaN(this.anchorX)) {
			this.anchorX = player.getX();
			this.anchorZ = player.getZ();
			this.stuckTicks = 0;
			return false;
		}
		double dx = player.getX() - this.anchorX;
		double dz = player.getZ() - this.anchorZ;
		if (dx * dx + dz * dz > 0.08 * 0.08) {
			this.anchorX = player.getX();
			this.anchorZ = player.getZ();
			this.stuckTicks = 0;
			return false;
		}
		this.stuckTicks++;
		return this.stuckTicks > MAX_STUCK_TICKS;
	}

	/** Sprint on stretches with a few clear moves ahead; walk into tight spots. */
	private boolean hasRunway() {
		int horizontal = 0;
		int end = Math.min(this.path.size(), this.index + 5);
		for (int i = this.index; i < end; i++) {
			PathMove move = this.path.get(i);
			if (move.type() == MoveType.PILLAR_UP || move.type() == MoveType.MINE_DOWN || move.needsBreaks()) {
				break;
			}
			horizontal++;
		}
		return horizontal >= 3;
	}

	private static boolean atDestination(BlockPos feet, PathMove move) {
		return feet.getX() == move.toX() && feet.getY() == move.toY() && feet.getZ() == move.toZ();
	}

	/** Returns a later waypoint index already reached, for example by landing past a step. */
	private int catchUpIndex(BlockPos feet) {
		int limit = Math.min(this.path.size() - 1, this.index + 5);
		for (int ahead = limit; ahead > this.index; ahead--) {
			PathMove later = this.path.get(ahead);
			if (later.toX() != feet.getX() || later.toY() != feet.getY() || later.toZ() != feet.getZ()) {
				continue;
			}
			boolean skippable = true;
			for (int k = this.index; k < ahead; k++) {
				PathMove skipped = this.path.get(k);
				if (skipped.needsBreaks() || skipped.type() == MoveType.PILLAR_UP
						|| skipped.type() == MoveType.MINE_DOWN) {
					skippable = false;
					break;
				}
			}
			if (skippable) {
				return ahead;
			}
		}
		return this.index;
	}

	/**
	 * True while the player's current cell is still a reasonable place to
	 * steer from for this move: mid-jump over a step, mid-fall down a drop,
	 * pillaring, or a same-level slide onto a standable neighbor beside the
	 * planned line.
	 */
	private boolean offPathAllowed(LocalPlayer player, PathMove move, BlockPos feet) {
		if (!player.onGround()) {
			return switch (move.type()) {
				case ASCEND, DESCEND, MINE_DOWN -> true;
				case PILLAR_UP -> this.pillar != null
						|| (feet.getX() == move.fromX() && feet.getZ() == move.fromZ());
				default -> false;
			};
		}
		if (move.type() == MoveType.PILLAR_UP && this.pillar != null) {
			return true;
		}
		if (feet.getY() != move.fromY()) {
			return false;
		}
		if (!this.world.isSupport(feet.getX(), feet.getY() - 1, feet.getZ())
				|| this.world.isDangerous(feet.getX(), feet.getY() - 1, feet.getZ())
				|| !this.world.isPassable(feet.getX(), feet.getY(), feet.getZ())
				|| !this.world.isPassable(feet.getX(), feet.getY() + 1, feet.getZ())) {
			return false;
		}
		double dx = move.toX() - move.fromX();
		double dz = move.toZ() - move.fromZ();
		double px = player.getX() - (move.fromX() + 0.5);
		double pz = player.getZ() - (move.fromZ() + 0.5);
		double lengthSq = dx * dx + dz * dz;
		double t = lengthSq < 1.0e-9 ? 0.0 : Math.max(0.0, Math.min(1.0, (px * dx + pz * dz) / lengthSq));
		return Math.hypot(px - dx * t, pz - dz * t) <= 1.2;
	}

	private Result advance(TaskContext ctx) {
		if (this.mining != null) {
			this.mining.cancel(ctx);
			this.mining = null;
		}
		this.pillar = null;
		this.index++;
		resetMoveTracking();
		return this.index >= this.path.size() ? Result.ARRIVED : Result.RUNNING;
	}

	private Result requestReplan(TaskContext ctx, String why) {
		if (this.mining != null) {
			this.mining.cancel(ctx);
			this.mining = null;
		}
		this.pillar = null;
		this.pendingBreaks.clear();
		this.path = List.of();
		this.index = 0;
		resetMoveTracking();
		this.replanReason = why;
		this.replans++;
		if (this.replans > MAX_REPLANS) {
			this.failure = why + " (after " + this.replans + " replans)";
			return Result.FAILED;
		}
		if (ctx.player().onGround()) {
			beginSearch(ctx.player().blockPosition());
			this.needReplan = false;
		} else {
			this.needReplan = true;
		}
		return Result.RUNNING;
	}

	private String validate(TaskContext ctx, PathMove move) {
		ClientLevel level = ctx.level();
		for (BlockTarget target : move.breaks()) {
			BlockPos pos = pos(target);
			if (level.getBlockState(pos).isAir()) {
				continue;
			}
			if (!this.world.isBreakable(pos.getX(), pos.getY(), pos.getZ())
					|| this.world.isDangerous(pos.getX(), pos.getY(), pos.getZ())) {
				return "obstacle at " + format(pos) + " changed";
			}
		}
		switch (move.type()) {
			case WALK, MINE -> {
				if (!open(move, move.toX(), move.toY(), move.toZ())
						|| !open(move, move.toX(), move.toY() + 1, move.toZ())) {
					return "destination " + format(move.toX(), move.toY(), move.toZ()) + " is blocked";
				}
				if (!this.world.isSupport(move.toX(), move.toY() - 1, move.toZ())
						|| this.world.isDangerous(move.toX(), move.toY() - 1, move.toZ())) {
					return "floor under " + format(move.toX(), move.toY(), move.toZ()) + " is gone";
				}
				if (move.isDiagonal()) {
					int cx = move.fromX() + (move.toX() - move.fromX());
					int cz = move.fromZ();
					if (!cornerOpen(move, cx, move.fromY(), cz) || !cornerOpen(move, move.fromX(), move.fromY(), move.toZ())) {
						return "diagonal corner is blocked";
					}
				}
			}
			case ASCEND -> {
				if (!open(move, move.fromX(), move.fromY() + 1, move.fromZ())) {
					return "no room to jump at " + format(move.fromX(), move.fromY(), move.fromZ());
				}
				if (!this.world.isSupport(move.toX(), move.fromY(), move.toZ()) || this.world.isDangerous(move.toX(), move.fromY(), move.toZ())) {
					return "step at " + format(move.toX(), move.toY(), move.toZ()) + " is gone";
				}
				if (!open(move, move.toX(), move.toY(), move.toZ()) || !open(move, move.toX(), move.toY() + 1, move.toZ())) {
					return "step destination is blocked";
				}
			}
			case DESCEND -> {
				if (!this.world.isSupport(move.toX(), move.toY() - 1, move.toZ())
						|| this.world.isDangerous(move.toX(), move.toY() - 1, move.toZ())) {
					return "landing at " + format(move.toX(), move.toY(), move.toZ()) + " is gone";
				}
				for (int y = move.fromY() - 1; y >= move.toY(); y--) {
					if (!this.world.isPassable(move.toX(), y, move.toZ())
							|| !this.world.isPassable(move.toX(), y + 1, move.toZ())) {
						return "drop path is blocked";
					}
				}
			}
			case MINE_DOWN -> {
				if (!this.world.isSupport(move.toX(), move.toY() - 1, move.toZ())
						|| this.world.isDangerous(move.toX(), move.toY() - 1, move.toZ())) {
					return "shaft floor is gone";
				}
				if (!open(move, move.toX(), move.toY(), move.toZ()) || !open(move, move.toX(), move.toY() + 1, move.toZ())) {
					return "shaft is blocked";
				}
			}
			case PILLAR_UP -> {
				if (!open(move, move.toX(), move.toY(), move.toZ()) || !open(move, move.toX(), move.toY() + 1, move.toZ())) {
					return "pillar headroom is blocked";
				}
				if (!this.world.hasScaffold()) {
					return "no scaffold block available";
				}
			}
		}
		return null;
	}

	private boolean open(PathMove move, int x, int y, int z) {
		if (this.world.isPassable(x, y, z)) {
			return true;
		}
		for (BlockTarget target : move.breaks()) {
			if (target.x() == x && target.y() == y && target.z() == z) {
				return true;
			}
		}
		return false;
	}

	private boolean cornerOpen(PathMove move, int x, int y, int z) {
		return open(move, x, y, z) && open(move, x, y + 1, z)
				&& this.world.isSupport(x, y - 1, z) && !this.world.isDangerous(x, y - 1, z);
	}

	private static double clamp(double value, double min, double max) {
		return Math.max(min, Math.min(max, value));
	}

	private static BlockPos pos(BlockTarget target) {
		return new BlockPos(target.x(), target.y(), target.z());
	}

	private static String format(BlockPos pos) {
		return format(pos.getX(), pos.getY(), pos.getZ());
	}

	private static String format(int x, int y, int z) {
		return x + " " + y + " " + z;
	}

	public void cancel(TaskContext ctx) {
		if (this.mining != null) {
			this.mining.cancel(ctx);
			this.mining = null;
		}
		this.pillar = null;
		this.pendingBreaks.clear();
	}

	public String failure() {
		return this.failure;
	}

	/** Node expansions of the most recently completed search. */
	public int lastExpanded() {
		return this.lastExpanded;
	}

	public String detail() {
		if (this.failure != null) {
			return this.failure;
		}
		if (this.needReplan) {
			return "replanning: " + this.replanReason;
		}
		if (this.search != null && !this.search.isDone()) {
			return "searching";
		}
		if (this.pillar != null) {
			return "pillaring at " + format(this.path.get(this.index).toX(), this.path.get(this.index).toY(), this.path.get(this.index).toZ());
		}
		if (this.mining != null) {
			return "mining " + format(this.mining.target());
		}
		if (this.index < this.path.size()) {
			return "move " + (this.index + 1) + "/" + this.path.size() + " " + this.path.get(this.index).type();
		}
		return "idle";
	}
}
