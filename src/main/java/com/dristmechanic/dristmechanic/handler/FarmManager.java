package com.dristmechanic.dristmechanic.handler;

import com.dristmechanic.dristmechanic.Config;
import com.dristmechanic.dristmechanic.Dristmechanic;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@EventBusSubscriber(modid = Dristmechanic.MODID)
public class FarmManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(Dristmechanic.MODID);
    private static MinecraftServer serverInstance;

    @SubscribeEvent public static void onServerStarted(ServerStartedEvent e) { serverInstance = e.getServer(); }
    @SubscribeEvent public static void onServerStopping(ServerStoppingEvent e) { serverInstance = null; }

    public static FarmSavedData getData(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(
                new SavedData.Factory<>(FarmSavedData::new, FarmSavedData::load),
                Dristmechanic.MODID + "_farms");
    }

    public static Collection<FarmData> getAllFarms(ServerLevel level) {
        return getData(level).getAllFarms();
    }

    public static void onCropPlanted(ServerLevel level, BlockPos pos) {
        if (CropScanningHandler.isChunkLocked(level, new ChunkPos(pos))) return;
        FarmSavedData data = getData(level);
        FarmData farm = data.findOrCreateFarm(new ChunkPos(pos));
        if (farm != null && !farm.isSpentCrop(pos) && !farm.containsRawCrop(pos)) {
            farm.addRawCrop(pos, level.getGameTime());
            farm.resetStabilityTimer();
            data.setDirty();
        }
    }

    public static void onCropRemoved(ServerLevel level, BlockPos pos) {
        FarmSavedData data = getData(level);
        FarmData farm = data.getFarmByCrop(pos);
        if (farm == null) return;
        if (farm.containsRawCrop(pos)) {
            farm.removeRawCrop(pos);
            data.setDirty();
            RaidManager.syncFarmData(level, farm, farm.getGuiValue(level));
        } else if (farm.isSpentCrop(pos)) {
            farm.removeSpentCrop(pos);
            data.setDirty();
        }
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        if (serverInstance == null) return;
        for (ServerLevel level : serverInstance.getAllLevels()) {
            getData(level).tick(level);
        }
    }

    public static class FarmSavedData extends SavedData {
        private final Map<ChunkPos, FarmData> farms = new ConcurrentHashMap<>();
        private final Map<ChunkPos, ChunkPos> chunkToFarmOwner = new ConcurrentHashMap<>();

        public static FarmSavedData load(CompoundTag tag, HolderLookup.Provider provider) {
            FarmSavedData data = new FarmSavedData();
            ListTag list = tag.getList("farms", Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size(); i++) {
                FarmData farm = FarmData.deserialize(list.getCompound(i));
                data.farms.put(farm.getMainChunk(), farm);
                for (ChunkPos c : farm.getChunks()) data.chunkToFarmOwner.put(c, farm.getMainChunk());
            }
            LOGGER.info("[FARM] Loaded {} farms", data.farms.size());
            return data;
        }

        @Override
        public @NotNull CompoundTag save(@NotNull CompoundTag tag, @NotNull HolderLookup.Provider provider) {
            ListTag list = new ListTag();
            for (FarmData farm : farms.values()) list.add(farm.serialize());
            tag.put("farms", list);
            return tag;
        }

        public FarmData findOrCreateFarm(ChunkPos startChunk) {
            ChunkPos existing = chunkToFarmOwner.get(startChunk);
            if (existing != null) return farms.get(existing);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    ChunkPos owner = chunkToFarmOwner.get(new ChunkPos(startChunk.x + dx, startChunk.z + dz));
                    if (owner != null) {
                        FarmData farm = farms.get(owner);
                        farm.addChunk(startChunk);
                        chunkToFarmOwner.put(startChunk, owner);
                        setDirty();
                        return farm;
                    }
                }
            }
            FarmData farm = new FarmData(startChunk);
            farm.addChunk(startChunk);
            farms.put(startChunk, farm);
            chunkToFarmOwner.put(startChunk, startChunk);
            setDirty();
            return farm;
        }

        public FarmData getFarmByCrop(BlockPos pos) {
            ChunkPos owner = chunkToFarmOwner.get(new ChunkPos(pos));
            return owner != null ? farms.get(owner) : null;
        }

        public FarmData getFarmByMainChunk(ChunkPos mainChunk) { return farms.get(mainChunk); }

        public void tick(ServerLevel level) {
            List<FarmData> toRemove = new ArrayList<>();
            for (FarmData farm : farms.values()) {
                farm.tick(level);
                if (farm.isEmpty() && !farm.isRaidActive() && farm.getRaidCountdown(level) <= 0) {
                    farm.cleanup(level);
                    toRemove.add(farm);
                }
            }
            for (FarmData farm : toRemove) {
                for (ChunkPos c : farm.getChunks()) chunkToFarmOwner.remove(c);
                farms.remove(farm.getMainChunk());
            }
            if (!toRemove.isEmpty()) setDirty();
        }

        public Collection<FarmData> getAllFarms() { return farms.values(); }
    }

    public static class FarmData {
        private final ChunkPos mainChunk;
        private final Set<ChunkPos> chunks = new HashSet<>();
        private final Map<BlockPos, Long> rawCrops = new HashMap<>();
        private final Set<BlockPos> spentCrops = new HashSet<>();
        /** UUID рейдовых мобов -> их ценность. Персистентно: рейд завершается и после рестарта. */
        private final Map<UUID, Integer> raidMobs = new HashMap<>();

        private int accumulatedValue;
        private long stabilityTimer;
        private long raidCountdownEndTick = -1;
        private boolean raidActive;
        private boolean mobsSpawned;
        private UUID hologramUUID;
        private Vec3 farmCenter;
        private int currentRaidValue;
        private int totalRaidValue;
        private int originalFarmValue;
        private long raidStartTime = -1;

        public FarmData(ChunkPos mainChunk) { this.mainChunk = mainChunk; }

        // ---------- сериализация ----------
        public CompoundTag serialize() {
            CompoundTag tag = new CompoundTag();
            tag.putInt("mainX", mainChunk.x);
            tag.putInt("mainZ", mainChunk.z);
            ListTag chunkList = new ListTag();
            for (ChunkPos c : chunks) {
                CompoundTag ct = new CompoundTag();
                ct.putInt("x", c.x);
                ct.putInt("z", c.z);
                chunkList.add(ct);
            }
            tag.put("chunks", chunkList);
            ListTag rawList = new ListTag();
            for (Map.Entry<BlockPos, Long> e : rawCrops.entrySet()) {
                CompoundTag rt = new CompoundTag();
                rt.putInt("x", e.getKey().getX());
                rt.putInt("y", e.getKey().getY());
                rt.putInt("z", e.getKey().getZ());
                rt.putLong("tick", e.getValue());
                rawList.add(rt);
            }
            tag.put("rawCrops", rawList);
            ListTag spentList = new ListTag();
            for (BlockPos p : spentCrops) {
                CompoundTag st = new CompoundTag();
                st.putInt("x", p.getX());
                st.putInt("y", p.getY());
                st.putInt("z", p.getZ());
                spentList.add(st);
            }
            tag.put("spentCrops", spentList);
            ListTag mobList = new ListTag();
            for (Map.Entry<UUID, Integer> e : raidMobs.entrySet()) {
                CompoundTag mt = new CompoundTag();
                mt.putString("u", e.getKey().toString());
                mt.putInt("v", e.getValue());
                mobList.add(mt);
            }
            tag.put("raidMobs", mobList);
            tag.putInt("accumulatedValue", accumulatedValue);
            tag.putLong("stabilityTimer", stabilityTimer);
            tag.putLong("raidCountdownEndTick", raidCountdownEndTick);
            tag.putBoolean("raidActive", raidActive);
            tag.putBoolean("mobsSpawned", mobsSpawned);
            if (hologramUUID != null) tag.putUUID("hologramUUID", hologramUUID);
            if (farmCenter != null) {
                CompoundTag center = new CompoundTag();
                center.putDouble("x", farmCenter.x);
                center.putDouble("y", farmCenter.y);
                center.putDouble("z", farmCenter.z);
                tag.put("farmCenter", center);
            }
            tag.putInt("currentRaidValue", currentRaidValue);
            tag.putInt("totalRaidValue", totalRaidValue);
            tag.putInt("originalFarmValue", originalFarmValue);
            tag.putLong("raidStartTime", raidStartTime);
            return tag;
        }

        public static FarmData deserialize(CompoundTag tag) {
            FarmData farm = new FarmData(new ChunkPos(tag.getInt("mainX"), tag.getInt("mainZ")));
            ListTag chunkList = tag.getList("chunks", Tag.TAG_COMPOUND);
            for (int i = 0; i < chunkList.size(); i++) {
                CompoundTag ct = chunkList.getCompound(i);
                farm.chunks.add(new ChunkPos(ct.getInt("x"), ct.getInt("z")));
            }
            ListTag rawList = tag.getList("rawCrops", Tag.TAG_COMPOUND);
            for (int i = 0; i < rawList.size(); i++) {
                CompoundTag rt = rawList.getCompound(i);
                farm.rawCrops.put(new BlockPos(rt.getInt("x"), rt.getInt("y"), rt.getInt("z")), rt.getLong("tick"));
            }
            ListTag spentList = tag.getList("spentCrops", Tag.TAG_COMPOUND);
            for (int i = 0; i < spentList.size(); i++) {
                CompoundTag st = spentList.getCompound(i);
                farm.spentCrops.add(new BlockPos(st.getInt("x"), st.getInt("y"), st.getInt("z")));
            }
            ListTag mobList = tag.getList("raidMobs", Tag.TAG_COMPOUND);
            for (int i = 0; i < mobList.size(); i++) {
                CompoundTag mt = mobList.getCompound(i);
                try {
                    farm.raidMobs.put(UUID.fromString(mt.getString("u")), mt.getInt("v"));
                } catch (IllegalArgumentException ignored) {}
            }
            ListTag legacy = tag.getList("spawnedMobs", Tag.TAG_STRING);
            for (int i = 0; i < legacy.size(); i++) {
                try {
                    farm.raidMobs.putIfAbsent(UUID.fromString(legacy.getString(i)), 0);
                } catch (IllegalArgumentException ignored) {}
            }
            farm.accumulatedValue = tag.getInt("accumulatedValue");
            farm.stabilityTimer = tag.getLong("stabilityTimer");
            farm.raidCountdownEndTick = tag.getLong("raidCountdownEndTick");
            farm.raidActive = tag.getBoolean("raidActive");
            farm.mobsSpawned = tag.getBoolean("mobsSpawned");
            if (tag.hasUUID("hologramUUID")) farm.hologramUUID = tag.getUUID("hologramUUID");
            if (tag.contains("farmCenter", Tag.TAG_COMPOUND)) {
                CompoundTag c = tag.getCompound("farmCenter");
                farm.farmCenter = new Vec3(c.getDouble("x"), c.getDouble("y"), c.getDouble("z"));
            }
            farm.currentRaidValue = tag.getInt("currentRaidValue");
            farm.totalRaidValue = tag.getInt("totalRaidValue");
            farm.originalFarmValue = tag.getInt("originalFarmValue");
            farm.raidStartTime = tag.getLong("raidStartTime");
            return farm;
        }

        // ---------- культуры ----------
        public void addChunk(ChunkPos chunk) { chunks.add(chunk); }
        public Set<ChunkPos> getChunks() { return Collections.unmodifiableSet(chunks); }
        public void addRawCrop(BlockPos pos, long tick) { rawCrops.put(pos, tick); }
        public void removeRawCrop(BlockPos pos) { rawCrops.remove(pos); }
        public boolean containsRawCrop(BlockPos pos) { return rawCrops.containsKey(pos); }
        public boolean isSpentCrop(BlockPos pos) { return spentCrops.contains(pos); }
        public void removeSpentCrop(BlockPos pos) { spentCrops.remove(pos); }
        public void resetStabilityTimer() { stabilityTimer = 0; }
        public Set<BlockPos> getSpentCrops() { return Collections.unmodifiableSet(spentCrops); }
        public Set<BlockPos> getRawCrops() { return Collections.unmodifiableSet(rawCrops.keySet()); }
        public int getRawCropCount() { return rawCrops.size(); }
        public int getSpentCropCount() { return spentCrops.size(); }

        // ---------- тик ----------
        public void tick(ServerLevel level) {
            if (!level.isLoaded(mainChunk.getWorldPosition())) return;
            long now = level.getGameTime();

            if (raidActive) {
                if (now % 20 == 0) {
                    pruneMissingMobs(level);
                    RaidManager.syncFarmData(level, this, getGuiValue(level));
                    updateHologram(level);
                    if (raidStartTime > 0 && now - raidStartTime >= Config.RAID_GLOW_DELAY_TICKS.get()) {
                        applyGlowing(level);
                    }
                }
                if (mobsSpawned && raidMobs.isEmpty()) {
                    finishRaid(level); // победа
                    return;
                }
                if (raidStartTime > 0 && now - raidStartTime >= Config.RAID_TIMEOUT_TICKS.get()) {
                    // Отступление: боты уходят, но ценность и культуры СОХРАНЯЮТСЯ — рейд вернётся после отсчёта.
                    raidActive = false;
                    mobsSpawned = false;
                    for (UUID uuid : raidMobs.keySet()) {
                        Entity e = level.getEntity(uuid);
                        if (e != null) e.discard();
                    }
                    raidMobs.clear();
                    resetRaidValues();
                    raidCountdownEndTick = now + Config.RAID_COUNTDOWN_TICKS.get();
                    lockAllChunks(level, now + Config.RAID_COUNTDOWN_TICKS.get() + 24000L);
                    RaidManager.onRaidScheduled(level, this, accumulatedValue);
                    FarmManager.getData(level).setDirty();
                }
                return;
            }

            if (now % 20 == 0) {
                RaidManager.syncFarmData(level, this, getGuiValue(level));
                if (raidCountdownEndTick > 0) updateHologram(level);
            }

            if (raidCountdownEndTick > 0) {
                if (now >= raidCountdownEndTick) startRaid(level);
                return;
            }

            if (!rawCrops.isEmpty() && ++stabilityTimer >= Config.STABILITY_DELAY_TICKS.get()) {
                extractValue(level);
            }
        }

        public int getGuiValue(ServerLevel level) {
            if (raidActive) return RaidManager.getDisplayValue(this);
            int rawValue = 0;
            for (BlockPos pos : rawCrops.keySet()) {
                if (level.isLoaded(pos)) rawValue += CropScanningHandler.getCropValue(level.getBlockState(pos));
            }
            return accumulatedValue + rawValue;
        }

        private void extractValue(ServerLevel level) {
            int totalValue = 0;
            double sumX = 0, sumY = 0, sumZ = 0;
            int count = 0;
            Iterator<Map.Entry<BlockPos, Long>> it = rawCrops.entrySet().iterator();
            while (it.hasNext()) {
                BlockPos pos = it.next().getKey();
                if (!level.isLoaded(pos)) continue;
                BlockState state = level.getBlockState(pos);
                totalValue += CropScanningHandler.getCropValue(state);
                spentCrops.add(pos);
                sumX += pos.getX() + 0.5;
                sumY += pos.getY();
                sumZ += pos.getZ() + 0.5;
                count++;
                it.remove();
            }
            stabilityTimer = 0;
            if (count == 0) return;
            farmCenter = new Vec3(sumX / count, sumY / count, sumZ / count);
            accumulatedValue += totalValue;

            if (accumulatedValue > 0 && raidCountdownEndTick <= 0) {
                long countdown = Config.RAID_COUNTDOWN_TICKS.get();
                raidCountdownEndTick = level.getGameTime() + countdown;
                lockAllChunks(level, level.getGameTime() + countdown + 24000L);
                spawnHologram(level);
                RaidManager.onRaidScheduled(level, this, accumulatedValue);
            }
            FarmManager.getData(level).setDirty();
        }

        // ---------- рейд ----------
        private void startRaid(ServerLevel level) {
            raidActive = true;
            mobsSpawned = false;
            raidStartTime = level.getGameTime();
            raidCountdownEndTick = -1;
            if (originalFarmValue <= 0) originalFarmValue = accumulatedValue;
            LOGGER.info("[RAID] start farm={} value={}", mainChunk, accumulatedValue);
            if (!RaidManager.executeRaid(level, this, accumulatedValue, farmCenter)) {
                raidActive = false;
                raidStartTime = -1;
                raidCountdownEndTick = level.getGameTime() + 600;
            }
            FarmManager.getData(level).setDirty();
        }

        public boolean startRaidNow(ServerLevel level) {
            if (raidActive || accumulatedValue <= 0) return false;
            startRaid(level);
            return raidActive;
        }

        public void cancelRaid(ServerLevel level) {
            finishRaid(level);
        }

        /** Победа (или админ-отмена): полный сброс фермы. */
        private void finishRaid(ServerLevel level) {
            raidActive = false;
            mobsSpawned = false;
            raidCountdownEndTick = -1;
            raidStartTime = -1;
            for (UUID uuid : raidMobs.keySet()) {
                Entity entity = level.getEntity(uuid);
                if (entity != null) entity.discard();
            }
            raidMobs.clear();
            accumulatedValue = 0;
            rawCrops.clear();
            spentCrops.clear();
            resetRaidValues();
            unlockAllChunks(level);
            removeHologram(level);
            RaidManager.onRaidFinished(level, this);
            FarmManager.getData(level).setDirty();
            LOGGER.info("[RAID] finished farm={}", mainChunk);
        }

        private void pruneMissingMobs(ServerLevel level) {
            Iterator<Map.Entry<UUID, Integer>> it = raidMobs.entrySet().iterator();
            boolean changed = false;
            while (it.hasNext()) {
                Map.Entry<UUID, Integer> e = it.next();
                Entity entity = level.getEntity(e.getKey());
                // null может означать НЕЗАГРУЖЕННЫЙ чанк — не считаем такого моба мёртвым.
                // Удаляем только загруженного и точно мёртвого (страховка; основное — событие смерти).
                if (entity != null && !entity.isAlive()) {
                    currentRaidValue = Math.max(0, currentRaidValue - e.getValue());
                    it.remove();
                    changed = true;
                }
            }
            if (changed) FarmManager.getData(level).setDirty();
        }

        private void applyGlowing(ServerLevel level) {
            for (UUID uuid : raidMobs.keySet()) {
                if (level.getEntity(uuid) instanceof Mob mob && !mob.hasEffect(MobEffects.GLOWING)) {
                    mob.addEffect(new MobEffectInstance(MobEffects.GLOWING, 200, 0, false, false));
                }
            }
        }

        public void addSpawnedMob(UUID uuid, int value) {
            raidMobs.put(uuid, value);
            mobsSpawned = true;
        }

        public void removeSpawnedMob(UUID uuid) {
            Integer value = raidMobs.remove(uuid);
            if (value != null) {
                currentRaidValue = Math.max(0, currentRaidValue - value);
            }
        }

        public int getSpawnedMobCount() { return raidMobs.size(); }

        // ---------- чанки ----------
        private void lockAllChunks(ServerLevel level, long until) {
            int radius = Config.LOCKDOWN_RADIUS.get();
            for (ChunkPos farmChunk : chunks) {
                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        CropScanningHandler.lockChunk(level, new ChunkPos(farmChunk.x + dx, farmChunk.z + dz), until);
                    }
                }
            }
        }

        private void unlockAllChunks(ServerLevel level) {
            int radius = Config.LOCKDOWN_RADIUS.get();
            for (ChunkPos farmChunk : chunks) {
                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        CropScanningHandler.unlockChunk(level, new ChunkPos(farmChunk.x + dx, farmChunk.z + dz));
                    }
                }
            }
        }

        private Component hologramText(ServerLevel level) {
            long ticks = raidActive
                    ? Math.max(0, Config.RAID_TIMEOUT_TICKS.get() - (level.getGameTime() - raidStartTime))
                    : getRaidCountdown(level);
            long seconds = ticks / 20;
            String time = String.format("%02d:%02d", seconds / 60, seconds % 60);
            return Component.literal(time).withStyle(raidActive ? ChatFormatting.GOLD : ChatFormatting.RED);
        }

        private CompoundTag buildHologramNbt(Display.TextDisplay td, ServerLevel level) {
            CompoundTag nbt = new CompoundTag();
            td.saveWithoutId(nbt);
            nbt.putString("text", Component.Serializer.toJson(hologramText(level), level.registryAccess()));
            nbt.putString("billboard", "center");
            nbt.putBoolean("see_through", true);
            nbt.putInt("background", 0);
            return nbt;
        }

        private void spawnHologram(ServerLevel level) {
            if (farmCenter == null) return;
            Display.TextDisplay td = EntityType.TEXT_DISPLAY.create(level);
            if (td == null) return;
            td.setPos(farmCenter.x, farmCenter.y + 1.0, farmCenter.z);
            td.setNoGravity(true);
            td.setInvulnerable(true);
            td.addTag("dristmechanic_hologram");
            td.load(buildHologramNbt(td, level));
            level.addFreshEntity(td);
            hologramUUID = td.getUUID();
        }

        private void updateHologram(ServerLevel level) {
            if (hologramUUID == null) return;
            if (level.getEntity(hologramUUID) instanceof Display.TextDisplay td && td.isAlive()) {
                td.load(buildHologramNbt(td, level));
            } else {
                hologramUUID = null;
                spawnHologram(level);
            }
        }

        private void removeHologram(ServerLevel level) {
            if (hologramUUID == null) return;
            Entity entity = level.getEntity(hologramUUID);
            if (entity != null && entity.isAlive()) entity.discard();
            hologramUUID = null;
        }

        public void cleanup(ServerLevel level) { removeHologram(level); }

        // ---------- геттеры ----------
        public boolean isEmpty() { return rawCrops.isEmpty() && accumulatedValue == 0 && !raidActive && raidMobs.isEmpty(); }
        public boolean isRaidActive() { return raidActive; }
        public int getAccumulatedValue() { return accumulatedValue; }
        public ChunkPos getMainChunk() { return mainChunk; }
        public Vec3 getFarmCenter() { return farmCenter; }
        public long getRaidCountdown(ServerLevel level) {
            return raidCountdownEndTick < 0 ? 0 : Math.max(0, raidCountdownEndTick - level.getGameTime());
        }
        public int getCurrentRaidValue() { return currentRaidValue; }
        public void setCurrentRaidValue(int v) { this.currentRaidValue = v; }
        public int getTotalRaidValue() { return totalRaidValue; }
        public void setTotalRaidValue(int v) { this.totalRaidValue = v; }
        public int getOriginalFarmValue() { return originalFarmValue; }
        public void setOriginalFarmValue(int v) { this.originalFarmValue = v; }
        public void resetRaidValues() { currentRaidValue = 0; totalRaidValue = 0; originalFarmValue = 0; }
    }
}