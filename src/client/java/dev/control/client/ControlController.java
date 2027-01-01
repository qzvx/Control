package dev.control.client;

import dev.control.core.human.HumanTiming;
import java.nio.file.Path;
import java.util.Arrays;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;

/** Owns the active task and drives the input layers once per client tick. */
public final class ControlController {
	private final Minecraft mc;
	private final Path configDir;
	private final String modVersion;
	private final HumanTiming timing;
	private final AimTrace trace;
	private final AimController aim;
	private final KeyboardModel keys;
	private final TaskContext ctx;

	private BotTask task;
	private String taskLabel = "";
	private boolean setupRunning;

	public ControlController(Path configDir, Path traceDir, String modVersion, HumanTiming timing) {
		this.mc = Minecraft.getInstance();
		this.configDir = configDir;
		this.modVersion = modVersion;
		this.timing = timing;
		this.trace = new AimTrace(traceDir);
		this.aim = new AimController(this.mc, configDir, modVersion, timing, this.trace);
		this.keys = new KeyboardModel();
		this.ctx = new TaskContext(this.mc, timing, this.aim, this.keys, this.trace);
	}

	public void onStartTick(Minecraft client) {
		if (this.task == null) {
			return;
		}
		LocalPlayer player = this.mc.player;
		this.keys.beginTick();
		this.aim.beginTick();
		if (player == null) {
			this.trace.beginTick(0.0f, 0.0f);
		} else {
			this.trace.beginTick(player.getYRot(), player.getXRot());
		}

		String invalid = this.invalidReason();
		if (invalid != null) {
			String label = this.taskLabel;
			this.trace.event("invalid " + invalid);
			this.stopInternal("invalid " + invalid);
			if (!"disconnected".equals(invalid)) {
				this.feedback("Stopped " + label + ": " + invalid);
			}
		} else {
			TaskStatus status;
			try {
				status = this.task.tick(this.ctx);
			} catch (RuntimeException e) {
				String label = this.taskLabel;
				this.trace.event("error " + e);
				this.trace.note(stackTrace(e));
				this.stopInternal("internal error");
				this.feedback("Stopped " + label + ": internal error (" + e.getMessage() + ")");
				status = null;
			}
			if (status == TaskStatus.DONE) {
				String label = this.taskLabel;
				this.trace.event("done");
				this.stopInternal("done");
				this.feedback("Done: " + label);
			} else if (status == TaskStatus.FAILED) {
				String label = this.taskLabel;
				String why = this.task.failReason();
				this.trace.event("failed " + (why == null ? "" : why));
				this.stopInternal("failed");
				this.feedback("Stopped " + label + ": " + (why == null ? "failed" : why));
			}
		}
		// stopInternal already released keys and aim when the task ended.
		if (this.task != null) {
			this.aim.endTick();
			this.keys.endTick(this.mc, this.timing);
		}
		this.flushTrace(player);
	}

