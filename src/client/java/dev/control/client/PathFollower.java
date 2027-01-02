package dev.control.client;

import dev.control.core.human.GazeLayer;
import dev.control.core.human.LookMath;
import dev.control.core.path.BlockTarget;
import dev.control.core.path.Goal;
import dev.control.core.path.MoveType;
import dev.control.core.path.PathMove;
import dev.control.core.path.PathResult;
import dev.control.core.path.PathSearch;
import dev.control.core.path.PathSmoother;
import dev.control.core.path.PathSpline;
import dev.control.core.path.PathWorld;
import dev.control.core.path.Steering;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;

/**
 * Follows a planned list of block moves on the client.
 *
 * <p>The planner's cell centers are first pulled taut into straight
 * segments by {@link PathSmoother}, then rounded into a {@link PathSpline}.
 * Steering is pure pursuit toward a point a little ahead on the curve, but
 * heading targets are committed in short sampled bursts rather than tracked
 * by a servo every tick, and strafing trims residual error through bends.
 * Waypoint progress is read from the projection onto the spline, so cutting
 * rounded corners or landing past a step does not look like leaving the path.
 *
 * <p>When the player is knocked slightly off the route the controller simply
 * steers back; a fresh search only starts when the player is far off the
 * corridor, blocked for a while, or the next move became invalid. Searches
 * keep the camera alive and never reset the gaze state.
 */
public final class PathFollower {
	public enum Result { RUNNING, ARRIVED, FAILED }

	private static final int EXPANSIONS_PER_TICK = 500;
	private static final int MAX_REPLANS = 40;

	/** Base lookahead distance plus a speed term, in blocks. */
	private static final double LOOKAHEAD_BASE = 2.25;
	private static final double LOOKAHEAD_SPEED = 0.5;
	private static final double LOOKAHEAD_MIN = 2.3;
	private static final double LOOKAHEAD_MAX = 4.5;

	/** Heading corrections are committed in held bursts instead of servo tracking. */
	private static final double STEER_IMMEDIATE = 18.0;
	/**
	 * If the camera has not gone quiet a few ticks after a hold expires, commit
	 * the pending heading anyway: a long tail of tiny model corrections must
	 * never freeze steering on a stale bearing.
	 */
	private static final int STEER_OVERDUE_TICKS = 6;
	/** Step-up jumps only launch once the player is lined up with the target cell. */
	private static final double STEP_ALIGN_LATERAL = 0.17;
	/** Lateral allowance when carrying a running jump straight into the next step. */
	private static final double CARRY_ALIGN_LATERAL = 0.19;
	private static final double CARRY_ALIGN_LATERAL_DIAGONAL = 0.24;
	/** Vanilla sprinting adds this much forward speed to a jump. */
	private static final double SPRINT_JUMP_BOOST = 0.20;
	/** Look-ahead gain per block per tick of ground speed when hopping between steps. */
	private static final double CARRY_SPEED_GAIN = 3.0;
	private static final double CARRY_BASE = 0.08;
	/** The two moves after a carried step must keep heading this closely along it. */
	private static final double CARRY_DIRECTION_DOT = 0.92;
	/** How many moves ahead the steering looks for a step or drop to lean toward. */
	private static final int STEP_SCAN = 6;

	/** Smooth pitch lookahead distance, in blocks. */
	private static final double PITCH_LOOKAHEAD = 9.0;
	private static final double BASE_PITCH = 1.5;
	private static final double MIN_PITCH = -24.0;
	private static final double MAX_PITCH = 30.0;
	/** Pitch error that forces an early heading commit (terrain change). */
	private static final double PITCH_IMMEDIATE = 3.0;

	/** Corner radius used to round planner cell corners, in blocks. */
	private static final double CORNER_RADIUS = 0.72;

	/** Yaw error at which the forward key is released so the camera can turn first. */
	private static final double FORWARD_ERROR = 85.0;
	/** Residual yaw error where strafing trims the arc, with release hysteresis. */
	private static final double STRAFE_ENGAGE = 12.0;
	private static final double STRAFE_RELEASE = 5.5;
	private static final double STRAFE_MAX = 60.0;

	/** Sector of the route ahead that must be straight and clear to sprint. */
	private static final double SPRINT_LOOKAHEAD = 9.0;

	/** Distance at which the stuck recovery escalates to a local replan. */
	private static final int STUCK_TRIGGER_TICKS = 11;
	/** Consumed moves to keep before compacting the route (bounds spline rebuild cost). */
	private static final int PATH_COMPACT_THRESHOLD = 48;
	/** Colliding ticks while pressing forward on a step-up before replanning. */
	private static final int ASCEND_BLOCKED_LIMIT = 5;

	private final PathWorld world;
	private final Goal goal;
	private final PathSearch.Options options;

	private PathSearch search;
	private final List<PathMove> path = new ArrayList<>();
	private int index;
	private String failure;
	private String replanReason = "";
	private int replans;
	private boolean needReplan;

	private int afterBreakPause;
	private int moveTicks;
	private int breakMoveIndex = -1;
	private final List<BlockTarget> pendingBreaks = new ArrayList<>();
	private MiningAction mining;
	private PillarHelper pillar;

	// Smoothed route and monotonic progress along it.
	private PathSpline spline = PathSpline.EMPTY;
	private double progress;
	private double[] moveS = new double[0];

	// Steering, gaze and gait state that survives replans.
	private GazeLayer gaze;
	private boolean profileReady;
	private double sprintPreference = 0.65;
	private boolean sprintLatched;
	private boolean sprintEligibleBefore;
	private boolean sprintOnLast;
	private int sprintRunTicks;
	private int sprintRestTicks;
	private boolean steerReady;
	private double steerYaw;
	private double steerPitch;
	private int steerHold;
	private int strafeDir;
	// Step just finished: its axis is held until progress passes releaseAt plus the release ramp.
	private PathMove releaseMove;
	private double releaseAt;
	private float lastYaw;
	private float lastPitch;
	private boolean hasAim;
	private int relaxTimer;
	private int relaxTicks;
	private boolean lastForwardHeld;
	private int jumpMoveIndex = -1;
	private double jumpTriggerOffset = 0.0;
	private double jumpCarryOffset = 0.0;
	private int flatJumpTimer;
	// Interaction point the gaze shifts to during the final blocks of approach.
	private double[] focusPoint;

	// Progress based stuck recovery.
	private double stuckProgressAnchor;
	private int stuckTicks;
	private int recoveryTicks;
	private int recoveryAttempts;
	private int ascendBlockedTicks;

