package dev.control.client;

import dev.control.core.human.HumanTiming;
import dev.control.core.human.LookMath;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Samples human aim points inside a block face.
 *
 * <p>When the current view is known, a face is chosen by angular distance from
 * the cursor instead of a fixed geometric order, and the sample starts at the
 * point where the cursor already meets that face, nudged by a small jitter.
 * That keeps the camera from swinging to unrelated points when the next block
 * is beside the previous one. Samples are centre-weighted (a truncated normal
 * around the middle of the face) so clicks rarely land near an occluded edge,
 * and only points verified by a raycast are accepted.
 */
public final class AimPoints {
	public record FaceAim(Vec3 point, float yaw, float pitch, Direction face, BlockHitResult hit) {
	}

	private static final int RANDOM_ATTEMPTS = 8;
	private static final double JITTER = 0.06;
	private static final double MIN_UV = 0.16;
	private static final double MAX_UV = 0.84;
	private static final double SIGMA_UV = 0.17;
	/** How far the verification ray continues past the clicked point into the block. */
	private static final double RAY_INSET = 0.002;
	/**
	 * Interior face points tested by both the approach goal and the sampler.
	 * Vanilla's block clip only visits cells the ray actually passes through,
	 * so the ray has to end just inside the target block. Testing the same
	 * points in the goal and the action keeps them from disagreeing about
	 * whether a face is visible from a standing cell.
	 */
	private static final double[][] CANDIDATE_UV = {
			{0.5, 0.5},
			{0.32, 0.32}, {0.68, 0.32}, {0.32, 0.68}, {0.68, 0.68},
			{0.5, 0.3}, {0.5, 0.7}, {0.3, 0.5}, {0.7, 0.5}
	};

	private AimPoints() {
	}

	/** Faces of the block whose outward normal points toward the eye. */
	private static List<Direction> visibleFaces(Entity entity, BlockPos pos) {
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
		return faces;
	}

	/** Unit view vector for vanilla yaw/pitch (pitch positive looking down). */
	public static Vec3 viewVector(float yaw, float pitch) {
		double yawRad = Math.toRadians(yaw + 90.0);
		double pitchRad = Math.toRadians(-pitch);
		double cos = Math.cos(pitchRad);
		return new Vec3(Math.cos(yawRad) * cos, Math.sin(pitchRad), Math.sin(yawRad) * cos);
	}

	/** Angle in degrees between the given view and the point from the eye. */
	public static double angleTo(Vec3 eye, float yaw, float pitch, Vec3 point) {
		Vec3 dir = point.subtract(eye);
		double length = dir.length();
		if (length < 1.0e-6) {
			return 0.0;
		}
		Vec3 unit = dir.scale(1.0 / length);
		Vec3 view = viewVector(yaw, pitch);
		double dot = Math.max(-1.0, Math.min(1.0, view.dot(unit)));
		return Math.toDegrees(Math.acos(dot));
	}

	/** Samples a centre-weighted aim point on one face, or returns null when no ray reaches it. */
	public static FaceAim sampleFace(Level level, Entity entity, BlockPos pos, Direction face,
			HumanTiming timing, double reach) {
		return sampleFaceNear(level, entity, pos, face, timing, reach,
				entity.getYRot(), entity.getXRot());
	}

	/**
	 * Samples an aim point on the face, starting near where the current view
	 * ray meets the face plane (clamped inside the face, with small jitter) and
	 * falling back to centre-weighted interior points.
	 */
	public static FaceAim sampleFaceNear(Level level, Entity entity, BlockPos pos, Direction face,
			HumanTiming timing, double reach, float yaw, float pitch) {
		Vec3 eye = entity.getEyePosition();
		Vec3 faceCenter = faceCenter(pos, face);
		Vec3 normal = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
		if (eye.subtract(faceCenter).dot(normal) <= 0.01) {
			return null;
		}
		Vec3 view = viewVector(yaw, pitch);
		double[] cursorUv = viewOnFace(eye, view, pos, face);
		if (cursorUv != null) {
			// Start near where the cursor already meets the face, first with a
			// small hand jitter and then with the plain projection.
			FaceAim near = sampleAt(level, entity, eye, pos, face, reach,
					clamp(cursorUv[0] + timing.gaussian() * JITTER, 0.2, 0.8),
					clamp(cursorUv[1] + timing.gaussian() * JITTER, 0.2, 0.8));
			if (near != null) {
				return near;
			}
			FaceAim plain = sampleAt(level, entity, eye, pos, face, reach,
					clamp(cursorUv[0], 0.22, 0.78), clamp(cursorUv[1], 0.22, 0.78));
			if (plain != null) {
				return plain;
			}
		}
		// Deterministic interior points come before random draws so every
		// point the approach goal accepts can also be sampled by the action.
		for (double[] uv : CANDIDATE_UV) {
			FaceAim aim = sampleAt(level, entity, eye, pos, face, reach, uv[0], uv[1]);
			if (aim != null) {
				return aim;
			}
		}
		for (int attempt = 0; attempt < RANDOM_ATTEMPTS; attempt++) {
			double u = clamp(0.5 + timing.gaussian() * SIGMA_UV, MIN_UV, MAX_UV);
			double v = clamp(0.5 + timing.gaussian() * SIGMA_UV, MIN_UV, MAX_UV);
			FaceAim aim = sampleAt(level, entity, eye, pos, face, reach, u, v);
			if (aim != null) {
				return aim;
			}
		}
		return null;
	}

