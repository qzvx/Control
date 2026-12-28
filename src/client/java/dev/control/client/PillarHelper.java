package dev.control.client;

import dev.control.core.human.InteractionGate;
import dev.control.core.human.LookMath;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Pillars up one block: aim at the top face of the support block, jump, and
 * place a scaffold block into the vacated feet cell while airborne.
 */
public final class PillarHelper {
	public enum Status { RUNNING, DONE, FAILED }

	private static final int MAX_AIR_TICKS = 60;
	/** Normal jump peak height in blocks. */
	private static final double PEAK_RISE = 1.25;

	private final BlockPos placePos;
	private final BlockPos destination;
	private final BlockPos supportPos;
	private final InteractionGate gate = new InteractionGate();

	private AimPoints.FaceAim sample;
	private float aimYaw;
	private float aimPitch;
	private int toolWait;
	private int pauseTicks;
	private int attempts;
	private int airTicks;
	private boolean jumped;
	private boolean used;
	private double jumpStartY;
	private String failure;

	public PillarHelper(int x, int fromY, int z) {
		this.placePos = new BlockPos(x, fromY, z);
		this.destination = new BlockPos(x, fromY + 1, z);
		this.supportPos = new BlockPos(x, fromY - 1, z);
	}

	public String failure() {
		return this.failure;
	}

	public Status tick(TaskContext ctx) {
		ClientLevel level = ctx.level();
		LocalPlayer player = ctx.player();

		if (isPlaced(level, this.placePos)) {
			if (player.onGround()) {
				if (player.blockPosition().equals(this.destination)) {
					return Status.DONE;
				}
				this.failure = "pillar landed at " + format(player.blockPosition());
				return Status.FAILED;
			}
			return Status.RUNNING;
		}
		if (!InteractionUtil.isUsableSupport(level, this.supportPos, Direction.UP)) {
			this.failure = "support below " + format(this.placePos) + " is no longer solid";
			return Status.FAILED;
		}
		if (this.pauseTicks > 0) {
			this.pauseTicks--;
			return Status.RUNNING;
		}
		if (this.toolWait > 0) {
			this.toolWait--;
			return Status.RUNNING;
		}
		int slot = InventoryUtil.findScaffoldSlot(player, level);
		if (slot < 0) {
			this.failure = "no full building block in the hotbar";
			return Status.FAILED;
		}
		if (slot != player.getInventory().getSelectedSlot()) {
			InventoryUtil.select(player, slot);
			this.toolWait = ctx.timing.toolSwapTicks();
			return Status.RUNNING;
		}

		if (this.sample == null) {
			this.sample = AimPoints.sampleFace(level, player, this.supportPos, Direction.UP,
					ctx.timing, InteractionUtil.reach(player));
			if (this.sample == null) {
				this.failure = "cannot see the top face of " + format(this.supportPos);
				return Status.FAILED;
			}
			// Aim from where the eye will be at the jump peak, so the same
			// fixed camera angle lands on the sampled point at the top of the
			// jump without moving the mouse mid-air. From the standing eye
			// this steeper angle still hits the support's top face.
			Vec3 eye = player.getEyePosition();
			Vec3 point = this.sample.point();
			double dx = point.x - eye.x;
			double dy = point.y - (eye.y + PEAK_RISE);
			double dz = point.z - eye.z;
			this.aimYaw = LookMath.yaw(dx, dy, dz);
			this.aimPitch = LookMath.pitch(dx, dy, dz);
			this.gate.arm(ctx.timing.dwellTicks());
		}

		if (!this.jumped) {
			ctx.aim.request(this.aimYaw, this.aimPitch);
			BlockHitResult hit = InteractionUtil.viewHit(level, player);
			boolean onSupport = InteractionUtil.hitsFace(hit, this.supportPos, Direction.UP);
			if (this.gate.tick(onSupport, ctx.aim.isQuiet())) {
				this.jumpStartY = player.getY();
				this.jumped = true;
				this.used = false;
				this.airTicks = 0;
				ctx.keys.jump(true);
			}
			return Status.RUNNING;
		}

		this.airTicks++;
		if (this.airTicks > MAX_AIR_TICKS) {
			this.failure = "pillar jump did not land";
			return Status.FAILED;
		}
		if (player.onGround() && player.getY() <= this.jumpStartY + 0.02) {
			this.attempts++;
			if (this.attempts >= 5) {
				this.failure = "could not place scaffold at " + format(this.placePos);
				return Status.FAILED;
			}
			this.jumped = false;
			this.used = false;
			this.sample = null;
			this.gate.disarm();
			this.pauseTicks = ctx.timing.retryPauseTicks();
			return Status.RUNNING;
		}
		if (!this.used) {
			// The camera stays at the pre-jump angle; check the live ray.
			// Wait until late in the jump arc so the server's slightly older
			// position is also clear of the cell before the packet lands.
			BlockHitResult hit = InteractionUtil.viewHit(level, player);
			if (player.getY() >= this.jumpStartY + 1.20
					&& InteractionUtil.hitsFace(hit, this.supportPos, Direction.UP)) {
				InteractionUtil.useOn(ctx, hit);
				this.used = true;
			}
		}
		return Status.RUNNING;
	}

	private static boolean isPlaced(ClientLevel level, BlockPos pos) {
		return level.getBlockState(pos).isCollisionShapeFullBlock(level, pos);
	}

	private static String format(BlockPos pos) {
		return pos.getX() + " " + pos.getY() + " " + pos.getZ();
	}
}
