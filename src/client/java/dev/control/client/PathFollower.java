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
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;

/**
 * Follows a planned list of block moves on the client. The search itself is
 * incremental (a bounded number of node expansions per tick).
 *
 * <p>Movement works the way a player walks a route: the forward key stays
 * down and the mouse turns the camera toward the direction of travel. The
 * heading target is refreshed only when the route turns or the player drifts
 * off course, then held steady so the camera rests between corrections instead
 * of tracing the path every tick. Step-ups become jumps, drops are run off the
 * edge, and deep water is crossed by holding jump to swim at the surface.
 */
public final class PathFollower {
	public enum Result { RUNNING, ARRIVED, FAILED }

	private static final int EXPANSIONS_PER_TICK = 500;
	private static final int MAX_REPLANS = 8;
	private static final int MAX_MOVE_TICKS = 240;
	private static final int MAX_STUCK_TICKS = 20;

	/** Distance along the route used to pick the steering bearing. */
	private static final double HEADING_LOOKAHEAD = 2.4;
	/** Distance along the route used to read the upcoming slope. */
	private static final double PITCH_LOOKAHEAD = 5.0;
	/** Heading error that triggers a normal correction once the hold expires. */
	private static final double HEADING_DEADBAND = 4.5;
	/** Larger route turns are followed without waiting for the hold. */
	private static final double HEADING_TURN = 22.0;
	private static final double PITCH_DEADBAND = 3.0;
	private static final double PITCH_TURN = 9.0;
	/** Slight downward rest angle; slopes tilt it up or down. */
	private static final float BASE_PITCH = 4.0f;
	private static final double MIN_PITCH = -28.0;
	private static final double MAX_PITCH = 32.0;

	/** Camera yaw error at which movement keys stop pointing along the route. */
	private static final double FORWARD_ERROR = 24.0;
	private static final double STRAFE_FORWARD_ERROR = 68.0;
	private static final double STRAFE_ERROR = 112.0;
	/** Yaw error above which sprinting pauses while turning. */
	private static final double SPRINT_ERROR = 20.0;

	/** Distance to a step-up target at which a jump starts. */
	private static final double JUMP_DISTANCE = 1.35;
	/** Distance at which a stop against a step still triggers a jump. */
	private static final double JUMP_RECOVER_DISTANCE = 1.05;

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

	/** Held camera target, refreshed only when the route changes or drifts. */
	private float headingYaw;
	private float headingPitch;
	private boolean headingReady;
	private int headingHold;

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
		this.headingReady = false;
		this.headingHold = 0;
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
			if (!onFooting(player)) {
				return Result.RUNNING;
			}
			beginSearch(navCell(player));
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

