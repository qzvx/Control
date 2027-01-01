package dev.control.replaytool;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import com.mojang.datafixers.util.Pair;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.configuration.ClientConfigurationPacketListener;
import net.minecraft.network.protocol.configuration.ClientboundRegistryDataPacket;
import net.minecraft.network.protocol.common.ClientboundUpdateTagsPacket;
import net.minecraft.network.protocol.configuration.ConfigurationProtocols;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.resources.ResourceProvider;
import net.minecraft.tags.TagLoader;
import net.minecraft.tags.TagNetworkSerialization;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Standalone Flashback replay extractor. Reads the Flashback action container
 * directly and decodes Minecraft packets with the matching clientbound codec
 * and the replay's networked registries. Outputs JSONL for Python analysis.
 */
public final class ReplayExtractor {
	private static final int FLASHBACK_MAGIC = 0xD780E884;
	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	private static final class PosState {
		double x, y, z;
		float yaw, pitch, headYaw;
		boolean onGround;
	}

	private static final class Session {
		final Path replayZip;
		final String slug;
		final Path outDir;
		final String replayName;
		final JsonObject metadata;

		RegistryAccess.Frozen baseRegistries;
		RegistryAccess registryAccess;
		StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> gameCodec;
		final StreamCodec<ByteBuf, Packet<? super ClientConfigurationPacketListener>> configCodec =
				ConfigurationProtocols.CLIENTBOUND.codec();

		final Map<ResourceKey<? extends Registry<?>>, RegistryDataLoader.NetworkedRegistryData> pendingRegistries =
				new HashMap<>();
		final Map<ResourceKey<? extends Registry<?>>, TagNetworkSerialization.NetworkPayload> pendingTags =
				new HashMap<>();
		boolean configDirty;

		final Map<String, Integer> actionCounts = new TreeMap<>();
		final Map<String, Integer> packetCounts = new TreeMap<>();
		final Map<String, Integer> decodeFailures = new TreeMap<>();
		final Map<Integer, String> entityTypes = new HashMap<>();
		final Map<Integer, PosState> latestPositions = new HashMap<>();

		UUID localUuid;
		int localEntityId = -1;
		boolean createSeen;
		double createX, createY, createZ;
		String username = "unknown";
		int gameMode = -1;

		int tick = -1;
		boolean inSnapshot = true;
		long rtcMs = 0L;
		int flagsByte = 0;
		int selectedSlot = 0;
		String mainHand = "minecraft:air";
		double motionX, motionY, motionZ;
		int breakStage = -1;
		String breakPos = null;
		boolean posSyncThisTick;
		int swingsThisTick;

		PosState lastTickPos;

		long totalTicksExpected = 0L;
		int ticksWritten = 0;
		long subTickRows = 0;
		long eventRows = 0;
		int localMoveUpdates = 0;

		BufferedWriter ticksWriter;
		BufferedWriter subtickWriter;
		BufferedWriter eventsWriter;

		Session(Path replayZip, Path outDir, String slug) throws IOException {
			this.replayZip = replayZip;
			this.slug = slug;
			this.outDir = outDir.resolve(slug);
			Files.createDirectories(this.outDir);
			this.metadata = loadMetadata(replayZip);
			this.replayName = this.metadata.has("name") ? this.metadata.get("name").getAsString() : slug;
			if (this.metadata.has("total_ticks")) {
				this.totalTicksExpected = this.metadata.get("total_ticks").getAsLong();
			}
		}

		void openWriters() throws IOException {
			this.ticksWriter = Files.newBufferedWriter(this.outDir.resolve("ticks.jsonl"), StandardCharsets.UTF_8);
			this.subtickWriter = Files.newBufferedWriter(this.outDir.resolve("subtick.jsonl"), StandardCharsets.UTF_8);
			this.eventsWriter = Files.newBufferedWriter(this.outDir.resolve("events.jsonl"), StandardCharsets.UTF_8);
		}

		void closeWriters() throws IOException {
			this.ticksWriter.close();
			this.subtickWriter.close();
			this.eventsWriter.close();
		}

