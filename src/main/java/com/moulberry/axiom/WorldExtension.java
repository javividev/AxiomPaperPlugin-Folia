package com.moulberry.axiom;

import com.moulberry.axiom.annotations.ServerAnnotations;
import com.moulberry.axiom.marker.MarkerData;
import com.moulberry.axiom.paperapi.entity.ImplAxiomHiddenEntities;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.longs.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class WorldExtension {

    private static final Map<ResourceKey<Level>, WorldExtension> extensions = new ConcurrentHashMap<>();

    public static WorldExtension get(ServerLevel serverLevel) {
        WorldExtension extension = extensions.computeIfAbsent(serverLevel.dimension(), k -> new WorldExtension());
        extension.level = serverLevel;
        return extension;
    }

    public static void onPlayerJoin(World world, Player player) {
        ServerLevel level = ((CraftWorld)world).getHandle();
        get(level).onPlayerJoin(player);

        if (AxiomPaper.PLUGIN.canUseAxiom(player)) {
            ServerAnnotations.sendAll(world, ((CraftPlayer)player).getHandle());
        }
    }

    public static void tick(MinecraftServer server, boolean sendMarkers, int maxChunkRelightsPerTick, int maxChunkSendsPerTick) {
        extensions.keySet().retainAll(server.levelKeys());

        for (ServerLevel level : server.getAllLevels()) {
            get(level).tick(sendMarkers, maxChunkRelightsPerTick, maxChunkSendsPerTick);
        }
    }

    private volatile ServerLevel level;

    // Folia: sendChunk/lightChunk se llaman desde varios hilos de region a la vez, asi que
    // estos sets solo se tocan dentro de synchronized (sobre si mismos).
    private final LongSet pendingChunksToSend = new LongOpenHashSet();
    private final LongSet pendingChunksToLight = new LongOpenHashSet();
    private final Map<UUID, MarkerData> previousMarkerData = new ConcurrentHashMap<>();
    // Ultimo snapshot de cada marcador, producido en el hilo de region que posee la entidad
    private final Map<UUID, MarkerData> markerSnapshots = new ConcurrentHashMap<>();
    private int markerScanCooldown = 0;

    private static final int MARKER_SCAN_INTERVAL_TICKS = 5;

    public void sendChunk(int cx, int cz) {
        synchronized (this.pendingChunksToSend) {
            this.pendingChunksToSend.add(ChunkPos.pack(cx, cz));
        }
    }

    public void lightChunk(int cx, int cz) {
        synchronized (this.pendingChunksToLight) {
            this.pendingChunksToLight.add(ChunkPos.pack(cx, cz));
        }
    }

    private static long[] drain(LongSet set, int max) {
        synchronized (set) {
            if (set.isEmpty()) {
                return null;
            }
            int count = max <= 0 ? set.size() : Math.min(max, set.size());
            long[] result = new long[count];
            LongIterator iterator = set.longIterator();
            for (int i = 0; i < count; i++) {
                result[i] = iterator.nextLong();
                iterator.remove();
            }
            return result;
        }
    }

    public void onPlayerJoin(Player player) {
        if (!this.previousMarkerData.isEmpty()) {
            List<MarkerData> markerData = new ArrayList<>(this.previousMarkerData.values());

            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
            NetworkHelper.writeCollection(buf, markerData, MarkerData::write);
            NetworkHelper.writeCollection(buf, Set.<UUID>of(), (buffer, uuid) -> buffer.writeUUID(uuid));

            byte[] bytes = ByteBufUtil.getBytes(buf);
            VersionHelper.sendCustomPayload(player, "axiom:marker_data", bytes);
        }

        try {
            ServerPlayer serverPlayer = ((CraftPlayer)player).getHandle();
            if (this.level.chunkPacketBlockController.shouldModify(serverPlayer, this.level.getChunkIfLoaded(serverPlayer.blockPosition()))) {
                Component text = Component.text("Axiom: Warning, anti-xray is enabled. This will cause issues when copying blocks. Please turn anti-xray off");
                player.sendMessage(text.color(NamedTextColor.RED));
            }
        } catch (Throwable ignored) {}
    }

    public void tick(boolean sendMarkers, int maxChunkRelightsPerTick, int maxChunkSendsPerTick) {
        if (sendMarkers) {
            this.tickMarkers();
        }
        this.tickChunkRelight(maxChunkRelightsPerTick, maxChunkSendsPerTick);
    }

    private List<ServerPlayer> getAxiomPlayers() {
        List<ServerPlayer> players = new ArrayList<>();
        for (ServerPlayer player : new ArrayList<>(this.level.players())) {
            if (AxiomPaper.PLUGIN.canUseAxiom(player.getBukkitEntity())) {
                players.add(player);
            }
        }
        return players;
    }

    /**
     * Folia: no se puede leer una entidad desde un hilo que no es el de su region. El hilo global solo
     * descubre los marcadores y le pide a cada uno (via su EntityScheduler) que se fotografie a si mismo;
     * el diff y el envio se hacen con las fotos de la pasada anterior. Ademas se limita la frecuencia del
     * escaneo y se omite por completo si no hay jugadores con Axiom en el mundo.
     */
    private void tickMarkers() {
        if (--this.markerScanCooldown > 0) {
            return;
        }
        this.markerScanCooldown = MARKER_SCAN_INTERVAL_TICKS;

        List<ServerPlayer> players = this.getAxiomPlayers();
        if (players.isEmpty()) {
            return;
        }

        // 1. Diff con las fotos recogidas desde la pasada anterior
        List<MarkerData> changedData = new ArrayList<>();
        for (Map.Entry<UUID, MarkerData> entry : this.markerSnapshots.entrySet()) {
            MarkerData currentData = entry.getValue();
            MarkerData previousData = this.previousMarkerData.get(entry.getKey());
            if (!Objects.equals(currentData, previousData)) {
                this.previousMarkerData.put(entry.getKey(), currentData);
                changedData.add(currentData);
            }
        }

        Set<UUID> missingUuids = new HashSet<>(this.previousMarkerData.keySet());
        missingUuids.removeAll(this.markerSnapshots.keySet());
        this.previousMarkerData.keySet().removeAll(missingUuids);

        if (!changedData.isEmpty() || !missingUuids.isEmpty()) {
            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
            NetworkHelper.writeCollection(buf, changedData, MarkerData::write);
            NetworkHelper.writeCollection(buf, missingUuids, (buffer, uuid) -> buffer.writeUUID(uuid));
            VersionHelper.sendCustomPayloadToAll(players, "axiom:marker_data", ByteBufUtil.getBytes(buf));
        }

        // 2. Descubrir marcadores y pedirles una foto nueva en su propio hilo
        List<Marker> markers = new ArrayList<>();
        try {
            for (Entity entity : this.level.getEntities().getAll()) {
                if (entity instanceof Marker marker) {
                    markers.add(marker);
                }
            }
        } catch (RuntimeException e) {
            // Iteracion concurrente con otras regiones: se reintenta en la siguiente pasada
            return;
        }

        Set<UUID> seen = new HashSet<>();
        for (Marker marker : markers) {
            org.bukkit.entity.Marker bukkitMarker = (org.bukkit.entity.Marker) marker.getBukkitEntity();
            if (ImplAxiomHiddenEntities.isMarkerHidden(bukkitMarker)) {
                continue;
            }

            UUID uuid = marker.getUUID();
            seen.add(uuid);
            bukkitMarker.getScheduler().run(AxiomPaper.PLUGIN,
                    task -> this.markerSnapshots.put(uuid, MarkerData.createFrom(marker)),
                    () -> this.markerSnapshots.remove(uuid));
        }
        this.markerSnapshots.keySet().retainAll(seen);
    }

    private void tickChunkRelight(int maxChunkRelightsPerTick, int maxChunkSendsPerTick) {
        World world = this.level.getWorld();

        // Cada chunk se procesa en el hilo de la region que lo posee
        long[] toSend = drain(this.pendingChunksToSend, maxChunkSendsPerTick);
        if (toSend != null) {
            for (long packed : toSend) {
                ChunkPos chunkPos = ChunkPos.unpack(packed);
                Bukkit.getRegionScheduler().execute(AxiomPaper.PLUGIN, world, chunkPos.x(), chunkPos.z(), () -> this.sendChunkNow(chunkPos));
            }
        }

        long[] toLight = drain(this.pendingChunksToLight, maxChunkRelightsPerTick);
        if (toLight != null) {
            for (long packed : toLight) {
                ChunkPos chunkPos = ChunkPos.unpack(packed);
                Bukkit.getRegionScheduler().execute(AxiomPaper.PLUGIN, world, chunkPos.x(), chunkPos.z(), () -> this.relightChunkNow(chunkPos));
            }
        }
    }

    private void sendChunkNow(ChunkPos chunkPos) {
        LevelChunk chunk = this.level.getChunkIfLoaded(chunkPos.x(), chunkPos.z());
        if (chunk == null) {
            return;
        }

        List<ServerPlayer> players = this.level.getChunkSource().chunkMap.getPlayers(chunkPos, false);
        if (players.isEmpty()) {
            return;
        }

        var packet = new ClientboundLevelChunkWithLightPacket(chunk, this.level.getLightEngine(), null, null, false);
        for (ServerPlayer player : players) {
            player.connection.send(packet);
        }
    }

    private void relightChunkNow(ChunkPos chunkPos) {
        try {
            this.level.getChunkSource().getLightEngine().starlight$serverRelightChunks(Set.of(chunkPos), pos -> {}, count -> {});
        } catch (Throwable t) {
            AxiomPaper.PLUGIN.getLogger().warning("Failed to relight chunk " + chunkPos + ": " + t);
        }
    }

}
