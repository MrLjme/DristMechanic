package com.dristmechanic.dristmechanic.handler;

import com.dristmechanic.dristmechanic.Config;
import com.dristmechanic.dristmechanic.Dristmechanic;
import com.dristmechanic.dristmechanic.init.ModAttachments;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.level.BlockEvent;

import java.util.List;

@EventBusSubscriber(modid = Dristmechanic.MODID)
public class CropScanningHandler {

    private static volatile Object2IntMap<BlockState> cachedValues;

    public static int getCropValue(BlockState state) {
        Object2IntMap<BlockState> cache = cachedValues;
        if (cache == null) {
            if (!Config.SPEC.isLoaded()) return 0;
            rebuildCache(Config.CROP_VALUES.get());
            cache = cachedValues;
        }
        return cache.getInt(state);
    }

    public static synchronized void rebuildCache(List<? extends String> list) {
        Object2IntMap<BlockState> cache = new Object2IntOpenHashMap<>();
        cache.defaultReturnValue(0);
        if (list != null) {
            for (String entry : list) {
                String[] parts = entry.split("=");
                if (parts.length != 2) continue;
                ResourceLocation id = ResourceLocation.tryParse(parts[0].trim());
                if (id == null) continue;
                try {
                    int value = Integer.parseInt(parts[1].trim());
                    var block = BuiltInRegistries.BLOCK.get(id);
                    if (block != Blocks.AIR) {
                        for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                            cache.put(state, value);
                        }
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        cachedValues = cache;
    }

    @SubscribeEvent
    public static void onBlockPlace(BlockEvent.EntityPlaceEvent event) {
        if (event.getLevel().isClientSide()) return;
        ServerLevel level = (ServerLevel) event.getLevel();
        if (getCropValue(event.getPlacedBlock()) <= 0) return;
        if (isChunkLocked(level, new ChunkPos(event.getPos()))) {
            event.setCanceled(true);
            return;
        }
        FarmManager.onCropPlanted(level, event.getPos());
    }

    @SubscribeEvent
    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        if (event.getLevel().isClientSide()) return;
        if (getCropValue(event.getState()) > 0) {
            FarmManager.onCropRemoved((ServerLevel) event.getLevel(), event.getPos());
        }
    }

    /** Вызывается из миксина Level.setBlock: ловит ломание ботами, поршни, жителей и т.п. */
    public static void onBlockChanged(Level level, BlockPos pos, BlockState oldState, BlockState newState) {
        if (level.isClientSide() || oldState == newState) return;
        int oldValue = getCropValue(oldState);
        int newValue = getCropValue(newState);
        if (oldValue > 0 && oldState.getBlock() == newState.getBlock()) return; // рост той же культуры
        ServerLevel serverLevel = (ServerLevel) level;
        if (newValue > 0) {
            if (!isChunkLocked(serverLevel, new ChunkPos(pos))) {
                FarmManager.onCropPlanted(serverLevel, pos);
            }
        } else if (oldValue > 0) {
            FarmManager.onCropRemoved(serverLevel, pos);
        }
    }

    public static boolean isChunkLocked(ServerLevel level, ChunkPos chunkPos) {
        LevelChunk chunk = level.getChunk(chunkPos.x, chunkPos.z);
        return chunk.getData(ModAttachments.LOCKED_UNTIL.get()) > level.getGameTime();
    }

    public static void lockChunk(ServerLevel level, ChunkPos chunkPos, long until) {
        LevelChunk chunk = level.getChunk(chunkPos.x, chunkPos.z);
        chunk.setData(ModAttachments.LOCKED_UNTIL.get(), until);
        chunk.setUnsaved(true);
    }

    public static void unlockChunk(ServerLevel level, ChunkPos chunkPos) {
        LevelChunk chunk = level.getChunk(chunkPos.x, chunkPos.z);
        chunk.setData(ModAttachments.LOCKED_UNTIL.get(), 0L);
        chunk.setUnsaved(true);
    }
}