package dev.control.client;

import dev.control.core.human.HumanTiming;
import dev.control.core.human.InternalAimModel;
import dev.control.core.human.LookMath;
import dev.control.core.human.Sensitivity;
import java.io.IOException;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Routes look requests to the ABCurves sidecar when it is ready, otherwise to
 * the internal mouse model. Mouse counts are applied with the exact vanilla
 * turn path, so the camera and the rotation sent to the server are always the
 * same value. No other code writes player rotation.
 */
public final class AimController {
	private static final Logger LOG = LoggerFactory.getLogger("control");

	private final Minecraft mc;
	private final HumanTiming timing;
	private final AbcurvesBackend abcurves;

	private InternalAimModel internal;
	private double internalSensitivity;

	private boolean requested;
	private boolean active;
	private boolean sidecarMode;
	private float targetYaw;
	private float targetPitch;
	private int quietTicks;
	private int activeTicks;
	private InternalAimModel.Counts lastCounts = InternalAimModel.Counts.ZERO;
	private long steps;
	private long sidecarSteps;
	private long internalSteps;
	private String fallbackReason;

	public AimController(Minecraft mc, Path configDir, String modVersion, HumanTiming timing) {
		this.mc = mc;
		this.timing = timing;
		this.abcurves = new AbcurvesBackend(configDir, modVersion);
		// Client entrypoints run before Minecraft.options exists, so the
		// internal model is created lazily once a task first asks for aim.
		this.internalSensitivity = Double.NaN;
		this.abcurves.startWarmup();
	}

	private double sensitivity() {
		return this.mc.options.sensitivity().get();
	}

	public void beginTick() {
		this.requested = false;
	}

	/** Asks the aim layer to point at the given absolute angles this tick. */
	public void request(float yaw, float pitch) {
		float clampedPitch = Math.max(-89.0f, Math.min(89.0f, pitch));
		if (!this.requested) {
			this.requested = true;
			if (!this.active || this.mc.player == null) {
				this.active = true;
				this.activeTicks = 0;
				this.quietTicks = 0;
				LocalPlayer player = this.mc.player;
				float actualYaw = player == null ? 0.0f : player.getYRot();
				float actualPitch = player == null ? 0.0f : player.getXRot();
				double sens = sensitivity();
				this.sidecarMode = this.abcurves.isReady()
						&& this.abcurves.ensureAnchored(sens, actualYaw, actualPitch, timing.random().nextLong());
				if (!this.sidecarMode) {
					resetInternal(actualYaw, actualPitch);
				}
			} else if (this.sidecarMode && this.mc.player != null) {
				// The player may have moved the mouse or changed sensitivity
				// while the bot was aiming. Re-anchor the warm sidecar stream
				// when the camera no longer matches it.
				LocalPlayer player = this.mc.player;
				if (!this.abcurves.ensureAnchored(sensitivity(), player.getYRot(), player.getXRot(), 0L)) {
					fallback("sidecar could not re-anchor");
				}
			} else if (!this.sidecarMode && this.mc.player != null) {
				LocalPlayer player = this.mc.player;
				double sens = sensitivity();
				if (this.abcurves.isReady()
						&& this.abcurves.ensureAnchored(sens, player.getYRot(), player.getXRot(), timing.random().nextLong())) {
					// The sidecar finished warming up while a task was already
					// aiming: switch over at the current camera angle.
					this.sidecarMode = true;
					this.fallbackReason = null;
				} else if (this.internal == null) {
					resetInternal(player.getYRot(), player.getXRot());
				} else {
					// Same guard for the internal model: if the real camera no
					// longer matches the model state, restart from the real one.
					float driftYaw = Math.abs(LookMath.delta(this.internal.yaw(), player.getYRot()));
					float driftPitch = Math.abs(this.internal.pitch() - player.getXRot());
					if (driftYaw > 0.25f || driftPitch > 0.25f
							|| Math.abs(this.internalSensitivity - sens) > 1.0e-9) {
						resetInternal(player.getYRot(), player.getXRot());
					}
				}
			}
		}
		this.targetYaw = yaw;
		this.targetPitch = clampedPitch;
	}

