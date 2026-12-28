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
 * incremental (a bounded number of node expansions per tick). Movement keeps
 * the forward key only while the camera is roughly aligned with the next
 * waypoint, so every turn happens through the ordinary mouse path before the
 * player walks in the new direction.
 */
public final class PathFollower {
	public enum Result { RUNNING, ARRIVED, FAILED }

	private static final int EXPANSIONS_PER_TICK = 350;
	private static final int MAX_REPLANS = 12;
	private static final float ALIGN_DEGREES = 28.0f;
	private static final float SPRINT_ALIGN_DEGREES = 4.5f;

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

	private int pauseTicks;
	private int afterBreakPause;
	private int moveTicks;
	private int stuckTicks;
	private BlockPos stuckReference;
	private int breakMoveIndex = -1;
	private final List<BlockTarget> pendingBreaks = new ArrayList<>();
	private MiningAction mining;
	private PillarHelper pillar;

	private int lookStart = -1;
	private int lookEnd = -1;
	private double lookDirX;
	private double lookDirZ;
	private double lookAhead;
	private float lookYawOffset;
	private float lookPitch;
	private float moveYaw;
	private boolean sprintPlanned;
	private int straightRun;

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
		this.pauseTicks = 0;
		this.afterBreakPause = 0;
		this.moveTicks = 0;
		this.stuckTicks = 0;
		this.stuckReference = null;
		this.breakMoveIndex = -1;
		this.pendingBreaks.clear();
		resetLook();
		this.pillar = null;
	}

	private void resetLook() {
		this.lookStart = -1;
		this.lookEnd = -1;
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
		if (this.pauseTicks > 0) {
			this.pauseTicks--;
			return Result.RUNNING;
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
			this.moveTicks = 0;
			this.stuckTicks = 0;
			this.stuckReference = null;
			this.breakMoveIndex = -1;
			this.pendingBreaks.clear();
			this.afterBreakPause = 0;
			resetLook();
			this.mining = null;
			this.pillar = null;
			if (this.path.isEmpty()) {
				return Result.ARRIVED;
			}
		}

		for (int guard = 0; guard < 4; guard++) {
			if (this.index >= this.path.size()) {
				return Result.ARRIVED;
			}
			PathMove move = this.path.get(this.index);
			BlockPos feet = player.blockPosition();
			boolean atDestination = feet.getX() == move.toX() && feet.getY() == move.toY() && feet.getZ() == move.toZ();
			if (atDestination && player.onGround()) {
				Result advanced = advance(ctx);
				if (advanced == Result.ARRIVED) {
					return Result.ARRIVED;
				}
				if (this.pauseTicks > 0) {
					return Result.RUNNING;
				}
				continue;
			}

			boolean atOrigin = feet.getX() == move.fromX() && feet.getY() == move.fromY() && feet.getZ() == move.fromZ();
			if (!atOrigin) {
				boolean falling = !player.onGround()
						&& (move.type() == MoveType.DESCEND || move.type() == MoveType.MINE_DOWN);
				boolean pillaring = move.type() == MoveType.PILLAR_UP && this.pillar != null;
				if (!falling && !pillaring) {
					return requestReplan(ctx, "off path at " + format(feet));
				}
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
				if (this.pauseTicks > 0) {
					return Result.RUNNING;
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
		this.afterBreakPause = ctx.timing.breakPauseTicks();
		this.moveTicks = 0;
		this.stuckTicks = 0;
		this.stuckReference = null;
		return null;
	}

	private Result walk(TaskContext ctx, PathMove move, LocalPlayer player) {
		this.moveTicks++;
		if (this.moveTicks > 500) {
			return requestReplan(ctx, "move timed out");
		}
		if (this.lookStart < 0 || this.index < this.lookStart || this.index > this.lookEnd) {
			beginLegLook(ctx, move);
		}

		double dx = move.toX() + 0.5 - player.getX();
		double dz = move.toZ() + 0.5 - player.getZ();
		double horizontal = Math.hypot(dx, dz);
		double lookTargetX = move.toX() + 0.5 + this.lookDirX * this.lookAhead;
		double lookTargetZ = move.toZ() + 0.5 + this.lookDirZ * this.lookAhead;
		double aimDx = lookTargetX - player.getX();
		double aimDz = lookTargetZ - player.getZ();
		float baseYaw = Math.hypot(aimDx, aimDz) > 0.05 ? LookMath.yaw(aimDx, 0.0, aimDz) : this.moveYaw;
		float desiredYaw = baseYaw + this.lookYawOffset;
		if (move.type() != MoveType.MINE_DOWN) {
			ctx.aim.request(desiredYaw, this.lookPitch);
		}
		float yawError = Math.abs(LookMath.delta(player.getYRot(), desiredYaw));
		boolean aligned = yawError <= ALIGN_DEGREES;

		boolean forward = false;
		boolean backward = false;
		boolean jump = false;
		boolean sprint = false;
		switch (move.type()) {
			case WALK, MINE -> {
				forward = aligned;
				if (this.index == this.path.size() - 1 && horizontal < 0.32) {
					forward = false;
				}
				sprint = forward && this.sprintPlanned && this.straightRun >= 3
						&& this.index < this.lookEnd && !move.needsBreaks()
						&& yawError < SPRINT_ALIGN_DEGREES && ctx.aim.isQuiet() && ctx.aim.quietTicks() >= 2;
			}
			case ASCEND -> {
				forward = aligned;
				jump = aligned && player.onGround() && horizontal <= 1.28;
			}
			case DESCEND -> {
				if (player.onGround()) {
					forward = aligned && horizontal > 0.12;
				} else {
					double vx = player.getDeltaMovement().x;
					double vz = player.getDeltaMovement().z;
					double inv = horizontal > 1.0e-4 ? 1.0 / horizontal : 0.0;
					double toward = (vx * dx + vz * dz) * inv;
					if (horizontal > 0.55) {
						forward = aligned;
					} else if (toward > 0.025) {
						backward = aligned;
					} else if (toward < -0.025 && horizontal > 0.15) {
						forward = aligned;
					}
				}
			}
			case MINE_DOWN, PILLAR_UP -> {
				// No movement keys while dropping down a shaft or pillaring.
			}
		}
		ctx.keys.forward(forward);
		ctx.keys.backward(backward);
		ctx.keys.jump(jump);
		ctx.keys.sprint(sprint);

		BlockPos feet = player.blockPosition();
		if (this.stuckReference == null || !this.stuckReference.equals(feet)) {
			this.stuckReference = feet;
			this.stuckTicks = 0;
		} else {
			this.stuckTicks++;
		}
		if (player.onGround() && forward && this.stuckTicks > 30) {
			return requestReplan(ctx, "stuck near " + format(feet));
		}
		return Result.RUNNING;
	}

	/**
	 * Starts aiming for one leg of the path. Consecutive moves that share a
	 * type, a level and a horizontal direction are one leg, so the sampled
	 * pitch and any sway offset stay fixed until the path really turns or
	 * changes movement type. Each move aims a little ahead of its destination
	 * along the leg direction, which keeps the line steady and still corrects
	 * drift back toward the block centers.
	 */
	private void beginLegLook(TaskContext ctx, PathMove move) {
		this.lookStart = this.index;
		int end = this.index;
		boolean straight = move.type() == MoveType.WALK
				&& !move.needsBreaks() && move.toY() == move.fromY();
		if (straight) {
			int dx = move.toX() - move.fromX();
			int dz = move.toZ() - move.fromZ();
			for (int i = this.index + 1; i < this.path.size(); i++) {
				PathMove previous = this.path.get(i - 1);
				PathMove next = this.path.get(i);
				if (next.type() != MoveType.WALK || next.needsBreaks() || next.toY() != next.fromY()) {
					break;
				}
				if (next.fromX() != previous.toX() || next.fromZ() != previous.toZ()) {
					break;
				}
				if (next.toX() - next.fromX() != dx || next.toZ() - next.fromZ() != dz) {
					break;
				}
				end = i;
			}
		}
		this.lookEnd = end;
		double dirX = move.toX() - move.fromX();
		double dirZ = move.toZ() - move.fromZ();
		double length = Math.hypot(dirX, dirZ);
		if (length > 1.0e-6) {
			dirX /= length;
			dirZ /= length;
		}
		this.lookDirX = dirX;
		this.lookDirZ = dirZ;
		this.lookAhead = switch (move.type()) {
			case WALK -> 1.6;
			case MINE -> 1.2;
			case ASCEND -> 0.6;
			default -> 0.0;
		};
		this.moveYaw = LookMath.yaw(move.toX() - move.fromX(), 0.0, move.toZ() - move.fromZ());
		// A straight leg keeps its exact direction so the head does not sway
		// while the body covers several blocks. Short turning or vertical moves
		// carry a small sampled offset without accumulating lateral drift.
		this.lookYawOffset = straight ? 0.0f : (float) ctx.timing.range(-0.8, 0.8);
		this.lookPitch = (float) switch (move.type()) {
			case DESCEND -> ctx.timing.range(12.0, 26.0);
			case ASCEND -> ctx.timing.range(2.0, 9.0);
			default -> ctx.timing.range(5.0, 13.0);
		};
		this.straightRun = straight ? end - this.index + 1 : 0;
		this.sprintPlanned = this.straightRun >= 3 && ctx.timing.chance(0.7);
	}

	private Result advance(TaskContext ctx) {
		if (this.mining != null) {
			this.mining.cancel(ctx);
			this.mining = null;
		}
		this.pillar = null;
		this.index++;
		this.moveTicks = 0;
		this.stuckTicks = 0;
		this.stuckReference = null;
		this.breakMoveIndex = -1;
		this.pendingBreaks.clear();
		this.afterBreakPause = 0;
		if (this.index >= this.path.size()) {
			return Result.ARRIVED;
		}
		this.pauseTicks = ctx.timing.chance(0.35) ? ctx.timing.segmentPauseTicks() : 0;
		return Result.RUNNING;
	}

	private Result requestReplan(TaskContext ctx, String why) {
		if (this.mining != null) {
			this.mining.cancel(ctx);
			this.mining = null;
		}
		this.pillar = null;
		this.pendingBreaks.clear();
		this.breakMoveIndex = -1;
		this.afterBreakPause = 0;
		this.pauseTicks = 0;
		this.path = List.of();
		this.index = 0;
		resetLook();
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
