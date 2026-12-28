package dev.control.client;

import dev.control.core.human.HumanTiming;
import java.nio.file.Path;
import java.util.concurrent.ThreadLocalRandom;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;

public final class ControlClient implements ClientModInitializer {
	private ControlController controller;

	@Override
	public void onInitializeClient() {
		FabricLoader loader = FabricLoader.getInstance();
		Path configDir = loader.getConfigDir().resolve("control");
		String version = loader.getModContainer("control")
				.map(container -> container.getMetadata().getVersion().getFriendlyString())
				.orElse("dev");
		long seed = System.nanoTime() ^ ThreadLocalRandom.current().nextLong();
		ControlController instance = new ControlController(configDir, version, new HumanTiming(seed));
		this.controller = instance;

		ClientTickEvents.START_CLIENT_TICK.register(instance::onStartTick);
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> ControlCommands.register(dispatcher, instance));
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> instance.shutdown());
	}
}
