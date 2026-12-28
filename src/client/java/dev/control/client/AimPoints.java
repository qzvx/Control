package dev.control.client;

import dev.control.core.human.HumanTiming;
import dev.control.core.human.LookMath;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Samples human aim points inside a block face. Points stay between 0.15 and
 * 0.85 of each face axis and are only accepted when a raycast from the current
 * eye position hits exactly that block and face.
 */
public final class AimPoints {
	public record FaceAim(Vec3 point, float yaw, float pitch, Direction face, BlockHitResult hit) {
	}

	private static final int MAX_ATTEMPTS = 12;

	private AimPoints() {
	}

	/** Faces of the block that point toward the eye, most direct first. */
	public static List<Direction> visibleFaces(Level level, Entity entity, BlockPos pos) {
		Vec3 eye = entity.getEyePosition();
		Vec3 center = new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
		Vec3 toEye = eye.subtract(center);
		double length = toEye.length();
		List<Direction> faces = new ArrayList<>(6);
		if (length < 1.0e-4) {
			return faces;
		}
		Vec3 unit = toEye.scale(1.0 / length);
		for (Direction direction : Direction.values()) {
			double dot = unit.x * direction.getStepX() + unit.y * direction.getStepY() + unit.z * direction.getStepZ();
			if (dot > 0.02) {
				faces.add(direction);
			}
		}
		faces.sort(Comparator.comparingDouble((Direction d) -> faceDot(unit, d)).reversed());
		return faces;
	}

	private static double faceDot(Vec3 unit, Direction direction) {
		return unit.x * direction.getStepX() + unit.y * direction.getStepY() + unit.z * direction.getStepZ();
	}

	/** Samples one aim point on the given face, or null when no ray reaches it. */
	public static FaceAim sampleFace(Level level, Entity entity, BlockPos pos, Direction face,
			HumanTiming timing, double reach) {
		Vec3 eye = entity.getEyePosition();
		Vec3 faceCenter = faceCenter(pos, face);
		Vec3 normal = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
		if (eye.subtract(faceCenter).dot(normal) <= 0.01) {
			return null;
		}
		for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
			Vec3 point = pointOnFace(pos, face, timing.range(0.15, 0.85), timing.range(0.15, 0.85));
			Vec3 outside = point.add(normal.scale(0.002));
			if (eye.distanceTo(point) > reach) {
				continue;
			}
			BlockHitResult hit = level.clip(new net.minecraft.world.level.ClipContext(
					eye, outside, net.minecraft.world.level.ClipContext.Block.OUTLINE,
					net.minecraft.world.level.ClipContext.Fluid.NONE, entity));
			if (hit.getType() != HitResult.Type.BLOCK
					|| !hit.getBlockPos().equals(pos)
					|| hit.getDirection() != face) {
				continue;
			}
			double dx = point.x - eye.x;
			double dy = point.y - eye.y;
			double dz = point.z - eye.z;
			return new FaceAim(point, LookMath.yaw(dx, dy, dz), LookMath.pitch(dx, dy, dz), face, hit);
		}
		return null;
	}

	/** Tries visible faces in order and returns the first reachable sample. */
	public static FaceAim sampleBlock(Level level, Entity entity, BlockPos pos, HumanTiming timing, double reach) {
		for (Direction face : visibleFaces(level, entity, pos)) {
			FaceAim sample = sampleFace(level, entity, pos, face, timing, reach);
			if (sample != null) {
				return sample;
			}
		}
		return null;
	}

	public static Vec3 faceCenter(BlockPos pos, Direction face) {
		return new Vec3(
				pos.getX() + 0.5 + face.getStepX() * 0.5,
				pos.getY() + 0.5 + face.getStepY() * 0.5,
				pos.getZ() + 0.5 + face.getStepZ() * 0.5);
	}

	/** Point on a face with u and v in [0, 1] across the two tangent axes. */
	public static Vec3 pointOnFace(BlockPos pos, Direction face, double u, double v) {
		double x = pos.getX();
		double y = pos.getY();
		double z = pos.getZ();
		return switch (face.getAxis()) {
			case Y -> new Vec3(x + u, y + (face == Direction.UP ? 1.0 : 0.0), z + v);
			case X -> new Vec3(x + (face == Direction.EAST ? 1.0 : 0.0), y + u, z + v);
			case Z -> new Vec3(x + u, y + v, z + (face == Direction.SOUTH ? 1.0 : 0.0));
		};
	}
}