	/** Applies one model step and turns the player by the resulting mouse counts. */
	public void endTick() {
		if (!this.requested || this.mc.player == null || !this.active) {
			this.active = false;
			this.quietTicks = 0;
			this.lastCounts = InternalAimModel.Counts.ZERO;
			return;
		}
		InternalAimModel.Counts counts;
		if (this.sidecarMode) {
			try {
				counts = this.abcurves.step(this.targetYaw, this.targetPitch);
				this.sidecarSteps++;
			} catch (IOException e) {
				fallback(e.getMessage() == null ? "sidecar error" : e.getMessage());
				counts = internalStep(this.targetYaw, this.targetPitch);
			}
		} else {
			counts = internalStep(this.targetYaw, this.targetPitch);
		}
		if (counts == null) {
			counts = InternalAimModel.Counts.ZERO;
		}
		this.lastCounts = counts;
		this.activeTicks++;
		this.steps++;
		if (counts.dx() != 0 || counts.dy() != 0) {
			double scale = Sensitivity.turnScale(sensitivity());
			this.mc.player.turn(counts.dx() * scale, counts.dy() * scale);
			this.quietTicks = 0;
		} else {
			this.quietTicks++;
		}
	}

	private InternalAimModel.Counts internalStep(float yaw, float pitch) {
		this.sidecarMode = false;
		LocalPlayer player = this.mc.player;
		if (!ensureInternal(sensitivity()) && player != null) {
			this.internal.reset(player.getYRot(), player.getXRot());
		}
		this.internal.setTarget(yaw, pitch, true);
		this.internalSteps++;
		return this.internal.step();
	}

	private boolean ensureInternal(double sens) {
		if (this.internal != null && Math.abs(this.internalSensitivity - sens) <= 1.0e-9) {
			return true;
		}
		this.internalSensitivity = Sensitivity.degreesPerCount(sens);
		this.internal = new InternalAimModel(this.internalSensitivity, timing.random().nextLong());
		return false;
	}

	private void resetInternal(float yaw, float pitch) {
		ensureInternal(sensitivity());
		this.internal.reset(yaw, pitch);
	}

	private void fallback(String reason) {
		this.fallbackReason = reason;
		this.sidecarMode = false;
		LocalPlayer player = this.mc.player;
		if (player != null) {
			resetInternal(player.getYRot(), player.getXRot());
		}
		LOG.warn("ABCurves step failed, continuing with internal aim model: {}", reason);
	}

	/** Drops the current request; the camera simply stays where it is. */
	public void cancel() {
		this.requested = false;
		this.active = false;
		this.quietTicks = 0;
		this.lastCounts = InternalAimModel.Counts.ZERO;
	}

	/** True when the model produced no mouse counts for at least two ticks. */
	public boolean isQuiet() {
		return this.active && this.quietTicks >= 2;
	}

	public boolean isActive() {
		return this.active;
	}

	public int quietTicks() {
		return this.quietTicks;
	}

	public InternalAimModel.Counts lastCounts() {
		return this.lastCounts;
	}

	public int activeTicks() {
		return this.activeTicks;
	}

	public AbcurvesBackend abcurves() {
		return this.abcurves;
	}

	public String describe() {
		String backend = this.sidecarMode ? "abcurves" : "internal";
		return backend + " (sidecar " + this.abcurves.status() + ", steps " + this.steps
				+ ", abcurves " + this.sidecarSteps + ", internal " + this.internalSteps
				+ (this.fallbackReason == null ? "" : ", fallback " + this.fallbackReason) + ")";
	}

	public void shutdown() {
		this.abcurves.close();
	}
}