		void writeMeta() throws IOException {
			JsonObject out = new JsonObject();
			out.add("flashbackMetadata", this.metadata);
			out.addProperty("slug", this.slug);
			out.addProperty("sourceFile", this.replayZip.toString());
			out.addProperty("replayName", this.replayName);
			out.addProperty("playerUuid", this.localUuid == null ? null : this.localUuid.toString());
			out.addProperty("username", this.username);
			out.addProperty("gameMode", this.gameMode);
			out.addProperty("localEntityId", this.localEntityId);
			out.addProperty("expectedTicks", this.totalTicksExpected);
			out.addProperty("ticksWritten", this.ticksWritten);
			out.addProperty("subTickRows", this.subTickRows);
			out.addProperty("eventRows", this.eventRows);
			out.addProperty("localMoveUpdates", this.localMoveUpdates);
			out.add("actionCounts", toJsonMap(this.actionCounts));
			out.add("packetCounts", toJsonMap(this.packetCounts));
			out.add("decodeFailures", toJsonMap(this.decodeFailures));
			out.addProperty("entityTypesSeen", this.entityTypes.size());
			Files.writeString(this.outDir.resolve("meta.json"), GSON.toJson(out) + "\n", StandardCharsets.UTF_8);
		}
	}

	public static void main(String[] args) throws Exception {
		net.minecraft.SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		Path outDir = null;
		double blockRadius = 24.0;
		List<Path> inputs = new ArrayList<>();
		for (int i = 0; i < args.length; i++) {
			switch (args[i]) {
				case "--out" -> outDir = Path.of(args[++i]);
				case "--block-radius" -> blockRadius = Double.parseDouble(args[++i]);
				default -> inputs.add(Path.of(args[i]));
			}
		}
		if (outDir == null || inputs.isEmpty()) {
			System.err.println("Usage: ReplayExtractor --out <dir> [--block-radius <n>] <replay.zip|dir>...");
			System.exit(2);
		}
		List<Path> zips = resolveZips(inputs);
		Files.createDirectories(outDir);

		JsonObject batchIndex = new JsonObject();
		for (Path zip : zips) {
			String slug = slugify(zip.getFileName().toString().replaceAll("\\.zip$", ""));
			Session session = new Session(zip, outDir, slug);
			try {
				runSession(session, blockRadius);
				JsonObject entry = new JsonObject();
				entry.addProperty("slug", slug);
				entry.addProperty("dir", session.outDir.toString());
				entry.addProperty("ticks", session.ticksWritten);
				entry.addProperty("localEntityId", session.localEntityId);
				batchIndex.add(slug, entry);
				System.err.println("[replay-tool] Extracted " + zip.getFileName() + " -> " + session.outDir
						+ " (" + session.ticksWritten + " ticks, local id " + session.localEntityId
						+ ", decode failures " + session.decodeFailures.size() + ")");
			} finally {
				session.closeWriters();
			}
		}
		Files.writeString(outDir.resolve("index.json"), GSON.toJson(batchIndex) + "\n", StandardCharsets.UTF_8);
		System.out.println(GSON.toJson(batchIndex));
		System.exit(0);
	}

	private static void runSession(Session s, double blockRadius) throws IOException {
		s.baseRegistries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
		s.registryAccess = s.baseRegistries;
		s.gameCodec = GameProtocols.CLIENTBOUND_TEMPLATE
				.bind(RegistryFriendlyByteBuf.decorator(s.registryAccess)).codec();
		s.openWriters();

		try (ZipFile zip = new ZipFile(s.replayZip.toFile(), StandardCharsets.UTF_8)) {
			List<ZipEntry> chunkEntries = new ArrayList<>();
			var entries = zip.entries();
			while (entries.hasMoreElements()) {
				ZipEntry entry = entries.nextElement();
				if (!entry.isDirectory() && entry.getName().matches("c\\d+\\.flashback")) {
					chunkEntries.add(entry);
				}
			}
			chunkEntries.sort(Comparator.comparing(ZipEntry::getName, ReplayExtractor::compareNatural));
			if (chunkEntries.isEmpty()) {
				throw new IOException("No c<N>.flashback entries in " + s.replayZip);
			}

			for (ZipEntry chunkEntry : chunkEntries) {
				byte[] data = readZipBytes(zip, chunkEntry);
				ByteBuf buf = Unpooled.wrappedBuffer(data);
				int magic = buf.readInt();
				if (magic != FLASHBACK_MAGIC) {
					throw new IOException("Invalid Flashback magic 0x" + Integer.toHexString(magic)
							+ " in " + chunkEntry.getName());
				}
				int actionCount = buf.readableBytes() > 0 ? readVarInt(buf) : 0;
				List<String> actionNames = new ArrayList<>(actionCount);
				for (int i = 0; i < actionCount; i++) {
					int len = readVarInt(buf);
					byte[] nameBytes = new byte[len];
					buf.readBytes(nameBytes);
					actionNames.add(new String(nameBytes, StandardCharsets.UTF_8));
				}
				int snapshotSize = buf.readInt();
				byte[] snapshotBytes = new byte[snapshotSize];
				buf.readBytes(snapshotBytes);

				s.inSnapshot = true;
				processActionStream(s, snapshotBytes, actionNames, blockRadius, true);
				s.inSnapshot = false;
				s.tick = 0;
				s.posSyncThisTick = false;
				s.swingsThisTick = 0;

				byte[] streamBytes = new byte[buf.readableBytes()];
				buf.readBytes(streamBytes);
				processActionStream(s, streamBytes, actionNames, blockRadius, false);
			}
		}

		s.writeMeta();
	}

