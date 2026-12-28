package dev.control.client;

import dev.control.core.human.HumanTiming;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;

/** Owns the active task and drives the input layers once per client tick. */
public final class ControlController {
	private final Minecraft mc;
	private final Path configDir;
	private final String modVersion;
	private final HumanTiming timing;
	private final AimController aim;
	private final KeyboardModel keys;
	private final TaskContext ctx;

	private BotTask task;
	private String taskLabel = "";
	private boolean setupRunning;

	public ControlController(Path configDir, String modVersion, HumanTiming timing) {
		this.mc = Minecraft.getInstance();
		this.configDir = configDir;
		this.modVersion = modVersion;
		this.timing = timing;
		this.aim = new AimController(this.mc, configDir, modVersion, timing);
		this.keys = new KeyboardModel();
		this.ctx = new TaskContext(this.mc, timing, this.aim, this.keys);
	}

	public void onStartTick(Minecraft client) {
		if (this.task == null) {
			// Idle: leave the player's own key mappings untouched.
			return;
		}
		this.keys.beginTick();
		this.aim.beginTick();
		if (this.task != null) {
			String invalid = this.invalidReason();
			if (invalid != null) {
				String label = this.taskLabel;
				this.stopInternal();
				if (!"disconnected".equals(invalid)) {
					this.feedback("Stopped " + label + ": " + invalid);
				}
			} else {
				TaskStatus status;
				try {
					status = this.task.tick(this.ctx);
				} catch (RuntimeException e) {
					String label = this.taskLabel;
					this.stopInternal();
					this.feedback("Stopped " + label + ": internal error (" + e.getMessage() + ")");
					status = null;
				}
				if (status == TaskStatus.DONE) {
					String label = this.taskLabel;
					this.stopInternal();
					this.feedback("Done: " + label);
				} else if (status == TaskStatus.FAILED) {
					String label = this.taskLabel;
					String why = this.task.failReason();
					this.stopInternal();
					this.feedback("Stopped " + label + ": " + (why == null ? "failed" : why));
				}
			}
		}
		if (this.task != null) {
			this.aim.endTick();
			this.keys.endTick(this.mc, this.timing);
		}
		// When the task ended inside this tick, stopInternal already released
		// keys and cancelled aim, so no end-of-tick apply is needed.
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
			this.stopInternal();
			this.feedback("Replaced " + this.taskLabel + ".");
		}
		this.task = next;
		this.taskLabel = label;
		this.feedback("Started " + label + ".");
	}

	public void manualStop() {
		if (this.task == null) {
			this.feedback("Nothing is running.");
			return;
		}
		String label = this.taskLabel;
		this.stopInternal();
		this.feedback("Stopped " + label + ".");
	}

	private void stopInternal() {
		if (this.task != null) {
			try {
				this.task.cancel(this.ctx);
			} catch (RuntimeException ignored) {
				// The task is being discarded anyway; still release keys and aim below.
			}
			this.task = null;
			this.taskLabel = "";
		}
		this.keys.releaseAll(this.mc);
		this.aim.cancel();
		if (this.mc.gameMode != null) {
			this.mc.gameMode.stopDestroyBlock();
		}
	}

	public boolean isRunning() {
		return this.task != null;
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
		this.stopInternal();
		this.aim.shutdown();
	}

	private void feedback(String text) {
		if (this.mc.gui == null || this.mc.gui.hud == null) {
			return;
		}
		this.mc.gui.hud.getChat().addClientSystemMessage(Component.literal("[control] " + text));
	}
}
