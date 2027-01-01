package dev.control.client;

import dev.control.core.human.HumanTiming;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;

/** Shared services handed to every task on each client tick. */
public final class TaskContext {
	public final Minecraft mc;
	public final HumanTiming timing;
	public final AimController aim;
	public final KeyboardModel keys;
	public final AimTrace trace;

	public TaskContext(Minecraft mc, HumanTiming timing, AimController aim, KeyboardModel keys, AimTrace trace) {
		this.mc = mc;
		this.timing = timing;
		this.aim = aim;
		this.keys = keys;
		this.trace = trace;
	}

	public LocalPlayer player() {
		return this.mc.player;
	}

	public ClientLevel level() {
		return this.mc.level;
	}
}