	private static void processActionStream(Session s, byte[] bytes, List<String> actionNames,
			double blockRadius, boolean snapshot) throws IOException {
		ByteBuf buf = Unpooled.wrappedBuffer(bytes);
		while (buf.isReadable()) {
			int id = readVarInt(buf);
			int size = buf.readInt();
			if (size < 0 || size > buf.readableBytes()) {
				throw new IOException("Corrupt action size " + size + " for id " + id + " at tick " + s.tick);
			}
			byte[] payload = new byte[size];
			buf.readBytes(payload);
			String name = id >= 0 && id < actionNames.size() ? actionNames.get(id) : "unknown:" + id;
			String shortName = name.substring(name.indexOf('/') + 1).replace("_optional", "");
			s.actionCounts.merge(shortName, 1, Integer::sum);

			switch (shortName) {
				case "next_tick" -> {
					if (!snapshot) {
						flushConfig(s);
						flushTick(s);
						s.tick++;
					}
				}
				case "configuration_packet" -> handleConfigPacket(s, payload);
				case "move_entities" -> handleMoveEntities(s, payload);
				case "create_local_player" -> handleCreateLocalPlayer(s, payload);
				case "game_packet" -> {
					flushConfig(s);
					handleGamePacket(s, payload, blockRadius, false);
				}
				case "pov_changes" -> {
					flushConfig(s);
					RegistryFriendlyByteBuf pbuf = new RegistryFriendlyByteBuf(
							Unpooled.wrappedBuffer(payload), s.registryAccess);
					UUID uuid = pbuf.readUUID();
					int count = pbuf.readVarInt();
					for (int i = 0; i < count; i++) {
						int len = pbuf.readVarInt();
						byte[] inner = new byte[len];
						pbuf.readBytes(inner);
						handleGamePacket(s, inner, blockRadius, true);
					}
				}
				case "accurate_player_position_optional", "accurate_player_position" ->
						handleAccuratePosition(s, payload, snapshot);
				case "real_time_clock" -> {
					RegistryFriendlyByteBuf b = new RegistryFriendlyByteBuf(
							Unpooled.wrappedBuffer(payload), s.registryAccess);
					byte delta = b.readByte();
					if (delta == 0) {
						s.rtcMs = b.readLong();
					} else {
						s.rtcMs += delta;
					}
				}
				default -> {
					// level_chunk_cached and unknown optional actions do not affect movement.
				}
			}
		}
		if (!snapshot) {
			flushConfig(s);
		}
	}

	private static void handleConfigPacket(Session s, byte[] payload) {
		RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(payload), s.registryAccess);
		try {
			Packet<? super ClientConfigurationPacketListener> packet = s.configCodec.decode(buf);
			String simple = packet.getClass().getSimpleName();
			s.packetCounts.merge("cfg:" + simple, 1, Integer::sum);
			if (packet instanceof ClientboundRegistryDataPacket reg) {
				s.pendingRegistries.put(reg.registry(), new RegistryDataLoader.NetworkedRegistryData(
						reg.entries(), TagNetworkSerialization.NetworkPayload.EMPTY));
				s.configDirty = true;
			} else if (packet instanceof ClientboundUpdateTagsPacket tags) {
				s.pendingTags.putAll(tags.tags());
				s.configDirty = true;
			}
		} catch (RuntimeException e) {
			s.decodeFailures.merge("config:" + e.getClass().getSimpleName(), 1, Integer::sum);
		}
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static void collectBaseTags(RegistryAccess base, ResourceKey<? extends Registry<?>> key,
			TagNetworkSerialization.NetworkPayload payload, List<Registry.PendingTags<?>> out) {
		Registry raw = (Registry) base.lookup((ResourceKey) key).orElse(null);
		if (raw != null) {
			Registry.PendingTags tags = raw.prepareTagReload(payload.resolve(raw));
			out.add(tags);
		}
	}