	// Repeated replans from the same spot trigger a short physical escape
	// instead of searching again from the same cell and freezing in place.
	private double replanSpotX;
	private double replanSpotY;
	private double replanSpotZ;
	private boolean hasReplanSpot;
	private int replanStreak;
	private int replanWindow;
	private int escapeTicks;
	private int escapeSide;

	public PathFollower(PathWorld world, Goal goal, PathSearch.Options options) {
		this.world = world;
		this.goal = goal;
		this.options = options;
	}

	public void start(BlockPos feet) {
		this.replans = 0;
		this.failure = null;
		this.needReplan = false;
		this.mining = null;
		this.pillar = null;
		this.gaze = null;
		this.profileReady = false;
		this.sprintLatched = false;
		this.sprintEligibleBefore = false;
		this.sprintOnLast = false;
		this.sprintRunTicks = 0;
		this.sprintRestTicks = 0;
		this.steerReady = false;
		this.steerHold = 0;
		this.strafeDir = 0;
		this.releaseMove = null;
		this.hasAim = false;
		this.relaxTicks = 0;
		this.jumpMoveIndex = -1;
		this.flatJumpTimer = 0;
		this.lastForwardHeld = false;
		this.recoveryTicks = 0;
		this.recoveryAttempts = 0;
		this.hasReplanSpot = false;
		this.replanStreak = 0;
		this.replanWindow = 0;
		this.escapeTicks = 0;
		beginSearch(feet);
	}

	/** The cell at the end of the current route, or null when the path is empty. */
	public BlockPos tail() {
		if (this.path.isEmpty()) {
			return null;
		}
		PathMove last = this.path.get(this.path.size() - 1);
		return new BlockPos(last.toX(), last.toY(), last.toZ());
	}

	public int remainingMoves() {
		return Math.max(0, this.path.size() - this.index);
	}

	public boolean hasPath() {
		return !this.path.isEmpty();
	}

	/**
	 * Shifts the gaze toward an interaction target during the last few blocks
	 * of approach, so the camera is already settling on the block or support
	 * face when the interaction starts instead of snapping after a full stop.
	 */
	public void setFocus(double x, double y, double z) {
		this.focusPoint = new double[] {x, y, z};
	}

	/** Appends an extension route without disturbing progress or gaze. */
	public void appendPath(List<PathMove> extension) {
		if (extension == null || extension.isEmpty()) {
			return;
		}
		if (this.path.isEmpty()) {
			this.progress = 0.0;
			this.index = 0;
		}
		this.path.addAll(extension);
		rebuildSpline();
		if (this.index < this.path.size()) {
			// A route that was waiting at its end continues seamlessly.
			this.failure = null;
		}
	}

	private void beginSearch(BlockPos feet) {
		this.search = new PathSearch(this.world, feet.getX(), feet.getY(), feet.getZ(), this.goal, this.options);
		this.path.clear();
		this.index = 0;
		this.spline = PathSpline.EMPTY;
		this.progress = 0.0;
		this.moveS = new double[0];
		this.afterBreakPause = 0;
		this.moveTicks = 0;
		this.breakMoveIndex = -1;
		this.pendingBreaks.clear();
		this.pillar = null;
		resetMoveTracking();
		this.recoveryTicks = 0;
		this.recoveryAttempts = 0;
		this.stuckTicks = 0;
		this.stuckProgressAnchor = 0.0;
		this.steerReady = false;
		this.steerHold = 0;
		this.releaseMove = null;
	}

	private void resetMoveTracking() {
		this.moveTicks = 0;
		this.breakMoveIndex = -1;
		this.pendingBreaks.clear();
		this.afterBreakPause = 0;
		this.ascendBlockedTicks = 0;
	}

	private void setPath(List<PathMove> moves) {
		this.path.clear();
		this.path.addAll(moves);
		this.index = 0;
		this.releaseMove = null;
		rebuildSpline();
		this.progress = 0.0;
	}

	private void rebuildSpline() {
		List<PathSpline.Vec> cells = PathSmoother.simplify(this.path, 0,
				PathSmoother.DEFAULT_MAX_SKIP, this::walkableCell);
		this.spline = cells.size() >= 2
				? PathSpline.fromCells(cells, CORNER_RADIUS)
				: PathSpline.EMPTY;
		this.moveS = new double[this.path.size()];
		if (this.spline.isEmpty()) {
			return;
		}
		double cursor = 0.0;
		// Each move destination is projected onto the simplified curve. The
		// curve is shorter than the raw cell walk, so the window only needs
		// to cover the local stretch between consecutive destinations.
		double span = 3.0;
		for (int i = 0; i < this.path.size(); i++) {
			PathMove move = this.path.get(i);
			double target = this.spline.project(move.toX() + 0.5, move.toZ() + 0.5,
					cursor, Math.min(this.spline.length(), cursor + span));
			if (target < cursor) {
				target = cursor;
			}
			this.moveS[i] = target;
			cursor = target;
		}
	}

	private void syncProgress(LocalPlayer player) {
		if (this.spline.isEmpty()) {
			return;
		}
		double proj = this.spline.project(player.getX(), player.getZ(),
				this.progress - 0.6, Math.min(this.spline.length(), this.progress + 2.6));
		if (proj > this.progress) {
			this.progress = Math.min(this.spline.length(), proj);
		}
	}

