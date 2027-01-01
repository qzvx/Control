package dev.control.client;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import java.util.Locale;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

/** Registers the client-side /control command tree. */
public final class ControlCommands {
	private ControlCommands() {
	}

	public static void register(CommandDispatcher<FabricClientCommandSource> dispatcher, ControlController controller) {
		dispatcher.register(ClientCommands.literal("control")
				.then(coords("goto", (x, y, z) ->
						controller.submit(new GotoTask(x, y, z), "goto " + x + " " + y + " " + z)))
				.then(coords("mine", (x, y, z) ->
						controller.submit(new MineTask(new BlockPos(x, y, z)), "mine " + x + " " + y + " " + z)))
				.then(coords("place", (x, y, z) ->
						controller.submit(new PlaceTask(new BlockPos(x, y, z)), "place " + x + " " + y + " " + z)))
				.then(ClientCommands.literal("look")
						.then(ClientCommands.argument("yaw", FloatArgumentType.floatArg(-180.0f, 180.0f))
								.then(ClientCommands.argument("pitch", FloatArgumentType.floatArg(-90.0f, 90.0f))
										.executes(ctx -> {
											float yaw = FloatArgumentType.getFloat(ctx, "yaw");
											float pitch = FloatArgumentType.getFloat(ctx, "pitch");
											controller.submit(new LookTask(yaw, pitch),
													String.format(Locale.ROOT, "look %.1f %.1f", yaw, pitch));
											return 1;
										}))))
				.then(ClientCommands.literal("stop").executes(ctx -> {
					controller.manualStop();
					return 1;
				}))
				.then(ClientCommands.literal("status").executes(ctx -> {
					ctx.getSource().sendFeedback(Component.literal("[control] " + controller.status()));
					return 1;
				}))
				.then(ClientCommands.literal("trace")
						.executes(ctx -> {
							ctx.getSource().sendFeedback(Component.literal("[control] " + controller.traceStatus()));
							return 1;
						})
						.then(ClientCommands.literal("on").executes(ctx -> {
							ctx.getSource().sendFeedback(Component.literal("[control] " + controller.setTraceEnabled(true)));
							return 1;
						}))
						.then(ClientCommands.literal("off").executes(ctx -> {
							ctx.getSource().sendFeedback(Component.literal("[control] " + controller.setTraceEnabled(false)));
							return 1;
						})))
				.then(ClientCommands.literal("setup").executes(ctx -> {
					controller.setup();
					return 1;
				})));
	}

	@FunctionalInterface
	private interface CoordAction {
		void run(int x, int y, int z);
	}

	private static LiteralArgumentBuilder<FabricClientCommandSource> coords(String name, CoordAction action) {
		return ClientCommands.literal(name)
				.then(ClientCommands.argument("x", IntegerArgumentType.integer())
						.then(ClientCommands.argument("y", IntegerArgumentType.integer(-2048, 2048))
								.then(ClientCommands.argument("z", IntegerArgumentType.integer())
										.executes(ctx -> {
											int x = IntegerArgumentType.getInteger(ctx, "x");
											int y = IntegerArgumentType.getInteger(ctx, "y");
											int z = IntegerArgumentType.getInteger(ctx, "z");
											action.run(x, y, z);
											return 1;
										}))));
	}
}