	private static FaceAim sampleAt(Level level, Entity entity, Vec3 eye, BlockPos pos, Direction face,
			double reach, double u, double v) {
		Vec3 point = pointOnFace(pos, face, u, v);
		return verify(level, entity, eye, pos, face, point, reach);
	}

	private static FaceAim verify(Level level, Entity entity, Vec3 eye, BlockPos pos, Direction face,
			Vec3 point, double reach) {
		if (eye.distanceTo(point) > reach) {
			return null;
		}
		// The clip has to end inside the block: with the endpoint outside, the
		// ray never visits the cells of the block it is supposed to hit.
		BlockHitResult hit = rayToFace(level, entity, eye, pos, face, point);
		if (hit.getType() != HitResult.Type.BLOCK
				|| !hit.getBlockPos().equals(pos)
				|| hit.getDirection() != face) {
			return null;
		}
		double dx = point.x - eye.x;
		double dy = point.y - eye.y;
		double dz = point.z - eye.z;
		return new FaceAim(point, LookMath.yaw(dx, dy, dz), LookMath.pitch(dx, dy, dz), face, hit);
	}

	private static BlockHitResult rayToFace(Level level, Entity entity, Vec3 eye, BlockPos pos, Direction face,
			Vec3 point) {
		Vec3 normal = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
		Vec3 inside = point.subtract(normal.scale(RAY_INSET));
		return level.clip(new ClipContext(eye, inside, ClipContext.Block.OUTLINE,
				ClipContext.Fluid.NONE, entity));
	}

	/**
	 * True when a standing eye position can actually see a usable interior
	 * point on the face: within reach and unobstructed up to the face plane.
	 * Uses the same candidate points and inset ray as the action sampler.
	 */
	public static boolean faceVisible(Level level, Entity entity, Vec3 eye, BlockPos pos, Direction face,
			double reach) {
		Vec3 normal = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
		if (eye.subtract(faceCenter(pos, face)).dot(normal) <= 0.01) {
			return false;
		}
		for (double[] uv : CANDIDATE_UV) {
			Vec3 point = pointOnFace(pos, face, uv[0], uv[1]);
			if (eye.distanceTo(point) > reach) {
				continue;
			}
			BlockHitResult hit = rayToFace(level, entity, eye, pos, face, point);
			if (hit.getType() == HitResult.Type.BLOCK
					&& hit.getBlockPos().equals(pos)
					&& hit.getDirection() == face) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Picks the face that needs the least turn from the current view and
	 * returns a verified sample on it.
	 */
	public static FaceAim sampleBlock(Level level, Entity entity, BlockPos pos, HumanTiming timing, double reach) {
		float yaw = entity.getYRot();
		float pitch = entity.getXRot();
		Vec3 eye = entity.getEyePosition();
		List<Direction> faces = visibleFaces(entity, pos);
		if (faces.isEmpty()) {
			return null;
		}
		List<Direction> ordered = new ArrayList<>(faces);
		ordered.sort(Comparator.comparingDouble((Direction face) -> {
			double[] uv = viewOnFace(eye, viewVector(yaw, pitch), pos, face);
			Vec3 point = uv == null
					? faceCenter(pos, face)
					: pointOnFace(pos, face, clamp(uv[0], 0.25, 0.75), clamp(uv[1], 0.25, 0.75));
			return angleTo(eye, yaw, pitch, point);
		}));
		for (Direction face : ordered) {
			FaceAim sample = sampleFaceNear(level, entity, pos, face, timing, reach, yaw, pitch);
			if (sample != null) {
				return sample;
			}
		}
		return null;
	}

	/**
	 * Returns {u, v} in face coordinates where the view ray from the eye meets
	 * the face plane, or null when the ray does not travel toward that face.
	 */
	public static double[] viewOnFace(Vec3 eye, Vec3 view, BlockPos pos, Direction face) {
		Vec3 normal = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
		Vec3 faceCenter = faceCenter(pos, face);
		double denom = view.dot(normal);
		if (denom >= -1.0e-4) {
			// The view is not travelling toward the face from outside.
			return null;
		}
		double t = faceCenter.subtract(eye).dot(normal) / denom;
		if (t <= 0.0) {
			return null;
		}
		Vec3 hit = eye.add(view.scale(t));
		double lx = hit.x - pos.getX();
		double ly = hit.y - pos.getY();
		double lz = hit.z - pos.getZ();
		return switch (face.getAxis()) {
			case Y -> new double[] {lx, lz};
			case X -> new double[] {ly, lz};
			case Z -> new double[] {lx, ly};
		};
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

	private static double clamp(double value, double min, double max) {
		return Math.max(min, Math.min(max, value));
	}
}
