package com.moulberry.axiom.packet.impl;

import com.moulberry.axiom.AxiomPaper;
import com.moulberry.axiom.NetworkHelper;
import com.moulberry.axiom.VersionHelper;
import com.moulberry.axiom.integration.Integration;
import com.moulberry.axiom.packet.PacketHandler;
import com.moulberry.axiom.restrictions.AxiomPermission;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.TagValueOutput;
import org.bukkit.Location;
import org.bukkit.craftbukkit.entity.CraftPlayer;

import java.util.concurrent.CompletableFuture;
import java.util.ArrayList;
import java.util.*;

public class RequestEntityDataPacketListener implements PacketHandler {

    public static final Identifier RESPONSE_ID = VersionHelper.createIdentifier("axiom:response_entity_data");

    private final AxiomPaper plugin;
    public RequestEntityDataPacketListener(AxiomPaper plugin) {
        this.plugin = plugin;
    }

    @Override
    public void onReceive(org.bukkit.entity.Player bukkitPlayer, FriendlyByteBuf friendlyByteBuf) {
        ServerPlayer player = ((CraftPlayer)bukkitPlayer).getHandle();
        long id = friendlyByteBuf.readLong();

        if (!this.plugin.canUseAxiom(bukkitPlayer, AxiomPermission.ENTITY_REQUESTDATA) || this.plugin.isMismatchedDataVersion(bukkitPlayer.getUniqueId())) {
            // We always send an 'empty' response in order to make the client happy
            sendResponse(player, id, true, Map.of());
            return;
        }

        if (!this.plugin.canModifyWorld(bukkitPlayer, bukkitPlayer.getWorld())) {
            sendResponse(player, id, true, Map.of());
            return;
        }

        List<UUID> request = NetworkHelper.readList(friendlyByteBuf, buf -> buf.readUUID(), this.plugin.getPacketCollectionReadLimit());
        ServerLevel serverLevel = player.level();

        // Kept well under Velocity's observed plugin-message size limit (~229KB for a
        // ClientboundCustomPayloadPacket on this protocol) - 1MB was too large and caused
        // Velocity to throw CorruptedFrameException and disconnect the player.
        final int maxPacketSize = 128 * 1024;

        Set<UUID> visitedEntities = new HashSet<>();

        // Folia: una entidad solo se puede leer desde el hilo de su region, asi que cada una se
        // serializa en su propio EntityScheduler y la respuesta se arma cuando todas terminan.
        List<UUID> orderedUuids = new ArrayList<>();
        List<CompletableFuture<CompoundTag>> futures = new ArrayList<>();

        for (UUID uuid : request) {
            if (!visitedEntities.add(uuid)) {
                continue;
            }

            Entity entity = serverLevel.getEntity(uuid);
            if (entity == null || entity instanceof Player) {
                continue;
            }

            if (!this.plugin.canEntityBeManipulated(entity.getType())) {
                continue;
            }

            if (!Integration.canPlaceBlock(bukkitPlayer, new Location(bukkitPlayer.getWorld(),
                    entity.getBlockX(), entity.getBlockY(), entity.getBlockZ()))) {
                continue;
            }

            CompletableFuture<CompoundTag> future = new CompletableFuture<>();
            boolean scheduled = entity.getBukkitEntity().getScheduler().run(this.plugin, task -> {
                try {
                    var valueOutput = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
                    future.complete(entity.save(valueOutput) ? valueOutput.buildResult() : null);
                } catch (Throwable t) {
                    future.complete(null);
                }
            }, () -> future.complete(null)) != null;
            if (!scheduled) {
                continue;
            }

            orderedUuids.add(uuid);
            futures.add(future);
        }

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).whenComplete((ignored, error) -> {
            Map<UUID, CompoundTag> entityData = new HashMap<>();
            int remainingBytes = maxPacketSize;

            for (int i = 0; i < orderedUuids.size(); i++) {
                UUID uuid = orderedUuids.get(i);
                CompoundTag entityTag = futures.get(i).getNow(null);
                if (entityTag == null) {
                    continue;
                }

                int size = entityTag.sizeInBytes();
                if (size >= maxPacketSize) {
                    sendResponse(player, id, false, Map.of(uuid, entityTag));
                    continue;
                }

                // Send partial packet if we've run out of available bytes
                if (remainingBytes - size < 0) {
                    sendResponse(player, id, false, entityData);
                    entityData = new HashMap<>();
                    remainingBytes = maxPacketSize;
                }

                entityData.put(uuid, entityTag);
                remainingBytes -= size;
            }

            sendResponse(player, id, true, entityData);
        });
    }

    private static void sendResponse(ServerPlayer player, long id, boolean finished, Map<UUID, CompoundTag> map) {
        FriendlyByteBuf friendlyByteBuf = new FriendlyByteBuf(Unpooled.buffer());
        friendlyByteBuf.writeLong(id);
        friendlyByteBuf.writeBoolean(finished);
        NetworkHelper.writeMap(friendlyByteBuf, map, (buf, uuid) -> buf.writeUUID(uuid), (buf, nbt) -> buf.writeNbt(nbt));

        byte[] bytes = ByteBufUtil.getBytes(friendlyByteBuf);
        VersionHelper.sendCustomPayload(player, RESPONSE_ID, bytes);
    }

}
