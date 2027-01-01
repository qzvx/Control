package dev.control.client;

import dev.control.core.path.Goal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Goal for approaching an interaction: a standing cell is accepted only when
 * the eye at that cell can reach and actually see a face of the block to mine,
 * or a usable support face of the cell to fill. The planner therefore walks
 * straight to a spot from which the action can start, instead of stopping
 * somewhere inside a radius and then searching for a closer spot.
 */
public final class TargetApproachGoal implements Goal {
	private final ClientLevel level;
	private final LocalPlayer player;
	private final BlockPos target;
	private final boolean placing;
	private final double reach;
	private final double eyeHeight;

	public TargetApproachGoal(ClientLevel level, LocalPlayer player, BlockPos target, boolean placing) {
		this.level = level;
		this.player = player;
		this.target = target;
		this.placing = placing;
		this.reach = InteractionUtil.reach(player) - 0.15;
		this.eyeHeight = player.getEyeHeight();
	}

	@Override
	public boolean test(int px, int py, int pz) {
		if (px == this.target.getX() && py == this.target.getY() && pz == this.target.getZ()) {
			return false;
		}
		Vec3 eye = new Vec3(px + 0.5, py + this.eyeHeight, pz + 0.5);
		Vec3 center = Vec3.atCenterOf(this.target);
		double rough = this.reach + 0.9;
		if (eye.distanceToSqr(center) > rough * rough) {
			return false;
		}
		return this.placing ? this.seesSupport(eye) : this.seesTarget(eye);
	}

	private boolean seesTarget(Vec3 eye) {
		Vec3 center = Vec3.atCenterOf(this.target);
		for (Direction face : orderedDirections(eye, center)) {
			Vec3 point = AimPoints.faceCenter(this.target, face);
			if (eye.distanceTo(point) > this.reach) {
				continue;
			}
			Vec3 normal = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
			BlockHitResult hit = this.clip(eye, point.add(normal.scale(0.002)));
			if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(this.target)
					&& hit.getDirection() == face) {
				return true;
			}
		}
		return false;
	}

	private boolean seesSupport(Vec3 eye) {
		Vec3 placeCenter = Vec3.atCenterOf(this.target);
		for (Direction offset : orderedDirections(eye, placeCenter)) {
			BlockPos supportPos = this.target.relative(offset);
			Direction face = offset.getOpposite();
			if (!InteractionUtil.isUsableSupport(this.level, supportPos, face)
					|| !PlacementAction.isSafeSupport(this.level, supportPos)) {
				continue;
			}
			Vec3 point = AimPoints.faceCenter(supportPos, face);
			if (eye.distanceTo(point) > this.reach) {
				continue;
			}
			Vec3 normal = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
			BlockHitResult hit = this.clip(eye, point.add(normal.scale(0.002)));
			if (InteractionUtil.hitsFace(hit, supportPos, face)) {
				return true;
			}
		}
		return false;
	}

	private BlockHitResult clip(Vec3 from, Vec3 to) {
		return this.level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE,
				ClipContext.Fluid.NONE, this.player));
	}

	/** All six directions, ordered from most toward the eye to least. */
	private static List<Direction> orderedDirections(Vec3 eye, Vec3 center) {
		Vec3 toEye = eye.subtract(center);
		double length = toEye.length();
		Vec3 unit = length < 1.0e-4 ? new Vec3(0.0, 1.0, 0.0) : toEye.scale(1.0 / length);
		List<Direction> directions = new ArrayList<>(List.of(Direction.values()));
		directions.sort(Comparator.comparingDouble((Direction d) ->
				unit.x * d.getStepX() + unit.y * d.getStepY() + unit.z * d.getStepZ()).reversed());
		return directions;
	}

	@Override
	public double heuristic(int px, int py, int pz) {
		int dx = Math.abs(px - this.target.getX());
		int dz = Math.abs(pz - this.target.getZ());
		double horizontal = Math.max(dx, dz) + (Math.sqrt(2.0) - 1.0) * Math.min(dx, dz);
		double vertical = Math.max(0.0, Math.abs(py - this.target.getY()) - 1.0);
		return Math.max(0.0, horizontal + 0.85 * vertical - this.reach * 0.8);
	}

	@Override
	public String toString() {
		return (this.placing ? "placeAt(" : "mineAt(") + this.target.getX() + "," + this.target.getY()
				+ "," + this.target.getZ() + ")";
	}
}