	private static void flushConfig(Session s) {
		if (!s.configDirty) {
			return;
		}
		s.configDirty = false;
		try {
			List<Registry.PendingTags<?>> tagList = new ArrayList<>();
			for (var entry : s.pendingTags.entrySet()) {
				RegistryDataLoader.NetworkedRegistryData existing = s.pendingRegistries.get(entry.getKey());
				if (existing != null) {
					s.pendingRegistries.put(entry.getKey(), new RegistryDataLoader.NetworkedRegistryData(
							existing.elements(), entry.getValue()));
				} else {
					collectBaseTags(s.baseRegistries, entry.getKey(), entry.getValue(), tagList);
				}
			}
			for (Registry.PendingTags<?> tags : tagList) {
				tags.apply();
			}
			List<HolderLookup.RegistryLookup<?>> lookups = TagLoader.buildUpdatedLookups(s.baseRegistries, tagList);
			RegistryAccess.Frozen loaded = RegistryDataLoader.load(
					s.pendingRegistries,
					ResourceProvider.EMPTY,
					lookups,
					RegistryDataLoader.SYNCHRONIZED_REGISTRIES,
					Runnable::run).join();
			RegistryAccess base = s.baseRegistries;
			RegistryAccess combined = new RegistryAccess() {
				@Override
				public <E> Optional<Registry<E>> lookup(ResourceKey<? extends Registry<? extends E>> key) {
					Optional<Registry<E>> found = loaded.lookup(key);
					return found.isPresent() ? found : base.lookup(key);
				}

				@Override
				public java.util.stream.Stream<RegistryAccess.RegistryEntry<?>> registries() {
					return java.util.stream.Stream.concat(loaded.registries(), base.registries());
				}
			};
			s.registryAccess = combined;
			s.gameCodec = GameProtocols.CLIENTBOUND_TEMPLATE
					.bind(RegistryFriendlyByteBuf.decorator(s.registryAccess)).codec();
			s.pendingRegistries.clear();
			s.pendingTags.clear();
		} catch (RuntimeException e) {
			s.decodeFailures.merge("registryLoad:" + e.getClass().getSimpleName(), 1, Integer::sum);
			s.pendingRegistries.clear();
		}
	}

