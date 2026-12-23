package com.dristmechanic.dristmechanic.handler;

import com.dristmechanic.dristmechanic.Config;
import com.dristmechanic.dristmechanic.Dristmechanic;
import com.dristmechanic.dristmechanic.entity.AbstractBotEntity;
import com.dristmechanic.dristmechanic.init.ModEntities;
import com.dristmechanic.dristmechanic.network.RaidDataPayload;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

@EventBusSubscriber(modid = Dristmechanic.MODID)
public class RaidManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(Dristmechanic.MODID);
    private static final Map<ResourceKey<Level>, List<RaidSpawnTask>> activeSpawnTasks = new ConcurrentHashMap<>();

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        activeSpawnTasks.clear();
    }

    // ---------- синхронизация ----------
    public static void syncFarmData(ServerLevel level, FarmManager.FarmData farm, int guiValue) {
        boolean raid = farm.isRaidActive();
        int max = raid ? Math.max(1, farm.getOriginalFarmValue()) : Config.MAX_CROP_VALUE.get();
        ChunkPos id = farm.getMainChunk();
        Vec3 center = farm.getFarmCenter();
        double cx = center != null ? center.x : id.getMiddleBlockX() + 0.5;
        double cz = center != null ? center.z : id.getMiddleBlockZ() + 0.5;
        int countdown = (int) Math.min(Integer.MAX_VALUE, farm.getRaidCountdown(level));
        double rangeSq = 160.0 * 160.0;
        for (ServerPlayer player : level.players()) {
            double dx = player.getX() - cx;
            double dz = player.getZ() - cz;
            if (dx * dx + dz * dz > rangeSq) continue;
            PacketDistributor.sendToPlayer(player, new RaidDataPayload(
                    id.x, id.z, cx, cz, guiValue > 0, guiValue, max, raid, countdown));
        }
    }

    public static void onRaidScheduled(ServerLevel level, FarmManager.FarmData farm, int value) {
        farm.setOriginalFarmValue(value);
        syncFarmData(level, farm, value);
        FarmManager.getData(level).setDirty();
    }

    public static void onRaidFinished(ServerLevel level, FarmManager.FarmData farm) {
        syncFarmData(level, farm, 0);
        FarmManager.getData(level).setDirty();
    }

    public static int getDisplayValue(FarmManager.FarmData farm) {
        int current = farm.getCurrentRaidValue();
        int original = farm.getOriginalFarmValue();
        int total = farm.getTotalRaidValue();
        if (current <= 0) return 0;
        if (total > 0 && original > 0) {
            return Math.max(1, (int) Math.ceil(original * ((double) current / total)));
        }
        return Math.max(1, current);
    }

    // ---------- смерть рейдового моба ----------
    @SubscribeEvent
    public static void onMobDeath(LivingDeathEvent event) {
        if (!(event.getEntity() instanceof AbstractBotEntity bot) || bot.level().isClientSide) return;
        CompoundTag data = bot.getPersistentData();
        if (!data.contains(AbstractBotEntity.TAG_FARM_CHUNK)) return;
        ServerLevel level = (ServerLevel) bot.level();
        FarmManager.FarmData farm = FarmManager.getData(level)
                .getFarmByMainChunk(new ChunkPos(data.getLong(AbstractBotEntity.TAG_FARM_CHUNK)));
        if (farm == null) return;
        farm.removeSpawnedMob(bot.getUUID());
        syncFarmData(level, farm, getDisplayValue(farm));
        FarmManager.getData(level).setDirty();
    }

    public static int mobValue(EntityType<?> type) {
        if (type == ModEntities.FARMBOT.get()) return 100;
        if (type == ModEntities.HAYBOT.get()) return 20;
        if (type == ModEntities.RED_TAPEBOT.get()) return 15;
        if (type == ModEntities.TAPEBOT.get()) return 10;
        if (type == ModEntities.TOTEBOT.get()) return 5;
        return 1;
    }

    // ---------- запуск рейда ----------
    public static boolean executeRaid(ServerLevel level, FarmManager.FarmData farm, int farmValue, Vec3 farmCenter) {
        Vec3 center = farmCenter != null ? farmCenter
                : new Vec3(farm.getMainChunk().getMiddleBlockX() + 0.5, 64, farm.getMainChunk().getMiddleBlockZ() + 0.5);
        int raidLevel = getRaidLevel(farmValue);
        int playerCount = level.players().size();
        int budget = calculateBudget(raidLevel, farmValue, playerCount);

        List<Enemy> enemies = new ArrayList<>();
        SpawnGroup guaranteed = getGuaranteedSpawn(raidLevel);
        if (guaranteed != null) enemies.addAll(guaranteed.enemies());
        for (SpawnGroup group : selectBudgetGroups(budget, raidLevel)) enemies.addAll(group.enemies());

        List<EntityType<?>> mobTypes = new ArrayList<>();
        for (Enemy e : enemies) {
            ResourceLocation id = ResourceLocation.tryParse(e.entityId());
            if (id == null) continue;
            EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getOptional(id).orElse(null);
            if (type == null) {
                LOGGER.warn("[RAID] Unknown entity id in config: {}", e.entityId());
                continue;
            }
            for (int i = 0; i < e.qty(); i++) mobTypes.add(type);
        }
        if (mobTypes.isEmpty()) {
            LOGGER.warn("[RAID] No valid enemies for level {}, aborting", raidLevel);
            return false;
        }
        Collections.shuffle(mobTypes);

        int totalRaidValue = 0;
        for (EntityType<?> type : mobTypes) totalRaidValue += mobValue(type);
        farm.setCurrentRaidValue(totalRaidValue);
        farm.setTotalRaidValue(totalRaidValue);

        int desiredPoints = Mth.clamp(mobTypes.size() / 3, 8, 40);
        List<BlockPos> spawnPoints = findRaidSpawnPoints(level, center, desiredPoints, 32, 65);
        if (spawnPoints.isEmpty()) spawnPoints = findRaidSpawnPoints(level, center, desiredPoints, 8, 20);
        if (spawnPoints.isEmpty()) {
            LOGGER.warn("[RAID] No valid spawn points near {}, aborting", center);
            farm.resetRaidValues();
            return false;
        }

        int batchSize = Math.min(100, mobTypes.size());
        List<EntityType<?>> firstBatch = new ArrayList<>(mobTypes.subList(0, batchSize));
        mobTypes.subList(0, batchSize).clear();

        RaidSpawnTask task = new RaidSpawnTask();
        task.remainingMobs = mobTypes;
        task.spawnPoints = spawnPoints;
        task.center = center;
        task.farmMainChunk = farm.getMainChunk();
        activeSpawnTasks.computeIfAbsent(level.dimension(), k -> new ArrayList<>()).add(task);

        spawnBatch(level, firstBatch, spawnPoints, center, farm);
        syncFarmData(level, farm, getDisplayValue(farm));
        FarmManager.getData(level).setDirty();
        LOGGER.info("[RAID] level={} budget={} players={} mobs={} value={}",
                raidLevel, budget, playerCount, totalRaidValue, farmValue);
        return true;
    }

    // ---------- волны ----------
    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        for (ServerLevel level : event.getServer().getAllLevels()) {
            tickSpawnTasks(level);
        }
    }

    private static void tickSpawnTasks(ServerLevel level) {
        List<RaidSpawnTask> tasks = activeSpawnTasks.get(level.dimension());
        if (tasks == null || tasks.isEmpty()) return;
        Iterator<RaidSpawnTask> it = tasks.iterator();
        while (it.hasNext()) {
            RaidSpawnTask task = it.next();
            if (!level.isLoaded(task.farmMainChunk.getWorldPosition())) continue;
            FarmManager.FarmData farm = FarmManager.getData(level).getFarmByMainChunk(task.farmMainChunk);
            if (farm == null || !farm.isRaidActive()) {
                it.remove();
                continue;
            }
            int alive = farm.getSpawnedMobCount();
            if (alive <= 50 && !task.remainingMobs.isEmpty()) {
                int batch = Math.min(100, task.remainingMobs.size());
                List<EntityType<?>> next = new ArrayList<>(task.remainingMobs.subList(0, batch));
                task.remainingMobs.subList(0, batch).clear();
                spawnBatch(level, next, task.spawnPoints, task.center, farm);
            }
            if (task.remainingMobs.isEmpty() && alive == 0) it.remove();
        }
        if (tasks.isEmpty()) activeSpawnTasks.remove(level.dimension());
    }

    private static void spawnBatch(ServerLevel level, List<EntityType<?>> types, List<BlockPos> points,
                                   Vec3 center, FarmManager.FarmData farm) {
        if (points.isEmpty() || types.isEmpty()) return;
        ThreadLocalRandom random = ThreadLocalRandom.current();
        BlockPos centerPos = BlockPos.containing(center);
        for (EntityType<?> type : types) {
            Entity created = type.create(level);
            if (!(created instanceof Mob mob)) continue;
            BlockPos pos = points.get(random.nextInt(points.size()));
            mob.moveTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, random.nextFloat() * 360F, 0);
            mob.finalizeSpawn(level, level.getCurrentDifficultyAt(pos), MobSpawnType.EVENT, null);
            mob.setPersistenceRequired();
            int value = mobValue(type);
            mob.getPersistentData().putLong(AbstractBotEntity.TAG_FARM_CHUNK, farm.getMainChunk().toLong());
            mob.getPersistentData().putInt(AbstractBotEntity.TAG_RAID_VALUE, value);
            if (mob instanceof AbstractBotEntity bot) bot.setRaidTarget(centerPos);
            farm.addSpawnedMob(mob.getUUID(), value);
            level.addFreshEntity(mob);
        }
        FarmManager.getData(level).setDirty();
    }

    // ---------- точки спавна ----------
    private static List<BlockPos> findRaidSpawnPoints(ServerLevel level, Vec3 center, int max, double minDist, double maxDist) {
        List<BlockPos> result = new ArrayList<>();
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < max; i++) {
            double angle = random.nextDouble() * 2 * Math.PI;
            double distance = random.nextDouble(minDist, maxDist);
            int x = (int) (center.x + Math.cos(angle) * distance);
            int z = (int) (center.z + Math.sin(angle) * distance);
            BlockPos pos = findClosestValidSpawn(level, x, z, (int) center.y);
            if (pos != null) result.add(pos);
        }
        return result;
    }

    private static BlockPos findClosestValidSpawn(ServerLevel level, int x, int z, int y) {
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight();
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int o = 0; o < 48; o++) {
            if (y + o < maxY) {
                m.set(x, y + o, z);
                if (isValidSpawn(level, m)) return m.immutable();
            }
            if (o > 0 && y - o >= minY) {
                m.set(x, y - o, z);
                if (isValidSpawn(level, m)) return m.immutable();
            }
        }
        return null;
    }

    private static boolean isValidSpawn(ServerLevel level, BlockPos p) {
        if (!level.isLoaded(p)) return false;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int x = -1; x <= 1; x++) {
            for (int y = 0; y <= 2; y++) {
                for (int z = -1; z <= 1; z++) {
                    m.set(p.getX() + x, p.getY() + y, p.getZ() + z);
                    var state = level.getBlockState(m);
                    if (!state.getCollisionShape(level, m).isEmpty() || !state.getFluidState().isEmpty()) return false;
                }
            }
        }
        m.set(p.getX(), p.getY() - 1, p.getZ());
        return !level.getBlockState(m).getCollisionShape(level, m).isEmpty();
    }

    // ---------- бюджет/уровень (как в оригинале) ----------
    private static int getRaidLevel(int farmValue) {
        List<? extends Integer> thresholds = Config.LEVEL_THRESHOLDS.get();
        int level = 0;
        for (int i = 0; i < thresholds.size(); i++) {
            if (farmValue >= thresholds.get(i)) level = i + 1;
            else break;
        }
        return Math.min(level, thresholds.size());
    }

    private static int calculateBudget(int levelIndex, int farmValue, int playerCount) {
        if (levelIndex < 1) return 0;
        List<? extends Integer> thresholds = Config.LEVEL_THRESHOLDS.get();
        List<? extends Integer> mins = Config.MIN_BUDGET.get();
        List<? extends Integer> maxs = Config.MAX_BUDGET.get();
        List<? extends Double> multipliers = Config.PLAYER_MULTIPLIERS.get();
        if (levelIndex > thresholds.size() || levelIndex > mins.size() || levelIndex > maxs.size()) return 0;

        int currentMin = thresholds.get(levelIndex - 1);
        int nextMin = levelIndex < thresholds.size() ? thresholds.get(levelIndex) : Config.MAX_CROP_VALUE.get();
        float progress = nextMin > currentMin
                ? Mth.clamp((float) (farmValue - currentMin) / (nextMin - currentMin), 0F, 1F) : 1F;

        float multiplier = 1F;
        if (playerCount == 1 && !multipliers.isEmpty()) multiplier = multipliers.get(0).floatValue();
        else if (playerCount == 2 && multipliers.size() > 1) multiplier = multipliers.get(1).floatValue();
        else if (playerCount >= 3 && multipliers.size() > 2) multiplier = multipliers.get(2).floatValue();

        int min = mins.get(levelIndex - 1);
        int max = maxs.get(levelIndex - 1);
        return Math.round(((max - min) * progress) + (min * multiplier));
    }

    private static SpawnGroup getGuaranteedSpawn(int levelIndex) {
        String prefix = levelIndex + ":";
        for (String spawn : Config.GUARANTEED_SPAWNS.get()) {
            if (!spawn.startsWith(prefix)) continue;
            String data = spawn.substring(prefix.length());
            if (data.startsWith("random:")) {
                String[] options = data.substring(7).split("\\|");
                data = options[ThreadLocalRandom.current().nextInt(options.length)];
            }
            return parseSpawnGroup(data, 0, 0);
        }
        return null;
    }

    private static List<SpawnGroup> selectBudgetGroups(int budget, int levelIndex) {
        List<SpawnGroup> selected = new ArrayList<>();
        List<SpawnGroup> available = new ArrayList<>();
        String prefix = levelIndex + ":";
        for (String entry : Config.BUDGET_GROUPS.get()) {
            if (!entry.startsWith(prefix)) continue;
            String data = entry.substring(prefix.length());
            int first = data.indexOf(':');
            int second = data.indexOf(':', first + 1);
            if (first <= 0 || second <= first) continue;
            try {
                int cost = Integer.parseInt(data.substring(0, first));
                int weight = Integer.parseInt(data.substring(first + 1, second));
                SpawnGroup group = parseSpawnGroup(data.substring(second + 1), cost, weight);
                if (group != null) available.add(group);
            } catch (NumberFormatException ignored) {}
        }
        int remaining = budget;
        ThreadLocalRandom random = ThreadLocalRandom.current();
        while (remaining > 0) {
            List<SpawnGroup> affordable = new ArrayList<>();
            int totalWeight = 0;
            for (SpawnGroup g : available) {
                if (g.cost() <= remaining) {
                    affordable.add(g);
                    totalWeight += g.weight();
                }
            }
            if (affordable.isEmpty() || totalWeight <= 0) break;
            int roll = random.nextInt(totalWeight);
            SpawnGroup chosen = affordable.get(0);
            for (SpawnGroup g : affordable) {
                roll -= g.weight();
                if (roll < 0) { chosen = g; break; }
            }
            selected.add(chosen);
            remaining -= chosen.cost();
        }
        return selected;
    }

    private static SpawnGroup parseSpawnGroup(String data, int cost, int weight) {
        List<Enemy> enemies = new ArrayList<>();
        for (String part : data.split(",")) {
            String[] ep = part.trim().split(":");
            if (ep.length < 3) continue;
            try {
                enemies.add(new Enemy(ep[0] + ":" + ep[1], Integer.parseInt(ep[2])));
            } catch (NumberFormatException ignored) {}
        }
        return enemies.isEmpty() ? null : new SpawnGroup(enemies, cost, weight);
    }

    private record Enemy(String entityId, int qty) {}
    private record SpawnGroup(List<Enemy> enemies, int cost, int weight) {}

    private static class RaidSpawnTask {
        List<EntityType<?>> remainingMobs;
        List<BlockPos> spawnPoints;
        Vec3 center;
        ChunkPos farmMainChunk;
    }
}