		boolean settled = onFooting(player);
		for (int guard = 0; guard < 8; guard++) {
			if (this.index >= this.path.size()) {
				return Result.ARRIVED;
			}
			PathMove move = this.path.get(this.index);
			BlockPos feet = navCell(player);
			if (settled && !atDestination(feet, move)) {
				int ahead = catchUpIndex(feet);
				if (ahead > this.index) {
					this.index = ahead;
					resetMoveTracking();
					move = this.path.get(this.index);
				}
			}
			if (atDestination(feet, move) && settled) {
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
	 * Walks the current move with the forward key held and the mouse steering
	 * toward the held heading. Strafing only fills in while the camera is still
	 * catching up to a turn, so straight stretches are plain W movement.
	 */
	private Result walk(TaskContext ctx, PathMove move, LocalPlayer player) {
		this.moveTicks++;
		if (this.moveTicks > MAX_MOVE_TICKS) {
			return requestReplan(ctx, "move timed out");
		}
		if (move.type() == MoveType.MINE_DOWN) {
			return Result.RUNNING;
		}
		updateHeading(ctx, player);
		ctx.aim.request(this.headingYaw, this.headingPitch);

		boolean drives = move.type() == MoveType.WALK || move.type() == MoveType.MINE
				|| move.type() == MoveType.ASCEND || move.type() == MoveType.DESCEND;
		boolean forward = false;
		boolean left = false;
		boolean right = false;
		boolean jump = false;
		boolean sprint = false;
		boolean driving = false;
		if (drives) {
			float yawError = LookMath.delta(player.getYRot(), this.headingYaw);
			double absError = Math.abs(yawError);
			if (absError <= FORWARD_ERROR) {
				forward = true;
			} else if (absError <= STRAFE_FORWARD_ERROR) {
				forward = true;
				if (yawError > 0) {
					right = true;
				} else {
					left = true;
				}
			} else if (absError <= STRAFE_ERROR) {
				if (yawError > 0) {
					right = true;
				} else {
					left = true;
				}
			}
			driving = forward || left || right;
			boolean wet = inWater(player);
			if (swimming(player)) {
				jump = true;
			}
			if (move.type() == MoveType.ASCEND) {
				if (wet) {
					// Swimming out onto a bank: keep jump held while steering
					// toward the ledge so the player climbs out at the edge.
					jump = true;
				} else if (player.onGround()) {
					double tx = move.toX() + 0.5 - player.getX();
					double tz = move.toZ() + 0.5 - player.getZ();
					double horizontal = Math.hypot(tx, tz);
					double inv = horizontal > 1.0e-6 ? 1.0 / horizontal : 0.0;
					double vx = player.getDeltaMovement().x;
					double vz = player.getDeltaMovement().z;
					double towardSpeed = (vx * tx + vz * tz) * inv;
					double inputToward = 0.0;
					if (driving) {
						double[] input = inputDirection(player.getYRot(), forward, left, right);
						inputToward = (input[0] * tx + input[1] * tz) * inv;
					}
					jump = horizontal <= JUMP_DISTANCE
							&& (towardSpeed > 0.08 || player.horizontalCollision
									|| (horizontal <= JUMP_RECOVER_DISTANCE && inputToward > 0.5));
				}
			}
			sprint = forward && !wet && absError <= SPRINT_ERROR && hasRunway();
		}
		ctx.keys.forward(forward);
		ctx.keys.backward(false);
		ctx.keys.left(left);
		ctx.keys.right(right);
		ctx.keys.jump(jump);
		ctx.keys.sprint(sprint);

		if (stuck(player, driving)) {
			return requestReplan(ctx, "stuck at " + format(player.blockPosition()));
		}
		return Result.RUNNING;
	}

	/**
	 * Refreshes the held camera target. Small drift waits for the hold timer so
	 * corrections stay sparse; real turns and slope changes update right away.
	 */
	private void updateHeading(TaskContext ctx, LocalPlayer player) {
		double[] ahead = lookAhead(player, HEADING_LOOKAHEAD);
		double dx = ahead[0] - player.getX();
		double dz = ahead[2] - player.getZ();
		float desiredYaw = Math.hypot(dx, dz) > 0.05
				? LookMath.yaw(dx, 0.0, dz)
				: this.headingYaw;
		double slope = elevationSlope();
		float desiredPitch = (float) clamp(BASE_PITCH - slope, MIN_PITCH, MAX_PITCH);
		if (!this.headingReady) {
			this.headingReady = true;
			this.headingYaw = desiredYaw;
			this.headingPitch = desiredPitch;
			this.headingHold = ctx.timing.range(3, 7);
			return;
		}
		if (this.headingHold > 0) {
			this.headingHold--;
		}
		float yawError = Math.abs(LookMath.delta(this.headingYaw, desiredYaw));
		float pitchError = Math.abs(desiredPitch - this.headingPitch);
		boolean bigTurn = yawError >= HEADING_TURN || pitchError >= PITCH_TURN;
		boolean smallTurn = this.headingHold <= 0
				&& (yawError >= HEADING_DEADBAND || pitchError >= PITCH_DEADBAND);
		if (bigTurn || smallTurn) {
			this.headingYaw = desiredYaw;
			this.headingPitch = desiredPitch;
			this.headingHold = bigTurn ? ctx.timing.range(2, 5) : ctx.timing.range(4, 9);
		}
	}

	/** Point on the remaining path at the given horizontal distance from the player. */
	private double[] lookAhead(LocalPlayer player, double distance) {
		double rx = player.getX();
		double ry = player.getY();
		double rz = player.getZ();
		double dirX = 0.0;
		double dirZ = 0.0;
		double remain = distance;
		int end = Math.min(this.path.size(), this.index + 10);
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
			if (remain <= length) {
				double t = remain / length;
				return new double[] {rx + dx * t, ry + (ny - ry) * t, rz + dz * t, remain};
			}
			remain -= length;
			rx = nx;
			ry = ny;
			rz = nz;
		}
		if (dirX == 0.0 && dirZ == 0.0) {
			PathMove move = this.path.get(this.index);
			return new double[] {move.toX() + 0.5, move.toY(), move.toZ() + 0.5, 0.0};
		}
		return new double[] {rx + dirX * remain, ry, rz + dirZ * remain, remain};
	}

	/** Upcoming slope in degrees, positive when the route climbs ahead. */
	private double elevationSlope() {
		if (this.index >= this.path.size()) {
			return 0.0;
		}
		PathMove first = this.path.get(this.index);
		double startY = first.fromY();
		double rx = first.fromX() + 0.5;
		double ry = startY;
		double rz = first.fromZ() + 0.5;
		double remain = PITCH_LOOKAHEAD;
		double travelled = 0.0;
		int end = Math.min(this.path.size(), this.index + 10);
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
			if (remain <= length) {
				double t = remain / length;
				double endY = ry + (ny - ry) * t;
				double total = travelled + remain;
				return total < 0.5 ? 0.0 : Math.toDegrees(Math.atan2(endY - startY, total));
			}
			remain -= length;
			travelled += length;
			rx = nx;
			ry = ny;
			rz = nz;
		}
		if (travelled < 0.5) {
			return 0.0;
		}
		return Math.toDegrees(Math.atan2(ry - startY, travelled));
	}