	private static void handleMoveEntities(Session s, byte[] payload) {
		RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(payload), s.registryAccess);
		int levelCount = buf.readVarInt();
		for (int level = 0; level < levelCount; level++) {
			int dimLen = buf.readVarInt();
			buf.skipBytes(dimLen);
			int count = buf.readVarInt();
			for (int i = 0; i < count; i++) {
				int entityId = buf.readVarInt();
				PosState p = s.latestPositions.computeIfAbsent(entityId, k -> new PosState());
				p.x = buf.readDouble();
				p.y = buf.readDouble();
				p.z = buf.readDouble();
				p.yaw = buf.readFloat();
				p.pitch = buf.readFloat();
				p.headYaw = buf.readFloat();
				p.onGround = buf.readBoolean();
				if (entityId == s.localEntityId) {
					s.localMoveUpdates++;
				}
			}
		}
		if (s.localEntityId < 0 && s.createSeen) {
			PosState best = null;
			int bestId = -1;
			double bestDist = Double.POSITIVE_INFINITY;
			for (var entry : s.latestPositions.entrySet()) {
				PosState p = entry.getValue();
				double d2 = (p.x - s.createX) * (p.x - s.createX)
						+ (p.y - s.createY) * (p.y - s.createY)
						+ (p.z - s.createZ) * (p.z - s.createZ);
				if (d2 < bestDist) {
					bestDist = d2;
					best = p;
					bestId = entry.getKey();
				}
			}
			if (best != null && bestDist < 25.0) {
				s.localEntityId = bestId;
				s.localMoveUpdates++;
			}
		}
	}

	private static void handleCreateLocalPlayer(Session s, byte[] payload) {
		RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(payload), s.registryAccess);
		s.localUuid = buf.readUUID();
		s.createX = buf.readDouble();
		s.createY = buf.readDouble();
		s.createZ = buf.readDouble();
		float pitch = buf.readFloat();
		float yaw = buf.readFloat();
		float headYaw = buf.readFloat();
		buf.readDouble();
		buf.readDouble();
		buf.readDouble();
		PosState p = new PosState();
		p.x = s.createX;
		p.y = s.createY;
		p.z = s.createZ;
		p.yaw = yaw;
		p.pitch = pitch;
		p.headYaw = headYaw;
		try {
			GameProfile profile = ByteBufCodecs.GAME_PROFILE.decode(buf);
			s.username = profile.name();
		} catch (RuntimeException e) {
			s.decodeFailures.merge("gameProfile", 1, Integer::sum);
		}
		try {
			s.gameMode = buf.readVarInt();
		} catch (RuntimeException ignored) {
			// Leave gameMode unset if the remaining bytes do not hold it.
		}
		s.createSeen = true;
	}

	private static void handleAccuratePosition(Session s, byte[] payload, boolean snapshot) throws IOException {
		RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(payload), s.registryAccess);
		int entityId = buf.readVarInt();
		int count = buf.readVarInt();
		for (int i = 0; i < count; i++) {
			double x = buf.readDouble();
			double y = buf.readDouble();
			double z = buf.readDouble();
			float yaw = buf.readFloat();
			float pitch = buf.readFloat();
			if (!snapshot && entityId == s.localEntityId) {
				JsonObject row = new JsonObject();
				// In Flashback's stream, accurate sample T ends at the position recorded in
				// ticks.jsonl row T-1 (the recorder writes move_entities one tick ahead of
				// the interpolated samples). Shift down so sub-tick rows align with ticks.
				row.addProperty("tick", Math.max(0, s.tick - 1));
				row.addProperty("idx", i);
				row.addProperty("count", count);
				row.addProperty("x", x);
				row.addProperty("y", y);
				row.addProperty("z", z);
				row.addProperty("yaw", yaw);
				row.addProperty("pitch", pitch);
				s.subtickWriter.write(GSON.toJson(row));
				s.subtickWriter.newLine();
				s.subTickRows++;
			}
		}
	}

	private static void handleGamePacket(Session s, byte[] payload, double blockRadius, boolean fromPov) {
		RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(payload), s.registryAccess);
		Packet<? super ClientGamePacketListener> packet;
		try {
			packet = s.gameCodec.decode(buf);
		} catch (RuntimeException e) {
			RegistryFriendlyByteBuf idBuf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(payload), s.registryAccess);
			String key = fromPov ? "pov:" : "raw:";
			try {
				key += idBuf.readVarInt();
			} catch (RuntimeException ignored) {
				key += "unreadable";
			}
			s.decodeFailures.merge(key + ":" + e.getClass().getSimpleName(), 1, Integer::sum);
			return;
		}

		String simple = packet.getClass().getSimpleName();
		s.packetCounts.merge(simple, 1, Integer::sum);

		if (packet instanceof ClientboundLoginPacket login) {
			// Login packet carries the assigned player id; field access avoids assuming record names.
			try {
				var method = login.getClass().getMethod("playerId");
				Object value = method.invoke(login);
				if (value instanceof Number n && s.localEntityId < 0) {
					s.localEntityId = n.intValue();
				}
			} catch (Exception ignored) {
				// create/move matching sets the id when reflection name differs.
			}
			return;
		}
		if (packet instanceof ClientboundAddEntityPacket add) {
			String typeKey = BuiltInRegistries.ENTITY_TYPE.getKey(add.getType()).toString();
			s.entityTypes.put(add.getId(), typeKey);
			return;
		}
		if (packet instanceof ClientboundUpdateTagsPacket tags) {
			s.pendingTags.putAll(tags.tags());
			s.configDirty = true;
			return;
		}
		if (packet instanceof ClientboundSetEntityDataPacket data) {
			if (data.id() == s.localEntityId) {
				for (SynchedEntityData.DataValue<?> item : data.packedItems()) {
					if (item.id() == 0 && item.serializer() == EntityDataSerializers.BYTE
							&& item.value() instanceof Byte b) {
						int oldFlags = s.flagsByte;
						s.flagsByte = b;
						if (oldFlags != s.flagsByte && !s.inSnapshot) {
							writeFlagEvent(s, oldFlags, s.flagsByte);
						}
					}
				}
			}
			return;
		}
		if (packet instanceof ClientboundSetEntityMotionPacket motion) {
			if (motion.id() == s.localEntityId) {
				Vec3 m = motion.movement();
				s.motionX = m.x;
				s.motionY = m.y;
				s.motionZ = m.z;
				if (!s.inSnapshot) {
					JsonObject ev = baseEvent(s, "motion");
					ev.addProperty("dx", m.x);
					ev.addProperty("dy", m.y);
					ev.addProperty("dz", m.z);
					writeEvent(s, ev);
				}
			}
			return;
		}
		if (packet instanceof ClientboundBlockDestructionPacket destruction) {
			if (destruction.getId() == s.localEntityId) {
				s.breakStage = destruction.getProgress();
				s.breakPos = destruction.getProgress() >= 0
						? posString(destruction.getPos().getX(), destruction.getPos().getY(), destruction.getPos().getZ())
						: null;
			}
			JsonObject ev = baseEvent(s, "block_destruction");
			ev.addProperty("entityId", destruction.getId());
			ev.addProperty("x", destruction.getPos().getX());
			ev.addProperty("y", destruction.getPos().getY());
			ev.addProperty("z", destruction.getPos().getZ());
			ev.addProperty("progress", destruction.getProgress());
			writeEvent(s, ev);
			return;
		}
		if (packet instanceof ClientboundSwingAnimationPacket swing) {
			JsonObject ev = baseEvent(s, "swing");
			ev.addProperty("entityId", swing.entityId());
			ev.addProperty("local", swing.entityId() == s.localEntityId);
			ev.addProperty("hand", swing.hand().name());
			ev.addProperty("animation", swing.animation().type().name());
			ev.addProperty("duration", swing.animation().duration());
			writeEvent(s, ev);
			if (swing.entityId() == s.localEntityId && !s.inSnapshot) {
				s.swingsThisTick++;
			}
			return;
		}
		if (packet instanceof ClientboundSetHeldSlotPacket held) {
			if (s.selectedSlot != held.slot() || s.inSnapshot) {
				s.selectedSlot = held.slot();
				JsonObject ev = baseEvent(s, "held_slot");
				ev.addProperty("slot", held.slot());
				writeEvent(s, ev);
			}
			return;
		}
		if (packet instanceof ClientboundSetEquipmentPacket equip) {
			if (equip.getEntity() == s.localEntityId) {
				for (Pair<EquipmentSlot, ItemStack> pair : equip.getSlots()) {
					if (pair.getFirst() == EquipmentSlot.MAINHAND) {
						ItemStack stack = pair.getSecond();
						String itemKey = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
						if (!itemKey.equals(s.mainHand) || s.inSnapshot) {
							s.mainHand = stack.getCount() > 0 ? itemKey : "minecraft:air";
							JsonObject ev = baseEvent(s, "main_hand");
							ev.addProperty("item", s.mainHand);
							ev.addProperty("count", stack.getCount());
							writeEvent(s, ev);
						}
					}
				}
			}
			return;
		}
		if (packet instanceof ClientboundBlockUpdatePacket update) {
			BlockPosLike pos = new BlockPosLike(update.getPos().getX(), update.getPos().getY(), update.getPos().getZ());
			if (nearLocal(s, pos.x, pos.z, blockRadius)) {
				writeBlockUpdate(s, pos.x, pos.y, pos.z, update.getBlockState());
			}
			return;
		}
		if (packet instanceof ClientboundSectionBlocksUpdatePacket section) {
			section.runUpdates((pos, state) -> {
				if (nearLocal(s, pos.getX(), pos.getZ(), blockRadius)) {
					writeBlockUpdate(s, pos.getX(), pos.getY(), pos.getZ(), state);
				}
			});
			return;
		}
		if (packet instanceof ClientboundEntityPositionSyncPacket sync) {
			if (sync.id() == s.localEntityId) {
				Vec3 end = sync.position().endPosition();
				s.posSyncThisTick = true;
				JsonObject ev = baseEvent(s, "entity_position_sync");
				ev.addProperty("x", end.x);
				ev.addProperty("y", end.y);
				ev.addProperty("z", end.z);
				ev.addProperty("yaw", sync.yRot());
				ev.addProperty("pitch", sync.xRot());
				writeEvent(s, ev);
			}
			return;
		}
		if (packet instanceof ClientboundPlayerPositionPacket playerPos) {
			s.posSyncThisTick = true;
			var change = playerPos.change();
			Vec3 p = change.position();
			JsonObject ev = baseEvent(s, "player_position");
			ev.addProperty("x", p.x);
			ev.addProperty("y", p.y);
			ev.addProperty("z", p.z);
			ev.addProperty("yaw", change.yRot());
			ev.addProperty("pitch", change.xRot());
			ev.addProperty("relatives", playerPos.relatives().size());
			writeEvent(s, ev);
			return;
		}
		if (packet instanceof ClientboundTeleportEntityPacket teleport) {
			if (teleport.id() == s.localEntityId) {
				s.posSyncThisTick = true;
				JsonObject ev = baseEvent(s, "entity_teleport");
				ev.addProperty("raw", teleport.toString());
				writeEvent(s, ev);
			}
		}
	}

	private static void writeBlockUpdate(Session s, int x, int y, int z, BlockState state) {
		if (s.inSnapshot) {
			return;
		}
		JsonObject ev = baseEvent(s, "block_update");
		ev.addProperty("x", x);
		ev.addProperty("y", y);
		ev.addProperty("z", z);
		ev.addProperty("block", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
		ev.addProperty("air", state.isAir());
		writeEvent(s, ev);
	}

	private static void writeFlagEvent(Session s, int oldFlags, int newFlags) {
		JsonObject ev = baseEvent(s, "flags");
		ev.addProperty("old", oldFlags);
		ev.addProperty("value", newFlags);
		ev.addProperty("sprinting", (newFlags & 0x08) != 0);
		ev.addProperty("sneaking", (newFlags & 0x02) != 0);
		writeEvent(s, ev);
	}

	private static void flushTick(Session s) throws IOException {
		PosState cur = s.localEntityId >= 0 ? s.latestPositions.get(s.localEntityId) : null;
		JsonObject row = new JsonObject();
		row.addProperty("tick", s.tick);
		row.addProperty("rtcMs", s.rtcMs);
		row.addProperty("flags", s.flagsByte);
		row.addProperty("sprinting", (s.flagsByte & 0x08) != 0);
		row.addProperty("sneaking", (s.flagsByte & 0x02) != 0);
		row.addProperty("swimming", (s.flagsByte & 0x10) != 0);
		row.addProperty("slot", s.selectedSlot);
		row.addProperty("mainHand", s.mainHand);
		row.addProperty("motionX", s.motionX);
		row.addProperty("motionY", s.motionY);
		row.addProperty("motionZ", s.motionZ);
		row.addProperty("breakStage", s.breakStage);
		row.addProperty("breakPos", s.breakPos);
		row.addProperty("posSync", s.posSyncThisTick);
		row.addProperty("swings", s.swingsThisTick);

		if (cur != null) {
			row.addProperty("hasPos", true);
			row.addProperty("x", cur.x);
			row.addProperty("y", cur.y);
			row.addProperty("z", cur.z);
			row.addProperty("yaw", cur.yaw);
			row.addProperty("pitch", cur.pitch);
			row.addProperty("headYaw", cur.headYaw);
			row.addProperty("onGround", cur.onGround);
			if (s.lastTickPos != null) {
				row.addProperty("dx", cur.x - s.lastTickPos.x);
				row.addProperty("dy", cur.y - s.lastTickPos.y);
				row.addProperty("dz", cur.z - s.lastTickPos.z);
				row.addProperty("dyaw", wrapDegrees(cur.yaw - s.lastTickPos.yaw));
				row.addProperty("dpitch", cur.pitch - s.lastTickPos.pitch);
			} else {
				row.addProperty("dx", 0.0);
				row.addProperty("dy", 0.0);
				row.addProperty("dz", 0.0);
				row.addProperty("dyaw", 0.0);
				row.addProperty("dpitch", 0.0);
			}
			s.lastTickPos = copyPos(cur);
		} else {
			row.addProperty("hasPos", false);
		}

		s.ticksWriter.write(GSON.toJson(row));
		s.ticksWriter.newLine();
		s.ticksWritten++;
		s.posSyncThisTick = false;
		s.swingsThisTick = 0;
	}

	private static JsonObject baseEvent(Session s, String type) {
		JsonObject ev = new JsonObject();
		ev.addProperty("tick", s.inSnapshot ? -1 : s.tick);
		ev.addProperty("type", type);
		if (s.inSnapshot) {
			ev.addProperty("snapshot", true);
		}
		return ev;
	}

	private static void writeEvent(Session s, JsonObject ev) {
		try {
			s.eventsWriter.write(GSON.toJson(ev));
			s.eventsWriter.newLine();
			s.eventRows++;
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	private static boolean nearLocal(Session s, int x, int z, double radius) {
		if (radius <= 0 || s.localEntityId < 0) {
			return true;
		}
		PosState local = s.latestPositions.get(s.localEntityId);
		if (local == null) {
			return true;
		}
		double dx = x - local.x;
		double dz = z - local.z;
		return dx * dx + dz * dz <= radius * radius;
	}

	private static PosState copyPos(PosState src) {
		PosState c = new PosState();
		c.x = src.x;
		c.y = src.y;
		c.z = src.z;
		c.yaw = src.yaw;
		c.pitch = src.pitch;
		c.headYaw = src.headYaw;
		c.onGround = src.onGround;
		return c;
	}

	private static double wrapDegrees(double degrees) {
		double w = (degrees + 180.0) % 360.0;
		if (w < 0) w += 360.0;
		return w - 180.0;
	}

	private static String posString(int x, int y, int z) {
		return x + " " + y + " " + z;
	}

	private static JsonObject toJsonMap(Map<String, Integer> map) {
		JsonObject obj = new JsonObject();
		for (var e : map.entrySet()) {
			obj.addProperty(e.getKey(), e.getValue());
		}
		return obj;
	}

	private static int readVarInt(ByteBuf buf) {
		int value = 0;
		int size = 0;
		byte b;
		do {
			b = buf.readByte();
			value |= (b & 0x7F) << (size++ * 7);
			if (size > 5) {
				throw new IllegalArgumentException("VarInt too big");
			}
		} while ((b & 0x80) == 0x80);
		return value;
	}

	private static JsonObject loadMetadata(Path zipPath) throws IOException {
		try (ZipFile zip = new ZipFile(zipPath.toFile(), StandardCharsets.UTF_8)) {
			ZipEntry entry = zip.getEntry("metadata.json");
			if (entry == null) {
				return new JsonObject();
			}
			byte[] bytes = readZipBytes(zip, entry);
			return GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), JsonObject.class);
		}
	}

	private static byte[] readZipBytes(ZipFile zip, ZipEntry entry) throws IOException {
		try (InputStream in = zip.getInputStream(entry)) {
			return in.readAllBytes();
		}
	}

	private static List<Path> resolveZips(List<Path> inputs) {
		List<Path> zips = new ArrayList<>();
		for (Path input : inputs) {
			if (Files.isDirectory(input)) {
				try (var stream = Files.list(input)) {
					stream.filter(p -> p.getFileName().toString().endsWith(".zip"))
							.sorted()
							.forEach(zips::add);
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			} else {
				zips.add(input);
			}
		}
		return zips;
	}

	private static String slugify(String name) {
		return name.replaceAll("[^A-Za-z0-9._-]+", "_");
	}

	private static int compareNatural(String a, String b) {
		int ia = 0, ib = 0;
		while (ia < a.length() && ib < b.length()) {
			char ca = a.charAt(ia);
			char cb = b.charAt(ib);
			if (Character.isDigit(ca) && Character.isDigit(cb)) {
				int ea = ia, eb = ib;
				while (ea < a.length() && Character.isDigit(a.charAt(ea))) ea++;
				while (eb < b.length() && Character.isDigit(b.charAt(eb))) eb++;
				long na = Long.parseLong(a.substring(ia, ea));
				long nb = Long.parseLong(b.substring(ib, eb));
				if (na != nb) return Long.compare(na, nb);
				ia = ea;
				ib = eb;
			} else {
				if (ca != cb) return Character.compare(ca, cb);
				ia++;
				ib++;
			}
		}
		return Integer.compare(a.length() - ia, b.length() - ib);
	}

	private record BlockPosLike(int x, int y, int z) {
	}
}
