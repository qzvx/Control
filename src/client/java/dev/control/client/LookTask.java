package dev.control.client;

import dev.control.core.human.LookMath;
import java.util.Locale;
import net.minecraft.client.player.LocalPlayer;

/** Turns the camera toward a fixed angle through the normal mouse path and waits until it rests. */
public final class LookTask implements BotTask {
	private static final int MAX_TICKS = 160;

	private final float yaw;
	private final float pitch;
	private int settledTicks;
	private int age;
	private String failure;

	public LookTask(float yaw, float pitch) {
		this.yaw = yaw;
		this.pitch = Math.max(-89.0f, Math.min(89.0f, pitch));
	}

	@Override
	public TaskStatus tick(TaskContext ctx) {
		if (++this.age > MAX_TICKS) {
			this.failure = "camera did not settle on the requested angle";
			return TaskStatus.FAILED;
		}
		ctx.aim.request(this.yaw, this.pitch);
		LocalPlayer player = ctx.player();
		float yawError = Math.abs(LookMath.delta(player.getYRot(), this.yaw));
		float pitchError = Math.abs(player.getXRot() - this.pitch);
		if (ctx.aim.isQuiet() && yawError <= 1.5f && pitchError <= 1.0f) {
			this.settledTicks++;
			if (this.settledTicks >= 2) {
				return TaskStatus.DONE;
			}
		} else {
			this.settledTicks = 0;
		}
		return TaskStatus.RUNNING;
	}

	@Override
	public String describe() {
		return "look " + String.format(Locale.ROOT, "%.1f %.1f", this.yaw, this.pitch);
	}

	@Override
	public String failReason() {
		return this.failure;
	}
}