	/** World-space unit direction of the currently pressed movement keys. */
	private static double[] inputDirection(float yaw, boolean forward, boolean left, boolean right) {
		double f = forward ? 1.0 : 0.0;
		double s = (left ? 1.0 : 0.0) - (right ? 1.0 : 0.0);
		double radians = Math.toRadians(yaw);
		double ux = -Math.sin(radians) * f + Math.cos(radians) * s;
		double uz = Math.cos(radians) * f + Math.sin(radians) * s;
		double length = Math.hypot(ux, uz);
		return length > 1.0e-6 ? new double[] {ux / length, uz / length} : new double[] {0.0, 0.0};
	}

	/**
	 * Block cell used to compare the player against path moves. In a water
	 * column this is the top water cell, so a swimmer whose feet sit a little
	 * below the surface still lines up with the planned surface node.
	 */
	private BlockPos navCell(LocalPlayer player) {
		BlockPos feet = player.blockPosition();
		int x = feet.getX();
		int y = feet.getY();
		int z = feet.getZ();
		if (!this.world.isWater(x, y, z)) {
			return feet;
		}
		int top = y;
		int limit = this.world.maxY() - 1;
		while (top < limit
				&& this.world.isWater(x, top + 1, z)
				&& this.world.isPassable(x, top + 2, z)) {
			top++;
		}
		return new BlockPos(x, top, z);
	}

	/** True when the player is standing or swimming, so block progress can be read. */
	private boolean onFooting(LocalPlayer player) {
		return player.onGround() || inWater(player);
	}

	private boolean inWater(LocalPlayer player) {
		BlockPos feet = player.blockPosition();
		int x = feet.getX();
		int y = feet.getY();
		int z = feet.getZ();
		return this.world.isWater(x, y, z)
				|| this.world.isWater(x, y + 1, z)
				|| (this.world.isWater(x, y - 1, z) && this.world.isWater(x, y - 2, z));
	}

	/** Deep water where the player floats and needs jump held to swim at the surface. */
	private boolean swimming(LocalPlayer player) {
		BlockPos feet = player.blockPosition();
		int x = feet.getX();
		int y = feet.getY();
		int z = feet.getZ();
		return (this.world.isWater(x, y, z) && this.world.isWater(x, y + 1, z))
				|| (this.world.isWater(x, y, z) && this.world.isWater(x, y - 1, z));
	}

	private boolean stuck(LocalPlayer player, boolean driving) {
		if (!driving || !onFooting(player)) {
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
		if (!player.onGround() && !inWater(player)) {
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
		if (!this.world.isStandingSpot(feet.getX(), feet.getY(), feet.getZ())) {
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
		if (onFooting(ctx.player())) {
			beginSearch(navCell(ctx.player()));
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
				if (!supported(move, move.toX(), move.toY(), move.toZ())) {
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
				if (!this.world.isSupport(move.toX(), move.toY() - 1, move.toZ())
						|| this.world.isDangerous(move.toX(), move.toY() - 1, move.toZ())) {
					return "step at " + format(move.toX(), move.toY(), move.toZ()) + " is gone";
				}
				if (!open(move, move.toX(), move.toY(), move.toZ()) || !open(move, move.toX(), move.toY() + 1, move.toZ())) {
					return "step destination is blocked";
				}
			}
			case DESCEND -> {
				if (!this.world.isStandingSpot(move.toX(), move.toY(), move.toZ())) {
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

	/** Floor check for a destination, allowing cells that the move itself breaks. */
	private boolean supported(PathMove move, int x, int y, int z) {
		if (move.needsBreaks()) {
			if (this.world.isWater(x, y, z)) {
				return this.world.isWater(x, y - 1, z) && !this.world.isWater(x, y + 1, z);
			}
			return this.world.isSupport(x, y - 1, z) && !this.world.isDangerous(x, y - 1, z);
		}
		return this.world.isStandingSpot(x, y, z);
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
				&& this.world.isStandingSpot(x, y, z);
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