	public Result tick(TaskContext ctx) {
		LocalPlayer player = ctx.player();
		if (!this.profileReady) {
			this.profileReady = true;
			if (this.gaze == null) {
				this.gaze = new GazeLayer(ctx.timing.random().nextLong(), ctx.timing.driftScale());
			}
			this.sprintPreference = ctx.timing.sprintPreference();
			this.relaxTimer = ctx.timing.walkRelaxIntervalTicks();
		}
		if (this.replanWindow > 0) {
			this.replanWindow--;
		}
		if (this.escapeTicks > 0) {
			this.escapeTicks--;
			ctx.trace.phase("escape");
			this.lastForwardHeld = false;
			ctx.keys.forward(false);
			ctx.keys.backward(true);
			ctx.keys.left(this.escapeSide < 0);
			ctx.keys.right(this.escapeSide > 0);
			ctx.keys.jump(false);
			ctx.keys.sprint(false);
			keepAimAlive(ctx);
			if (this.escapeTicks == 0) {
				ctx.keys.backward(false);
				ctx.keys.left(false);
				ctx.keys.right(false);
				this.needReplan = true;
			}
			return Result.RUNNING;
		}
		if (this.needReplan) {
			ctx.trace.phase("replan-wait");
			if (!onFooting(player)) {
				keepAimAlive(ctx);
				return Result.RUNNING;
			}
			beginSearch(navCell(player));
			this.needReplan = false;
		}

		if (this.search != null && !this.search.isDone()) {
			ctx.trace.phase("search");
			this.search.step(EXPANSIONS_PER_TICK);
			if (!this.search.isDone()) {
				keepAimAlive(ctx);
				return Result.RUNNING;
			}
			PathResult result = this.search.result();
				if (!result.found()) {
				this.failure = "no path (" + result.reason() + ")";
				return Result.FAILED;
			}
			setPath(result.moves());
			ctx.trace.event("path " + this.path.size());
			resetMoveTracking();
			this.pillar = null;
			if (this.path.isEmpty()) {
				return Result.ARRIVED;
			}
		}

		// Read the position on the curve before advancing, so an early step
		// trigger sees the same progress the movement decision uses this tick.
		syncProgress(player);
		boolean settled = onFooting(player);
		for (int guard = 0; guard < 8; guard++) {
			if (this.index >= this.path.size()) {
				return Result.ARRIVED;
			}
			PathMove move = this.path.get(this.index);
			BlockPos feet = navCell(player);
			boolean autoAdvance = canAutoAdvance(move);

			// Progress based advancement: passing the projected point of the
			// destination while grounded on its level is enough, so rounded
			// corners and slightly cut lines do not need an exact cell hit.
			// The level check matters on stair and drop chains: the smoothed
			// curve cuts across them, so progress can run a move or two ahead
			// of the feet, and without it a long fall would skip moves and
			// lock onto a step several blocks above the player. A walk heading
			// straight into a step switches early on its own level so the jump
			// can still launch with running speed.
			if (settled && autoAdvance && feet.getY() == move.toY() && this.index < this.moveS.length
					&& this.progress >= this.moveS[this.index] - advanceLead(this.index, move)) {
				Result advanced = advance(ctx);
				if (advanced == Result.ARRIVED) {
					return Result.ARRIVED;
				}
				continue;
			}
			if (settled && !atDestination(feet, move)) {
				int ahead = catchUpIndex(feet);
				if (ahead > this.index) {
					ctx.trace.event("catchup " + this.index + "->" + ahead);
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

			if (!corridorOk(player, feet)) {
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
				if (!this.pendingBreaks.isEmpty()) {
					this.lastForwardHeld = false;
					ctx.keys.releaseMovement(ctx.mc);
				}
			}
			if (this.afterBreakPause > 0) {
				this.afterBreakPause--;
				ctx.trace.phase("pause");
				return Result.RUNNING;
			}

			if (!this.pendingBreaks.isEmpty() || this.mining != null) {
				ctx.trace.phase("mine");
				Result mined = tickMining(ctx);
				if (mined != null) {
					return mined;
				}
				return Result.RUNNING;
			}

			if (move.type() == MoveType.PILLAR_UP) {
				ctx.trace.phase("pillar");
				if (this.pillar == null) {
					if (ctx.keys.isBusy()) {
						return Result.RUNNING;
					}
					this.lastForwardHeld = false;
					ctx.keys.releaseMovement(ctx.mc);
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

	private boolean canAutoAdvance(PathMove move) {
		if (move.needsBreaks()) {
			return false;
		}
		return switch (move.type()) {
			case WALK, ASCEND, DESCEND -> true;
			case MINE, PILLAR_UP, MINE_DOWN -> false;
		};
	}

	/**
	 * Keeps the camera alive for a task that is waiting on its own planning
	 * while this follower has no path to follow.
	 */
	public void holdAim(TaskContext ctx) {
		keepAimAlive(ctx);
	}

	/**
	 * Keeps the camera at its last gaze target while a search runs, and keeps
	 * walking in the last steered direction so a short replan does not read as
	 * a full stop.
	 */
	private void keepAimAlive(TaskContext ctx) {
		if (this.hasAim) {
			ctx.aim.request(this.lastYaw, this.lastPitch);
			if (this.lastForwardHeld) {
				ctx.keys.forward(true);
			}
		} else if (this.gaze != null) {
			LocalPlayer player = ctx.player();
			double[] out = this.gaze.apply(player.getYRot(), player.getXRot(), false, false, 0.0, ctx.timing);
			this.lastYaw = (float) out[0];
			this.lastPitch = (float) out[1];
			this.hasAim = true;
			ctx.aim.request(this.lastYaw, this.lastPitch);
		}
	}

	/**
	 * Collapses a straight run of walk cells onto a single line segment only
	 * when the whole player footprint fits on every sampled point. Used by
	 * {@link PathSmoother} when the spline is rebuilt.
	 */
	private boolean walkableCell(int x, int y, int z) {
		return this.world.isStandingSpot(x, y, z);
	}

	/**
	 * Commits a new heading and pitch target in sampled bursts and then leaves
	 * the aim target completely still while the hand rests. A new target is
	 * committed when the hold expires, right away when the route bends far
	 * enough that waiting would walk the wrong way, or when the player is
	 * pressing into a wall while looking away from the visible route.
	 * Interaction focus is tracked every tick so a click is never queued
	 * behind a stale burst.
	 */
	private void pilotHeading(float desiredYaw, double desiredPitch, boolean precise,
			double turnSoon, boolean retargetNow, TaskContext ctx) {
		if (!this.steerReady) {
			this.steerReady = true;
			this.steerYaw = desiredYaw;
			this.steerPitch = desiredPitch;
			this.steerHold = ctx.timing.steerHoldTicks(turnSoon);
			ctx.trace.steer((float) this.steerYaw, (float) this.steerPitch, this.steerHold, "init");
			return;
		}
		double yawError = LookMath.delta((float) this.steerYaw, desiredYaw);
		double pitchError = Math.abs(desiredPitch - this.steerPitch);
		if (precise) {
			this.steerYaw = desiredYaw;
			this.steerPitch = desiredPitch;
			this.steerHold = 1;
			ctx.trace.steer((float) this.steerYaw, (float) this.steerPitch, this.steerHold, "precise");
			return;
		}
		this.steerHold--;
		boolean urgent = Math.abs(yawError) >= STEER_IMMEDIATE || pitchError >= PITCH_IMMEDIATE;
		boolean changed = Math.abs(yawError) > 0.05 || pitchError > 0.1;
		// Give the previous burst a few ticks to settle, but never wait on the
		// aim model's quiet flag indefinitely: its tiny correction tail would
		// otherwise hold a stale bearing through a whole corner.
		boolean overdue = this.steerHold <= -STEER_OVERDUE_TICKS;
		boolean due = overdue || (this.steerHold <= 0 && ctx.aim.isQuiet());
		boolean jammed = retargetNow && Math.abs(yawError) > 2.5;
		String commit = "";
		if (urgent) {
			commit = "urgent";
		}
		if (jammed) {
			commit = commit.isEmpty() ? "jam" : commit + "+jam";
		}
		if (due && changed) {
			String dueWhy = overdue ? "due-overdue" : "due-quiet";
			commit = commit.isEmpty() ? dueWhy : commit + "+" + dueWhy;
		}
		if (urgent || jammed || (due && changed)) {
			this.steerYaw = desiredYaw;
			this.steerPitch = desiredPitch;
			this.steerHold = ctx.timing.steerHoldTicks(turnSoon);
			ctx.trace.event("commit " + commit + " err=" + AimTrace.f(yawError, 1)
					+ " pitch=" + AimTrace.f(pitchError, 1) + " hold=" + this.steerHold);
		}
		ctx.trace.steer((float) this.steerYaw, (float) this.steerPitch, this.steerHold, commit);
	}

	/**
	 * Point to aim at this tick. The base is pure pursuit on the smoothed
	 * route. As a step or drop comes up, the heading eases onto that step's
	 * axis, stays on it for the whole transition (before the hop, while
	 * airborne and after landing beside the destination centre), and holds it
	 * for a moment after landing before easing back to the route. The aim
	 * point never sits underfoot, so the bearing cannot sweep around as the
	 * player passes it.
	 */
	private double[] aimPoint(PathMove move, double px, double pz, double lookahead, TaskContext ctx) {
		PathMove step = null;
		boolean onStep = false;
		for (int j = this.index; j < Math.min(this.path.size(), this.index + STEP_SCAN); j++) {
			PathMove candidate = this.path.get(j);
			if (isStep(candidate)) {
				step = candidate;
				onStep = j == this.index;
				break;
			}
		}
		double weight = step == null ? 0.0 : (onStep ? 1.0 : Steering.approachWeight(step, px, pz));
		double release = 0.0;
		if (this.releaseMove != null) {
			release = Steering.releaseWeight(this.progress, this.releaseAt);
			if (release <= 0.0) {
				this.releaseMove = null;
			}
		}
		double[] point = Steering.aimPoint(this.spline, this.progress, px, pz, lookahead, move, step, onStep,
				this.releaseMove, release);
		ctx.trace.blend(weight, release * (1.0 - weight));
		return point;
	}

	/** Perpendicular distance from the player to the source-to-destination step axis. */
	private static double lateralToStep(double px, double pz, PathMove move) {
		double ax = move.toX() - move.fromX();
		double az = move.toZ() - move.fromZ();
		double len = Math.hypot(ax, az);
		if (len < 1.0e-6) {
			return Math.hypot(px - (move.toX() + 0.5), pz - (move.toZ() + 0.5));
		}
		double ux = ax / len;
		double uz = az / len;
		double rx = px - (move.toX() + 0.5);
		double rz = pz - (move.toZ() + 0.5);
		return Math.abs(rx * uz - rz * ux);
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
		this.afterBreakPause = this.pendingBreaks.isEmpty()
				? ctx.timing.breakPauseTicks() : ctx.timing.range(1, 3);
		return null;
	}

	/**
	 * Pure-pursuit walking: the forward key stays held and heading targets
	 * point a little way ahead on the smoothed curve. The mouse target is
	 * committed in bursts, straightaways are shortened by {@link PathSmoother},
	 * sprint latches per straight stretch with occasional walk rests, and
	 * jumps are triggered from speed-scaled distance with small jitter.
	 */
	private Result walk(TaskContext ctx, PathMove move, LocalPlayer player) {
		this.moveTicks++;
		ctx.trace.phase("walk");
		if (move.type() == MoveType.MINE_DOWN && player.onGround()) {
			ctx.trace.phase("mine-down");
			return requestReplan(ctx, "mine down finished");
		}
		if (move.type() == MoveType.MINE_DOWN) {
			ctx.trace.phase("mine-down");
			ctx.keys.releaseMovement(ctx.mc);
			return Result.RUNNING;
		}
		compactPath(player, ctx);
		syncProgress(player);

		double px = player.getX();
		double py = player.getY();
		double pz = player.getZ();
		double vx = player.getDeltaMovement().x;
		double vz = player.getDeltaMovement().z;
		// Lookahead and jump timing work in blocks per tick.
		double speed = Math.hypot(vx, vz);
		// Gait and gaze thresholds use blocks per second, like HumanTiming draws.
		double speedPerSecond = speed * 20.0;

		// Target point on the smoothed curve.
		double lookahead = clamp(LOOKAHEAD_BASE + LOOKAHEAD_SPEED * speed, LOOKAHEAD_MIN, LOOKAHEAD_MAX);
		double[] target = aimPoint(move, px, pz, lookahead, ctx);
		ctx.trace.route(this.index, move.type().name(), move.fromX(), move.fromY(), move.fromZ(),
				move.toX(), move.toY(), move.toZ(), this.progress, lookahead, target[0], target[1]);
		double dx = target[0] - px;
		double dz = target[1] - pz;
		float desiredYaw = Math.hypot(dx, dz) > 0.05
				? LookMath.yaw(dx, 0.0, dz)
				: (this.hasAim ? this.lastYaw : player.getYRot());

		// Pitch from a long slope lookahead, committed with the heading.
		double slope = this.spline.isEmpty() ? 0.0 : this.spline.slopeAhead(this.progress, PITCH_LOOKAHEAD);
		double rawPitch = clamp(BASE_PITCH - slope * 0.85, MIN_PITCH, MAX_PITCH);

		// Blend toward the interaction target during late approach. Yaw only
		// follows the focus while the route already points roughly at it: if
		// the target sits well off the direction of travel, steering stays on
		// the route so the player does not walk into the block being clicked.
		// Pitch follows the focus throughout so the camera is already lowering
		// onto the face when the interaction starts.
		double focusBlend = 0.0;
		boolean focusNear = false;
		if (this.focusPoint != null) {
			double fx = this.focusPoint[0] - px;
			double fy = this.focusPoint[1] - player.getEyeY();
			double fz = this.focusPoint[2] - pz;
			double flat = Math.hypot(fx, fz);
			if (flat < 3.2) {
				double t = clamp((3.2 - flat) / 1.5, 0.0, 1.0);
				double proximity = t * t * (3.0 - 2.0 * t);
				float fyaw = LookMath.yaw(fx, fy, fz);
				double off = Math.abs(LookMath.delta(desiredYaw, fyaw));
				double yawGate = clamp((12.0 - off) / 6.0, 0.0, 1.0);
				focusBlend = proximity * yawGate * yawGate * (3.0 - 2.0 * yawGate);
				desiredYaw = (float) (desiredYaw + LookMath.delta(desiredYaw, fyaw) * focusBlend);
				double focusPitch = clamp(LookMath.pitch(fx, fy, fz), -80.0, 80.0);
				rawPitch = rawPitch + (focusPitch - rawPitch) * proximity;
				focusNear = proximity > 0.05;
			}
		}
		double remainingLength = this.spline.isEmpty() ? 0.0 : this.spline.length() - this.progress;
		boolean complexAhead = false;
		int scanEnd = Math.min(this.path.size(), this.index + 5);
		for (int i = this.index; i < scanEnd; i++) {
			PathMove aheadMove = this.path.get(i);
			if (aheadMove.type() != MoveType.WALK || aheadMove.needsBreaks()) {
				complexAhead = true;
				break;
			}
		}
		double turnSoon = this.spline.isEmpty() ? 0.0 : this.spline.turnAhead(this.progress, 7.0);
		ctx.trace.desired(desiredYaw, rawPitch);
		ctx.trace.flags(complexAhead, turnSoon);

		// A person does not track a path with a continuous servo: they hold a
		// heading while the hand rests, then make one smooth mouse correction.
		// Steering and pitch targets are committed in sampled bursts and stay
		// exactly constant in between (continuously only for interaction focus).
		float yawError = LookMath.delta(player.getYRot(), desiredYaw);
		double absError = Math.abs(yawError);
		ctx.trace.error(absError);
		boolean retargetNow = player.onGround() && player.horizontalCollision && absError > 8.0;
		this.pilotHeading(desiredYaw, rawPitch, focusNear, turnSoon, retargetNow, ctx);
		float steerTarget = (float) this.steerYaw;

		// An active glance is allowed to finish: its own offset can exceed the
		// normal steering error bound, so the threshold opens while glancing.
		double glanceErrorLimit = this.gaze.glancing() ? 32.0 : 20.0;
		boolean allowGlance = !focusNear && !complexAhead && turnSoon < 22.0
				&& absError < glanceErrorLimit && speedPerSecond > 2.2 && remainingLength > 6.0
				&& this.recoveryTicks == 0;
		boolean wasGlancing = this.gaze.glancing();
		double[] gazeOut = this.gaze.apply(steerTarget, this.steerPitch, allowGlance, false,
				speedPerSecond, ctx.timing);
		boolean nowGlancing = this.gaze.glancing();
		if (!wasGlancing && nowGlancing) {
			ctx.trace.event("glance-start target=" + AimTrace.f(this.gaze.glanceTargetYaw(), 1)
					+ " ticks=" + this.gaze.glanceDuration());
		} else if (wasGlancing && !nowGlancing) {
			ctx.trace.event(allowGlance ? "glance-end" : "glance-cut");
		}
		ctx.trace.gaze(this.gaze.driftYaw(), this.gaze.fixationYaw(), this.gaze.glanceOffsetYaw(),
				nowGlancing, allowGlance, focusNear);
		this.lastYaw = (float) gazeOut[0];
		this.lastPitch = (float) gazeOut[1];
		this.hasAim = true;
		ctx.aim.request(this.lastYaw, this.lastPitch);

		boolean forward = absError <= FORWARD_ERROR;

		// Strafe trims residual error through sharper bends, with hysteresis.
		int strafeBefore = this.strafeDir;
		if (this.strafeDir == 0) {
			if (absError >= STRAFE_ENGAGE && absError <= STRAFE_MAX) {
				this.strafeDir = yawError > 0 ? 1 : -1;
			}
		} else if (absError <= STRAFE_RELEASE) {
			this.strafeDir = 0;
		} else if ((this.strafeDir > 0 && yawError < -STRAFE_ENGAGE)
				|| (this.strafeDir < 0 && yawError > STRAFE_ENGAGE)) {
			this.strafeDir = -this.strafeDir;
		}
		if (this.strafeDir != strafeBefore) {
			ctx.trace.event("strafe " + (this.strafeDir == 0 ? "off" : (this.strafeDir > 0 ? "right" : "left"))
					+ " err=" + AimTrace.f(yawError, 1));
		}
		boolean left = forward && this.strafeDir < 0;
		boolean right = forward && this.strafeDir > 0;

		// Occasional one-tick forward relaxation on long quiet straights.
		if (this.relaxTicks > 0) {
			this.relaxTicks--;
			forward = false;
		} else {
			this.relaxTimer--;
			if (this.relaxTimer <= 0) {
				this.relaxTimer = ctx.timing.walkRelaxIntervalTicks();
				if (forward && player.onGround() && absError < 8.0 && remainingLength > 7.0
						&& !complexAhead && turnSoon < 10.0 && this.recoveryTicks == 0) {
					this.relaxTicks = ctx.timing.walkRelaxTicks();
					forward = false;
					ctx.trace.event("relax " + this.relaxTicks);
				}
			}
		}

		boolean wet = inWater(player);

		// Sprint latches per straight, clear stretch instead of toggling per tick.
		// A long sprint is occasionally eased back to a walk for a short rest,
		// so speed is not one constant .28 for the whole trip. This runs before
		// the jump decision because a sprint jump carries extra forward speed.
		if (this.sprintRestTicks > 0) {
			this.sprintRestTicks--;
		}
		boolean eligible = isSprintEligible(player, remainingLength) && this.sprintRestTicks == 0;
		if (this.sprintLatched) {
			this.sprintRunTicks--;
			if (!eligible || !forward || absError > 65.0) {
				this.sprintLatched = false;
			} else if (this.sprintRunTicks <= 0) {
				this.sprintLatched = false;
				this.sprintRestTicks = ctx.timing.sprintRestTicks();
			}
		} else if (eligible && !this.sprintEligibleBefore) {
			this.sprintLatched = ctx.timing.random().nextDouble() < this.sprintPreference;
			if (this.sprintLatched) {
				this.sprintRunTicks = ctx.timing.sprintRunTicks();
				this.flatJumpTimer = ctx.timing.range(6, 18);
			}
		}
		this.sprintEligibleBefore = eligible && this.sprintRestTicks == 0;
		boolean sprint = this.sprintLatched && forward && !wet;

		boolean jump = false;
		String jumpWhy = "";
		if (swimming(player)) {
			jump = true;
			jumpWhy = "swim";
		} else if (move.type() == MoveType.ASCEND) {
			if (wet) {
				jump = true;
				jumpWhy = "water-step";
			} else if (player.onGround()) {
				if (this.jumpMoveIndex != this.index) {
					this.jumpMoveIndex = this.index;
					this.jumpTriggerOffset = ctx.timing.range(-0.05, 0.06);
					this.jumpCarryOffset = ctx.timing.range(-0.02, 0.04);
				}
				double tx = move.toX() + 0.5 - px;
				double tz = move.toZ() + 0.5 - pz;
				double horizontal = Math.hypot(tx, tz);
				double inv = horizontal > 1.0e-6 ? 1.0 / horizontal : 0.0;
				double towardSpeed = (vx * tx + vz * tz) * inv;
				boolean diagonal = move.isDiagonal();
				// A cardinal step stops the player's body about 0.8 blocks
				// from the destination centre, a diagonal step is met at its
				// shared corner about 1.13 blocks out.
				double pinned = diagonal ? 1.131 : 0.80;
				double lateral = lateralToStep(px, pz, move);
				// Running straight through a chain of steps: launch before the
				// face stops the sprint. The landing carries roughly
				// 3 * (speed + sprint boost) blocks, so trigger that far out
				// plus a small pinned margin.
				double boost = sprint ? SPRINT_JUMP_BOOST : 0.0;
				double carryTrigger = pinned + CARRY_SPEED_GAIN * (speed + boost) + CARRY_BASE
						+ this.jumpCarryOffset;
				double carryLimit = diagonal ? CARRY_ALIGN_LATERAL_DIAGONAL : CARRY_ALIGN_LATERAL;
				if (lateral <= carryLimit && horizontal <= carryTrigger && canCarryStep(player, move, speed)) {
					jump = true;
					jumpWhy = "step-carry";
				} else {
					double trigger = pinned + 0.10 * speed + this.jumpTriggerOffset;
					// Launch only when lined up with the destination cell's centre
					// corridor; otherwise slide along the step face first so a
					// taller neighbouring wall cannot catch the jump mid-air.
					if (lateral <= STEP_ALIGN_LATERAL) {
						jump = horizontal <= trigger
								&& (towardSpeed > 0.03 || player.horizontalCollision || horizontal <= trigger - 0.35);
						double pinnedReach = diagonal ? 1.17 : 0.86;
						if (player.horizontalCollision && horizontal <= pinnedReach) {
							jump = true;
						}
					} else {
						jump = horizontal <= trigger - 0.35 && towardSpeed > 0.03;
					}
					if (jump) {
						jumpWhy = "step";
					}
				}
			}
		} else if (player.onGround() && player.horizontalCollision && forward) {
			// Recover from clipping a rounded corner: hop if the route ahead is higher.
			double aheadY = this.spline.isEmpty() ? py : this.spline.at(Math.min(this.spline.length(), this.progress + 1.2))[1];
			// A same-level walk onto a raised ground-cover cell (for example a
			// dirt path on top of a full block) is ~0.94 high: too tall for the
			// 0.6 auto-step, but well within jump height.
			boolean raisedCover = move.type() == MoveType.WALK && !move.needsBreaks()
					&& this.world.floorOffset(move.toX(), move.toY(), move.toZ()) > 0.3;
			if (aheadY > py + 0.45 || raisedCover) {
				jump = true;
				jumpWhy = raisedCover ? "cover" : "collide";
			}
		}

		// Occasional flat-ground hop on a clear straight: players commonly
		// bounce along while sprinting in the open, which shows up as brief
		// airborne stretches and small speed spikes.
		if (this.flatJumpTimer > 0) {
			this.flatJumpTimer--;
		}
		if (!jump && sprint && forward && player.onGround() && !player.horizontalCollision
				&& this.recoveryTicks == 0 && this.relaxTicks == 0 && absError < 15.0
				&& remainingLength > 4.5 && turnSoon < 14.0 && move.type() == MoveType.WALK
				&& !move.needsBreaks() && this.flatJumpTimer <= 0 && flatJumpClear(player, move)) {
			jump = true;
			jumpWhy = "flat";
			this.flatJumpTimer = ctx.timing.flatJumpIntervalTicks();
		}

		// Backing away from the block gives the camera a clean line to the
		// visible route; if that still does not free the player, replan from
		// the new cell instead of looping through the same wall pin.
		boolean backpedal = false;
		if (this.recoveryTicks > 0) {
			this.recoveryTicks--;
			forward = false;
			left = false;
			right = false;
			jump = false;
			sprint = false;
			backpedal = true;
		} else if (updateStuck(player, forward || left || right, settled(player))) {
			// A step-up that cannot rise is a route problem, not a steering
			// wobble: replan from here right away instead of hopping against
			// the ceiling.
			if (move.type() == MoveType.ASCEND && player.onGround() && player.horizontalCollision) {
				return requestReplan(ctx, "step up blocked at " + format(player.blockPosition()));
			}
			this.recoveryAttempts++;
			if (this.recoveryAttempts >= 2) {
				this.recoveryAttempts = 0;
				return requestReplan(ctx, "stuck at " + format(player.blockPosition()));
			}
			this.recoveryTicks = ctx.timing.range(5, 8);
			ctx.trace.event("recover " + this.recoveryTicks);
			this.strafeDir = 0;
			this.stuckTicks = 0;
			this.stuckProgressAnchor = this.progress;
		}

		// A jump-up that still collides with the step while it cannot gain
		// height (on the ground, at the apex or falling) is pinned against it:
		// a two-block wall, a corner of a taller neighbour, or a low ceiling.
		// Rising ticks are expected to graze the face on a normal step-up, so
		// they do not count; colliding all the way through the jump does.
		if (move.type() == MoveType.ASCEND) {
			boolean pinned = forward && player.horizontalCollision
					&& (player.onGround() || player.getDeltaMovement().y <= 0.0);
			if (pinned) {
				if (++this.ascendBlockedTicks > ASCEND_BLOCKED_LIMIT) {
					return requestReplan(ctx, "step up blocked at " + format(player.blockPosition()));
				}
			} else if (!player.horizontalCollision) {
				this.ascendBlockedTicks = 0;
			}
		} else {
			this.ascendBlockedTicks = 0;
		}

		if (jump) {
			ctx.trace.event("jump " + jumpWhy);
		}
		if (sprint != this.sprintOnLast) {
			ctx.trace.event(sprint ? "sprint-on" : "sprint-off");
			this.sprintOnLast = sprint;
		}
		this.lastForwardHeld = forward;
		ctx.keys.forward(forward);
		ctx.keys.backward(backpedal);
		ctx.keys.left(left);
		ctx.keys.right(right);
		ctx.keys.jump(jump);
		ctx.keys.sprint(sprint);
		return Result.RUNNING;
	}

	/** Drops consumed moves so spline rebuilds for appended legs stay cheap. */
	private void compactPath(LocalPlayer player, TaskContext ctx) {
		if (this.index < PATH_COMPACT_THRESHOLD || this.mining != null || this.pillar != null
				|| !this.pendingBreaks.isEmpty()) {
			return;
		}
		int drop = this.index;
		ctx.trace.event("compact " + drop + " remaining=" + (this.path.size() - drop));
		this.path.subList(0, drop).clear();
		this.index -= drop;
		this.breakMoveIndex = -1;
		this.jumpMoveIndex = -1;
		this.pendingBreaks.clear();
		rebuildSpline();
		if (this.spline.isEmpty()) {
			this.progress = 0.0;
		} else {
			this.progress = this.spline.project(player.getX(), player.getZ(),
					0.0, Math.min(this.spline.length(), 3.0));
		}
		this.stuckProgressAnchor = this.progress;
		this.stuckTicks = 0;
	}

	private boolean settled(LocalPlayer player) {
		return player.onGround() || inWater(player);
	}

	/**
	 * True when a running jump onto this step can carry straight on through
	 * the next two moves without meeting a wall mid-air: the route keeps
	 * heading the same way as the step, the destination cells are open, and
	 * the body has headroom to rise.
	 */
	private boolean canCarryStep(LocalPlayer player, PathMove move, double speed) {
		if (speed < 0.06 || this.index + 2 >= this.path.size()) {
			return false;
		}
		PathMove next = this.path.get(this.index + 1);
		PathMove after = this.path.get(this.index + 2);
		if (!plainTravel(next) || !plainTravel(after)) {
			return false;
		}
		double ax = move.toX() - move.fromX();
		double az = move.toZ() - move.fromZ();
		double len = Math.hypot(ax, az);
		if (len < 1.0e-6) {
			return false;
		}
		double ux = ax / len;
		double uz = az / len;
		if (!alignedTravel(next, ux, uz) || !alignedTravel(after, ux, uz)) {
			return false;
		}
		BlockPos feet = player.blockPosition();
		if (!this.world.isPassable(feet.getX(), feet.getY() + 2, feet.getZ())) {
			return false;
		}
		if (!clearCol(move.toX(), move.toY(), move.toZ()) || !clearCol(next.toX(), next.toY(), next.toZ())) {
			return false;
		}
		return this.world.isPassable(move.toX(), move.toY() + 2, move.toZ())
				&& this.world.isPassable(next.toX(), next.toY() + 2, next.toZ());
	}

	private static boolean plainTravel(PathMove move) {
		if (move.needsBreaks()) {
			return false;
		}
		return move.type() == MoveType.WALK || move.type() == MoveType.ASCEND;
	}

	private static boolean alignedTravel(PathMove move, double ux, double uz) {
		double dx = move.toX() - move.fromX();
		double dz = move.toZ() - move.fromZ();
		double len = Math.hypot(dx, dz);
		if (len < 1.0e-6) {
			return false;
		}
		return (dx * ux + dz * uz) / len >= CARRY_DIRECTION_DOT;
	}

	/** True when a standing hop clears the head and the route stays level just ahead. */
	private boolean flatJumpClear(LocalPlayer player, PathMove move) {
		BlockPos feet = player.blockPosition();
		int x = feet.getX();
		int y = feet.getY();
		int z = feet.getZ();
		for (int dy = 1; dy <= 3; dy++) {
			if (!this.world.isPassable(x, y + dy, z)
					|| !this.world.isPassable(move.toX(), move.toY() + dy, move.toZ())) {
				return false;
			}
		}
		double aheadY = this.spline.isEmpty()
				? y
				: this.spline.at(Math.min(this.spline.length(), this.progress + 1.1))[1];
		return Math.abs(aheadY - y) < 0.05;
	}

	private boolean isSprintEligible(LocalPlayer player, double remainingLength) {
		if (remainingLength < 8.0) {
			return false;
		}
		if (this.spline.isEmpty() || this.spline.turnAhead(this.progress, SPRINT_LOOKAHEAD) > 30.0) {
			return false;
		}
		int scanEnd = Math.min(this.path.size(), this.index + 3);
		for (int i = this.index; i < scanEnd; i++) {
			PathMove aheadMove = this.path.get(i);
			// Steps and drops keep the straight sprint going; mining, pillaring
			// and anything that needs a break stop it.
			if (aheadMove.needsBreaks() || (aheadMove.type() != MoveType.WALK
					&& aheadMove.type() != MoveType.ASCEND && aheadMove.type() != MoveType.DESCEND)) {
				return false;
			}
		}
		return !inWater(player);
	}

	/**
	 * Tracks progress along the curve. Returns true when the player has made
	 * no measurable progress for a while despite holding movement input.
	 */
	private boolean updateStuck(LocalPlayer player, boolean driving, boolean groundedOrSwimming) {
		if (!driving || !groundedOrSwimming) {
			return false;
		}
		double delta = this.progress - this.stuckProgressAnchor;
		if (delta > 0.12) {
			this.stuckProgressAnchor = this.progress;
			this.stuckTicks = 0;
			this.recoveryAttempts = 0;
			return false;
		}
		this.stuckTicks++;
		return this.stuckTicks > STUCK_TRIGGER_TICKS;
	}

	/**
	 * A small knock or slide off the line is fine: pure pursuit steers back.
	 * Only a large lateral displacement, or a fall to a different level while
	 * grounded, justifies a fresh search.
	 */
	private boolean corridorOk(LocalPlayer player, BlockPos feet) {
		if (this.spline.isEmpty()) {
			return true;
		}
		double[] p = this.spline.at(this.progress);
		double lateral = Math.hypot(player.getX() - p[0], player.getZ() - p[2]);
		if (lateral > 2.6) {
			return false;
		}
		if (player.onGround() || inWater(player)) {
			if (Math.abs(feet.getY() - p[1]) > 2.2) {
				return false;
			}
		}
		return true;
	}

	/** Block cell used to compare the player against path moves. */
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
				if (!canAutoAdvance(skipped)) {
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

	private Result advance(TaskContext ctx) {
		if (this.mining != null) {
			this.mining.cancel(ctx);
			this.mining = null;
		}
		this.pillar = null;
		int before = this.index;
		if (before < this.path.size()) {
			PathMove done = this.path.get(before);
			ctx.trace.event("advance " + before + "->" + (before + 1) + " " + done.type() + " "
					+ format(done.fromX(), done.fromY(), done.fromZ()) + ">" + format(done.toX(), done.toY(), done.toZ()));
		}
		this.index++;
		this.lastForwardHeld = false;
		// Hold the axis of a finished step for a moment, unless the next move is
		// itself a step: in a staircase the next step has its own axis. Moving
		// on to an ordinary walk must not cut a hold that is still fading.
		if (before < this.path.size() && isStep(this.path.get(before))) {
			this.releaseMove = null;
			if (this.index < this.path.size() && !isStep(this.path.get(this.index))) {
				this.releaseMove = this.path.get(before);
				this.releaseAt = this.progress;
			}
		}
		resetMoveTracking();
		return this.index >= this.path.size() ? Result.ARRIVED : Result.RUNNING;
	}

	private static boolean isStep(PathMove move) {
		return move.type() == MoveType.ASCEND || move.type() == MoveType.DESCEND;
	}

	/**
	 * How far before its projected destination a move may become current.
	 * Steps switch early so the jump starts with running speed, and a walk
	 * heading straight into a step switches early for the same reason: the
	 * step becomes current about two blocks out and the running jump launches
	 * on its first tick. Turns into a step keep the normal lead so the heading
	 * still goes through the corner cell. The last move keeps the tight lead
	 * so arrival still lands on the destination cell.
	 */
	private double advanceLead(int index, PathMove move) {
		if (index + 1 >= this.path.size()) {
			return 0.35;
		}
		if (isStep(move)) {
			return 0.55;
		}
		PathMove next = this.path.get(index + 1);
		if (next.type() == MoveType.ASCEND && !next.needsBreaks() && straightInto(move, next)) {
			return 1.15;
		}
		return 0.35;
	}

	private static boolean straightInto(PathMove walk, PathMove step) {
		double sx = step.toX() - step.fromX();
		double sz = step.toZ() - step.fromZ();
		double len = Math.hypot(sx, sz);
		if (len < 1.0e-6) {
			return false;
		}
		return alignedTravel(walk, sx / len, sz / len);
	}

	private Result requestReplan(TaskContext ctx, String why) {
		ctx.trace.event("replan " + why);
		if (this.mining != null) {
			this.mining.cancel(ctx);
			this.mining = null;
		}
		this.pillar = null;
		this.pendingBreaks.clear();
		this.path.clear();
		this.index = 0;
		this.spline = PathSpline.EMPTY;
		this.progress = 0.0;
		this.moveS = new double[0];
		this.releaseMove = null;
		resetMoveTracking();
		this.replanReason = why;
		this.replans++;
		if (this.replans > MAX_REPLANS) {
			this.failure = why + " (after " + this.replans + " replans)";
			return Result.FAILED;
		}
		LocalPlayer player = ctx.player();
		if (onFooting(player)) {
			boolean near = this.hasReplanSpot && this.replanWindow > 0
					&& Math.abs(player.getX() - this.replanSpotX) < 3.5
					&& Math.abs(player.getZ() - this.replanSpotZ) < 3.5
					&& Math.abs(player.getY() - this.replanSpotY) < 1.6;
			this.replanStreak = near ? this.replanStreak + 1 : 0;
			this.replanSpotX = player.getX();
			this.replanSpotY = player.getY();
			this.replanSpotZ = player.getZ();
			this.hasReplanSpot = true;
			this.replanWindow = 100;
			if (this.replanStreak >= 1) {
				// Searching again from the same spot tends to return the same
				// route into the same wall. Back away first so the next search
				// starts from a fresh cell, alternating the lateral component.
				this.escapeSide = (this.replanStreak & 1) == 0 ? 1 : -1;
				this.escapeTicks = ctx.timing.range(6, 10);
				this.recoveryTicks = 0;
				this.recoveryAttempts = 0;
				this.strafeDir = 0;
				this.lastForwardHeld = false;
				this.needReplan = true;
				return Result.RUNNING;
			}
			beginSearch(navCell(player));
			this.needReplan = false;
		} else {
			this.needReplan = true;
		}
		return Result.RUNNING;
	}

	private boolean clearCol(int x, int y, int z) {
		return this.world.isPassable(x, y, z) && this.world.isPassable(x, y + 1, z);
	}

	private boolean stepUpCornerOpen(int cx, int cz, int y) {
		if (!clearCol(cx, y + 1, cz)) {
			return false;
		}
		if (this.world.isDangerous(cx, y + 1, cz) || this.world.isDangerous(cx, y + 2, cz)) {
			return false;
		}
		if (this.world.isSupport(cx, y, cz)) {
			return true;
		}
		return clearCol(cx, y, cz) && this.world.isSupport(cx, y - 1, cz)
				&& !this.world.isDangerous(cx, y - 1, cz);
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
					int cx = move.toX();
					int cz = move.fromZ();
					if (!cornerOpen(move, cx, move.fromY(), cz) || !cornerOpen(move, move.fromX(), move.fromY(), move.toZ())) {
						return "diagonal corner is blocked";
					}
				}
			}
			case ASCEND -> {
				if (!open(move, move.fromX(), move.fromY() + 1, move.fromZ())
						|| !open(move, move.fromX(), move.fromY() + 2, move.fromZ())) {
					return "no room to jump at " + format(move.fromX(), move.fromY(), move.fromZ());
				}
				if (!this.world.isSupport(move.toX(), move.toY() - 1, move.toZ())
						|| this.world.isDangerous(move.toX(), move.toY() - 1, move.toZ())) {
					return "step at " + format(move.toX(), move.toY(), move.toZ()) + " is gone";
				}
				if (this.world.floorOffset(move.toX(), move.toY(), move.toZ()) > PathSearch.JUMPABLE_STEP_OFFSET) {
					return "step at " + format(move.toX(), move.toY(), move.toZ()) + " is too tall";
				}
				if (!open(move, move.toX(), move.toY(), move.toZ()) || !open(move, move.toX(), move.toY() + 1, move.toZ())) {
					return "step destination is blocked";
				}
				if (move.isDiagonal()) {
					if (!stepUpCornerOpen(move.toX(), move.fromZ(), move.fromY())
							|| !stepUpCornerOpen(move.fromX(), move.toZ(), move.fromY())) {
						return "diagonal step corner is blocked";
					}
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
				if (move.isDiagonal()) {
					if (!clearCol(move.toX(), move.fromY(), move.fromZ())
							|| !clearCol(move.fromX(), move.fromY(), move.toZ())) {
						return "diagonal drop corner is blocked";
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
		this.lastForwardHeld = false;
	}

	public String failure() {
		return this.failure;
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