	private void flushTrace(LocalPlayer player) {
		if (!this.trace.isTickOpen()) {
			return;
		}
		this.trace.keys(this.keys.activeKeys(), this.keys.wantedKeys());
		if (player == null) {
			this.trace.endTick(0.0f, 0.0f, 0.0, 0.0, 0.0, false, false, 0.0);
		} else {
			double speed = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z) * 20.0;
			this.trace.endTick(player.getYRot(), player.getXRot(), player.getX(), player.getY(), player.getZ(),
					player.onGround(), player.horizontalCollision, speed);
		}
		if (this.task == null) {
			this.trace.finishTask();
		}
	}

	private static String stackTrace(Throwable e) {
		return e + " at " + Arrays.toString(e.getStackTrace());
	}

	private String invalidReason() {
		LocalPlayer player = this.mc.player;
		if (player == null || this.mc.level == null || this.mc.gameMode == null) {
			return "disconnected";
		}
		if (player.isDeadOrDying()) {
			return "player died";
		}
		if (player.isSpectator()) {
			return "spectator mode";
		}
		if (player.isPassenger()) {
			return "riding a vehicle";
		}
		if (this.mc.gui.screen() != null) {
			return "a screen was opened";
		}
		return null;
	}

	public void submit(BotTask next, String label) {
		if (this.mc.player == null || this.mc.level == null || this.mc.gameMode == null) {
			this.feedback("Join a world first.");
			return;
		}
		if (this.task != null) {
			String previous = this.taskLabel;
			this.stopInternal("replaced");
			this.feedback("Replaced " + previous + ".");
		}
		this.task = next;
		this.taskLabel = label;
		this.trace.beginTask(label);
		this.feedback("Started " + label + ".");
	}

	public void manualStop() {
		if (this.task == null) {
			this.feedback("Nothing is running.");
			return;
		}
		String label = this.taskLabel;
		this.stopInternal("manual stop");
		this.feedback("Stopped " + label + ".");
	}

	private void stopInternal(String reason) {
		this.trace.event("task-end " + reason);
		if (this.task != null) {
			try {
				this.task.cancel(this.ctx);
			} catch (RuntimeException e) {
				// The task is being discarded anyway; still release keys and aim below.
				this.trace.note("cancel failed: " + stackTrace(e));
			}
			this.task = null;
			this.taskLabel = "";
		}
		this.keys.releaseAll(this.mc);
		this.aim.cancel();
		if (this.mc.gameMode != null) {
			this.mc.gameMode.stopDestroyBlock();
		}
		if (!this.trace.isTickOpen()) {
			this.trace.finishTask();
		}
	}

	public String traceStatus() {
		String state = this.trace.isEnabled() ? "on" : "off";
		if (this.trace.isRecording()) {
			return "trace " + state + ", recording to " + this.trace.currentFile()
					+ " (" + this.trace.rowsWritten() + " rows)";
		}
		return "trace " + state + ", files in " + this.trace.directory();
	}

	public String setTraceEnabled(boolean on) {
		this.trace.setEnabled(on);
		if (!on) {
			this.trace.finishTask();
			return "trace off";
		}
		if (this.task != null && !this.trace.isRecording()) {
			this.trace.beginTask(this.taskLabel);
			return "trace on, recording this task to " + this.trace.currentFile();
		}
		return "trace on, files in " + this.trace.directory();
	}

		public String status() {
		StringBuilder builder = new StringBuilder();
		if (this.task == null) {
			builder.append("idle");
		} else {
			builder.append("running ").append(this.taskLabel);
			String detail = this.task.describe();
			if (detail != null && !detail.isBlank()) {
				builder.append(" (").append(detail).append(")");
			}
		}
		builder.append("; aim ").append(this.aim.describe());
		if (this.setupRunning) {
			builder.append("; setup running");
		}
		return builder.toString();
	}

	public void setup() {
		if (this.setupRunning) {
			this.feedback("Sidecar setup is already running.");
			return;
		}
		this.setupRunning = true;
		this.feedback("Starting sidecar setup in the background.");
		Thread thread = new Thread(() -> {
			String result;
			try {
				Path sidecarDir = SidecarResources.extract(this.configDir, this.modVersion);
				SidecarSetup.run(this.configDir, sidecarDir, message -> this.mc.execute(() -> this.feedback(message)));
				result = "Restarting the sidecar warmup.";
			} catch (Exception e) {
				result = "Sidecar setup failed: " + (e.getMessage() == null ? e.toString() : e.getMessage());
			}
			String finalMessage = result;
			this.mc.execute(() -> {
				this.setupRunning = false;
				this.feedback(finalMessage);
				this.aim.abcurves().restartWarmup();
			});
		}, "control-sidecar-setup");
		thread.setDaemon(true);
		thread.start();
	}

	public void shutdown() {
		this.stopInternal("shutdown");
		this.trace.finishTask();
		this.aim.shutdown();
	}

	private void feedback(String text) {
		if (this.mc.gui == null || this.mc.gui.hud == null) {
			return;
		}
		this.mc.gui.hud.getChat().addClientSystemMessage(Component.literal("[control] " + text));
	}
}
