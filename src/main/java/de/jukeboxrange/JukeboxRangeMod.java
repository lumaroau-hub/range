package de.jukeboxrange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerBlockEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.JukeboxSong;
import net.minecraft.world.item.JukeboxSongPlayer;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Begrenzt, wie weit Jukebox-Musik zu hoeren ist, rein serverseitig.
 *
 * Vanilla schickt das "Lied starten"-Ereignis (1010) an alle Spieler im
 * 64-Block-Umkreis. Diese Mod prueft alle 5 Ticks pro spielender Jukebox,
 * welche Spieler in der konfigurierten Reichweite sind:
 *  - Spieler ausserhalb der Reichweite bekommen das "Lied stoppen"-Ereignis (1011).
 *  - Spieler, die in die Reichweite kommen, bekommen das Start-Ereignis nachgeschickt.
 */
public class JukeboxRangeMod implements ModInitializer {
	public static final Logger LOGGER = LoggerFactory.getLogger("jukebox-range");

	private static final int EVENT_PLAY_JUKEBOX_SONG = 1010;
	private static final int EVENT_STOP_JUKEBOX_SONG = 1011;
	private static final int CHECK_INTERVAL_TICKS = 5;
	private static final double VANILLA_RANGE = 64.0;
	/** Kleiner Puffer, damit die Musik nicht flackert, wenn jemand genau an der Grenze steht. */
	private static final double LEAVE_BUFFER = 0.5;

	private static double range = 3.0;

	private static final class State {
		boolean wasPlaying = false;
		int songId = -1;
		final Set<UUID> hearing = new HashSet<>();
	}

	private final Map<JukeboxBlockEntity, State> tracked = new HashMap<>();

	@Override
	public void onInitialize() {
		loadConfig();

		ServerBlockEntityEvents.BLOCK_ENTITY_LOAD.register((blockEntity, level) -> {
			if (blockEntity instanceof JukeboxBlockEntity jukebox) {
				tracked.putIfAbsent(jukebox, new State());
			}
		});
		ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD.register((blockEntity, level) -> {
			if (blockEntity instanceof JukeboxBlockEntity jukebox) {
				tracked.remove(jukebox);
			}
		});

		ServerTickEvents.END_LEVEL_TICK.register(this::tickLevel);

		LOGGER.info("Jukebox-Reichweite: {} Bloecke", range);
	}

	private void tickLevel(ServerLevel level) {
		if (level.getGameTime() % CHECK_INTERVAL_TICKS != 0) {
			return;
		}

		Iterator<Map.Entry<JukeboxBlockEntity, State>> it = tracked.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<JukeboxBlockEntity, State> entry = it.next();
			JukeboxBlockEntity jukebox = entry.getKey();
			State state = entry.getValue();

			if (jukebox.isRemoved()) {
				it.remove();
				continue;
			}
			if (jukebox.getLevel() != level) {
				continue;
			}

			boolean playing = jukebox.getSongPlayer().isPlaying();
			if (!playing) {
				state.wasPlaying = false;
				state.songId = -1;
				state.hearing.clear();
				continue;
			}

			handlePlaying(level, jukebox, state);
		}
	}

	private void handlePlaying(ServerLevel level, JukeboxBlockEntity jukebox, State state) {
		BlockPos pos = jukebox.getBlockPos();
		double cx = pos.getX() + 0.5;
		double cy = pos.getY() + 0.5;
		double cz = pos.getZ() + 0.5;

		boolean freshStart = !state.wasPlaying;
		if (freshStart) {
			state.songId = songId(level, jukebox);
			state.hearing.clear();
		}
		if (state.songId < 0) {
			state.wasPlaying = true;
			return;
		}

		double enterSq = range * range;
		double leaveSq = (range + LEAVE_BUFFER) * (range + LEAVE_BUFFER);
		double vanillaSq = (VANILLA_RANGE + 8.0) * (VANILLA_RANGE + 8.0);

		Set<UUID> online = new HashSet<>();
		for (ServerPlayer player : level.players()) {
			UUID id = player.getUUID();
			online.add(id);
			double distSq = player.distanceToSqr(cx, cy, cz);
			boolean hearing = state.hearing.contains(id);

			if (freshStart) {
				// Vanilla hat das Lied gerade an alle im 64-Block-Umkreis geschickt.
				if (distSq <= enterSq) {
					state.hearing.add(id);
				} else if (distSq <= vanillaSq) {
					sendStop(player, pos);
				}
			} else if (!hearing && distSq <= enterSq) {
				sendPlay(player, pos, state.songId);
				state.hearing.add(id);
			} else if (hearing && distSq > leaveSq) {
				sendStop(player, pos);
				state.hearing.remove(id);
			}
		}

		state.hearing.retainAll(online);
		state.wasPlaying = true;
	}

	private static int songId(ServerLevel level, JukeboxBlockEntity jukebox) {
		JukeboxSongPlayer songPlayer = jukebox.getSongPlayer();
		JukeboxSong song = unwrap(songPlayer.getSong());
		if (song == null) {
			return -1;
		}
		return level.registryAccess().lookupOrThrow(Registries.JUKEBOX_SONG).getId(song);
	}

	/** Nimmt Optional/Holder-Huellen weg, egal wie getSong() in dieser Version genau zurueckgibt. */
	private static JukeboxSong unwrap(Object value) {
		Object current = value;
		if (current instanceof Optional<?> optional) {
			current = optional.orElse(null);
		}
		if (current instanceof Holder<?> holder) {
			current = holder.value();
		}
		return current instanceof JukeboxSong song ? song : null;
	}

	private static void sendPlay(ServerPlayer player, BlockPos pos, int songId) {
		player.connection.send(new ClientboundLevelEventPacket(EVENT_PLAY_JUKEBOX_SONG, pos, songId, false));
	}

	private static void sendStop(ServerPlayer player, BlockPos pos) {
		player.connection.send(new ClientboundLevelEventPacket(EVENT_STOP_JUKEBOX_SONG, pos, 0, false));
	}

	private static void loadConfig() {
		Path file = FabricLoader.getInstance().getConfigDir().resolve("jukebox-range.properties");
		Properties props = new Properties();
		if (Files.exists(file)) {
			try (InputStream in = Files.newInputStream(file)) {
				props.load(in);
			} catch (IOException e) {
				LOGGER.warn("Konfiguration konnte nicht gelesen werden, nutze {} Bloecke", range, e);
			}
			try {
				range = Double.parseDouble(props.getProperty("range", String.valueOf(range)).trim());
			} catch (NumberFormatException e) {
				LOGGER.warn("Ungueltiger Wert fuer 'range', nutze {} Bloecke", range);
			}
		} else {
			props.setProperty("range", String.valueOf(range));
			try (OutputStream out = Files.newOutputStream(file)) {
				props.store(out, "Maximale Hoerweite von Jukebox-Musik in Bloecken (Vanilla: 64)");
			} catch (IOException e) {
				LOGGER.warn("Konfiguration konnte nicht angelegt werden", e);
			}
		}
		if (range < 1.0) {
			range = 1.0;
		}
	}
}
