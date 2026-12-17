package com.moulberry.axiom.packet.impl;

import com.moulberry.axiom.AxiomPaper;
import com.moulberry.axiom.buffer.PositionSet;
import com.moulberry.axiom.buffer.TriIntConsumer;
import com.moulberry.axiom.packet.PacketHandler;
import com.moulberry.axiom.restrictions.AxiomPermission;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public class TickBlocksPacketListener implements PacketHandler {

    private final AxiomPaper plugin;
    public TickBlocksPacketListener(AxiomPaper plugin) {
        this.plugin = plugin;
    }

    @Override
    public void onReceive(Player bukkitPlayer, FriendlyByteBuf friendlyByteBuf) {
        var player = ((CraftPlayer)bukkitPlayer).getHandle();

        var level = player.level();
        if (level == null) {
            return;
        }

        var server = level.getServer();

        if (!this.plugin.canUseAxiom(bukkitPlayer, AxiomPermission.BUILD_DANGEROUS_TICK)) {
            return;
        }

        var world = friendlyByteBuf.readResourceKey(Registries.DIMENSION);
        PositionSet positionSet;
        BlockPos aabbMin;
        BlockPos aabbMax;

        byte type = friendlyByteBuf.readByte();
        if (type == 0) {
            positionSet = PositionSet.read(friendlyByteBuf);
            aabbMin = null;
            aabbMax = null;
        } else if (type == 1) {
            positionSet = null;
            aabbMin = friendlyByteBuf.readBlockPos();
            aabbMax = friendlyByteBuf.readBlockPos();
        } else {
            throw new RuntimeException("Unknown type: " + type);
        }

        if (level.dimension() != world) {
            return;
        }

        int count;
        if (positionSet != null) {
            count = positionSet.count();
        } else {
            int sizeX = Math.abs(aabbMax.getX() - aabbMin.getX()) + 1;
            int sizeY = Math.abs(aabbMax.getY() - aabbMin.getY()) + 1;
            int sizeZ = Math.abs(aabbMax.getZ() - aabbMin.getZ()) + 1;
            count = sizeX * sizeY * sizeZ;
        }
        boolean showMessage = count > 1048576;

        if (showMessage) {
            Component msg = Component.literal(player.getScoreboardName() + " updated & ticked " + count + " blocks using Axiom. The server may lag...");
            server.getPlayerList().broadcastSystemMessage(msg, false);

            long estimatedTime = Math.max(1, count / 2097152);
            msg = Component.literal("Estimated Time (varies depending on server hardware): " + estimatedTime + "s");
            server.getPlayerList().broadcastSystemMessage(msg, false);

            if (estimatedTime > 30) {
                msg = Component.literal("Estimated time is >30s, expect to be kicked from the server");
                server.getPlayerList().broadcastSystemMessage(msg, false);
            }
        }

        long start = System.currentTimeMillis();
        var bukkitWorld = level.getWorld();
        List<Consumer<TriIntConsumer>> chunkWork = new ArrayList<>();
        LongList chunkKeys = new LongArrayList();

        if (positionSet != null) {
            Long2ObjectMap<LongArrayList> positionsByChunk = new Long2ObjectOpenHashMap<>();
            positionSet.forEach((x, y, z) -> positionsByChunk
                .computeIfAbsent(ChunkPos.pack(x >> 4, z >> 4), k -> new LongArrayList())
                .add(BlockPos.asLong(x, y, z)));
            for (Long2ObjectMap.Entry<LongArrayList> entry : positionsByChunk.long2ObjectEntrySet()) {
                LongArrayList positions = entry.getValue();
                chunkKeys.add(entry.getLongKey());
                chunkWork.add(consumer -> {
                    for (int i = 0; i < positions.size(); i++) {
                        long pos = positions.getLong(i);
                        consumer.accept(BlockPos.getX(pos), BlockPos.getY(pos), BlockPos.getZ(pos));
                    }
                });
            }
        } else {
            int minX = Math.min(aabbMin.getX(), aabbMax.getX());
            int minY = Math.max(Math.min(aabbMin.getY(), aabbMax.getY()), level.getMinY());
            int minZ = Math.min(aabbMin.getZ(), aabbMax.getZ());
            int maxX = Math.max(aabbMin.getX(), aabbMax.getX());
            int maxY = Math.min(Math.max(aabbMin.getY(), aabbMax.getY()), level.getMaxY());
            int maxZ = Math.max(aabbMin.getZ(), aabbMax.getZ());

            long chunkCount = (long) ((maxX >> 4) - (minX >> 4) + 1) * ((maxZ >> 4) - (minZ >> 4) + 1);
            if (chunkCount > 65536) {
                player.sendSystemMessage(Component.literal("Axiom: Area is too large to tick"));
                return;
            }

            for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
                for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                    int x0 = Math.max(minX, cx << 4), x1 = Math.min(maxX, (cx << 4) + 15);
                    int z0 = Math.max(minZ, cz << 4), z1 = Math.min(maxZ, (cz << 4) + 15);
                    chunkKeys.add(ChunkPos.pack(cx, cz));
                    chunkWork.add(consumer -> {
                        for (int x = x0; x <= x1; x++) {
                            for (int y = minY; y <= maxY; y++) {
                                for (int z = z0; z <= z1; z++) {
                                    consumer.accept(x, y, z);
                                }
                            }
                        }
                    });
                }
            }
        }

        AtomicInteger remaining = new AtomicInteger(chunkWork.size());
        for (int i = 0; i < chunkWork.size(); i++) {
            int cx = ChunkPos.getX(chunkKeys.getLong(i));
            int cz = ChunkPos.getZ(chunkKeys.getLong(i));
            Consumer<TriIntConsumer> work = chunkWork.get(i);

            Bukkit.getRegionScheduler().execute(this.plugin, bukkitWorld, cx, cz, () -> {
                try {
                    if (!bukkitWorld.isChunkLoaded(cx, cz)) {
                        return;
                    }

                    BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();
                    work.accept((x, y, z) -> tickBlock(level, blockPos.set(x, y, z)));
                } finally {
                    if (remaining.decrementAndGet() == 0 && showMessage) {
                        long seconds = (System.currentTimeMillis() - start + 500)/1000;
                        Component msg = Component.literal("Done updating & ticking blocks (took " + seconds + "s)");
                        server.getPlayerList().broadcastSystemMessage(msg, false);
                    }
                }
            });
        }
    }

    private static void tickBlock(ServerLevel level, BlockPos blockPos) {
        BlockState blockState = level.getBlockState(blockPos);
        if (blockState.isAir()) {
            return;
        }

        FluidState fluidState = blockState.getFluidState();
        if (!fluidState.isEmpty()) {
            fluidState.tick(level, blockPos, blockState);
        }

        if (blockState.getBlock() instanceof LiquidBlock) {
            blockState.tick(level, blockPos, level.getRandom());
        } else {
            BlockState blockStateNew = Block.updateFromNeighbourShapes(blockState, level, blockPos);
            if (blockStateNew != blockState) {
                level.setBlock(blockPos, blockStateNew, Block.UPDATE_CLIENTS | Block.UPDATE_SKIP_ALL_SIDEEFFECTS);
            }
        }
    }

}
