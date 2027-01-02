package dev.control.client;

import dev.control.core.path.Goal;
import dev.control.core.path.PathSearch;
import dev.control.core.path.PathWorld;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/**
 * Approaches a cell until a usable support face is in reach, then places one
 * block into it. The approach goal requires a standing cell that can see a
 * support face, the scaffold block is selected during late approach, the gaze
 * moves onto the cell before arrival, and placing starts as soon as the cell
 * is in reach instead of after every movement key has been released.
 */
public final class PlaceTask implements BotTask {
	private static final double EQUIP_DISTANCE = 3.6;
	private static final double FALLBACK_APPROACH = 1.2;

	private final BlockPos target;
	private final PathSearch.Options options = PathSearch.Options.defaults();

	private PathFollower follower;
	private PlacementAction placement;
	private int reactionTicks = -1;
	private int stage;
	private boolean equipped;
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
				if (why != null && why.contains("overlaps the player")) {
					// The player drifted into the cell while the action was
					// starting: walk back out and approach again.
					return TaskStatus.RUNNING;
				}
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
			this.equipDuringApproach(ctx);
			if (this.stage == 0 && closeEnough(ctx) && !PlacementAction.overlapsPlayer(ctx.player(), this.target)) {
				this.follower.cancel(ctx);
				this.follower = null;
				this.placement = new PlacementAction(this.target);
				return TaskStatus.RUNNING;
			}
			PathFollower.Result result = this.follower.tick(ctx);
			if (result == PathFollower.Result.FAILED) {
				String why = this.follower.failure();
				this.follower = null;
				if (this.stage == 0) {
					this.stage = 1;
					return TaskStatus.RUNNING;
				}
				this.failure = why;
				return TaskStatus.FAILED;
			}
			if (result != PathFollower.Result.ARRIVED) {
				return TaskStatus.RUNNING;
			}
			this.follower = null;
			if (PlacementAction.overlapsPlayer(ctx.player(), this.target)) {
				return TaskStatus.RUNNING;
			}
			this.placement = new PlacementAction(this.target);
			return TaskStatus.RUNNING;
		}

		if (this.stage == 0 && closeEnough(ctx) && !PlacementAction.overlapsPlayer(ctx.player(), this.target)) {
			this.placement = new PlacementAction(this.target);
			return TaskStatus.RUNNING;
		}

		PathWorld world = new AvoidCellWorld(new ClientPathWorld(ctx.level(), ctx.player()), this.target);
		Goal goal = this.stage == 0
				? new TargetApproachGoal(ctx.level(), ctx.player(), this.target, true)
				: Goal.within(this.target.getX(), this.target.getY(), this.target.getZ(), FALLBACK_APPROACH);
		this.follower = new PathFollower(world, goal, this.options);
		Vec3 focus = Vec3.atCenterOf(this.target);
		this.follower.setFocus(focus.x, focus.y, focus.z);
		this.follower.start(ctx.player().blockPosition());
		return TaskStatus.RUNNING;
	}

	private void equipDuringApproach(TaskContext ctx) {
		if (this.equipped) {
			return;
		}
		Vec3 center = Vec3.atCenterOf(this.target);
		if (ctx.player().getEyePosition().distanceTo(center) > EQUIP_DISTANCE) {
			return;
		}
		int slot = InventoryUtil.findScaffoldSlot(ctx.player(), ctx.level());
		if (slot < 0) {
			return;
		}
		this.equipped = true;
		if (slot != ctx.player().getInventory().getSelectedSlot()) {
			InventoryUtil.select(ctx.player(), slot);
		}
	}

	private boolean closeEnough(TaskContext ctx) {
		double allow = InteractionUtil.reach(ctx.player()) - 0.45;
		return ctx.player().getEyePosition().distanceTo(Vec3.atCenterOf(this.target)) <= allow;
	}

	@Override
	public void cancel(TaskContext ctx) {
		if (this.placement != null) {
			this.placement.cancel();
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
