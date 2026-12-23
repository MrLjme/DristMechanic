package com.dristmechanic.dristmechanic;

import com.dristmechanic.dristmechanic.handler.CropScanningHandler;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.neoforge.common.ModConfigSpec;

import java.util.Arrays;
import java.util.List;

@EventBusSubscriber(modid = Dristmechanic.MODID)
public class Config {

    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.BooleanValue CROPS_REQUIRE_WATER = BUILDER
            .comment("Crops only grow on moist farmland (moisture > 0). Farmland moisture textures are bundled.")
            .define("cropsRequireWater", true);

    public static final ModConfigSpec.ConfigValue<List<? extends String>> CROP_VALUES = BUILDER
            .comment("Format: 'modid:blockname=value'. Crop value feeds raid difficulty.")
            .defineList("cropValues", Arrays.asList(
                    "minecraft:wheat=1",
                    "minecraft:carrots=2",
                    "minecraft:potatoes=3",
                    "minecraft:beetroots=1",
                    "minecraft:melon_stem=5",
                    "minecraft:pumpkin_stem=5",
                    "farmersdelight:budding_tomatoes=3",
                    "farmersdelight:onions=3",
                    "farmersdelight:cabbages=3"
            ), o -> o instanceof String);

    public static final ModConfigSpec.IntValue STABILITY_DELAY_TICKS = BUILDER
            .comment("Ticks (20 = 1s) a crop must stay planted before its value is extracted.")
            .defineInRange("stabilityDelayTicks", 60, 20, 600);

    public static final ModConfigSpec.IntValue RAID_COUNTDOWN_TICKS = BUILDER
            .comment("Ticks between value extraction and raid start.")
            .defineInRange("raidCountdownTicks", 1200, 200, 3600);

    public static final ModConfigSpec.IntValue RAID_TIMEOUT_TICKS = BUILDER
            .comment("Raid duration limit. On timeout bots leave with the value (raid failed), chunks unlock.")
            .defineInRange("raidTimeoutTicks", 12000, 1200, 72000);

    public static final ModConfigSpec.IntValue RAID_PLAYER_RADIUS = BUILDER
            .comment("Raid starts only with a player within this radius; player count for budget uses the same radius.")
            .defineInRange("raidPlayerRadius", 128, 32, 512);

    public static final ModConfigSpec.IntValue RAID_GLOW_DELAY_TICKS = BUILDER
            .comment("Remaining raiders glow after this many ticks, so the last mob is easy to find.")
            .defineInRange("raidGlowDelayTicks", 2400, 200, 12000);

    public static final ModConfigSpec.IntValue LOCKDOWN_RADIUS = BUILDER
            .comment("Chunk radius around the farm where planting is blocked during countdown/raid.")
            .defineInRange("lockdownRadius", 1, 0, 10);

    public static final ModConfigSpec.ConfigValue<List<? extends Integer>> LEVEL_THRESHOLDS = BUILDER
            .comment("Raid level thresholds, ascending. Level i+1 starts at thresholds[i].")
            .defineList("levelThresholds", Arrays.asList(0, 50, 100, 550, 1000, 5500, 10001), o -> o instanceof Integer);

    public static final ModConfigSpec.ConfigValue<List<? extends Integer>> MIN_BUDGET = BUILDER
            .defineList("minBudget", Arrays.asList(2, 20, 75, 125, 300, 500, 1000), o -> o instanceof Integer);

    public static final ModConfigSpec.ConfigValue<List<? extends Integer>> MAX_BUDGET = BUILDER
            .defineList("maxBudget", Arrays.asList(30, 50, 135, 200, 500, 700, 5000), o -> o instanceof Integer);

    public static final ModConfigSpec.IntValue MAX_CROP_VALUE = BUILDER
            .defineInRange("maxCropValue", 100000, 1, Integer.MAX_VALUE);

    public static final ModConfigSpec.ConfigValue<List<? extends Double>> PLAYER_MULTIPLIERS = BUILDER
            .comment("Budget multiplier for 1 / 2 / 3+ players near the farm.")
            .defineList("playerMultipliers", Arrays.asList(1.0, 1.5, 2.0), o -> o instanceof Double);

    public static final ModConfigSpec.IntValue SPAWN_INTERVAL_TICKS = BUILDER
            .defineInRange("spawnIntervalTicks", 40, 1, 1200);

    public static final ModConfigSpec.ConfigValue<List<? extends String>> GUARANTEED_SPAWNS = BUILDER
            .comment("'level:modid:mob:qty,...' or 'level:random:optA|optB'.")
            .defineList("guaranteedSpawns", Arrays.asList(
                    "1:dristmechanic:haybot:1,dristmechanic:totebot:2",
                    "2:dristmechanic:haybot:3,dristmechanic:totebot:2",
                    "3:dristmechanic:haybot:3,dristmechanic:totebot:2,dristmechanic:totebot:1",
                    "4:random:dristmechanic:haybot:2,dristmechanic:totebot:1,dristmechanic:tapebot:1,dristmechanic:tapebot:1|dristmechanic:haybot:2,dristmechanic:totebot:2,dristmechanic:totebot:1,dristmechanic:tapebot:1|dristmechanic:totebot:2,dristmechanic:totebot:1",
                    "5:dristmechanic:farmbot:1",
                    "6:dristmechanic:farmbot:1",
                    "7:dristmechanic:farmbot:3"
            ), o -> o instanceof String);

    public static final ModConfigSpec.ConfigValue<List<? extends String>> BUDGET_GROUPS = BUILDER
            .comment("'level:cost:weight:modid:mob:qty,...'. Groups are picked by weight while budget lasts.")
            .defineList("budgetGroups", Arrays.asList(
                    "1:2:1:dristmechanic:totebot:1",
                    "1:4:10:dristmechanic:totebot:2",
                    "1:5:100:dristmechanic:haybot:1",
                    "1:9:100:dristmechanic:totebot:2,dristmechanic:haybot:1",
                    "1:12:100:dristmechanic:totebot:1,dristmechanic:haybot:2",
                    "2:7:1:dristmechanic:totebot:1,dristmechanic:haybot:1",
                    "2:12:10:dristmechanic:totebot:1,dristmechanic:haybot:1,dristmechanic:totebot:1",
                    "2:17:50:dristmechanic:totebot:1,dristmechanic:haybot:2,dristmechanic:totebot:1",
                    "2:19:100:dristmechanic:totebot:2,dristmechanic:haybot:3",
                    "3:7:1:dristmechanic:totebot:1,dristmechanic:haybot:1",
                    "3:12:10:dristmechanic:totebot:1,dristmechanic:haybot:1,dristmechanic:totebot:1",
                    "3:17:50:dristmechanic:totebot:1,dristmechanic:haybot:2,dristmechanic:totebot:1",
                    "3:19:100:dristmechanic:totebot:2,dristmechanic:haybot:3",
                    "3:24:50:dristmechanic:totebot:2,dristmechanic:totebot:1",
                    "3:16:50:dristmechanic:totebot:3,dristmechanic:tapebot:1,dristmechanic:tapebot:1",
                    "4:7:1:dristmechanic:totebot:1,dristmechanic:haybot:1",
                    "4:12:10:dristmechanic:totebot:1,dristmechanic:haybot:1,dristmechanic:totebot:1",
                    "4:17:50:dristmechanic:totebot:1,dristmechanic:haybot:2,dristmechanic:totebot:1",
                    "4:19:100:dristmechanic:totebot:2,dristmechanic:haybot:3",
                    "4:19:50:dristmechanic:totebot:2,dristmechanic:totebot:1",
                    "4:16:50:dristmechanic:totebot:3,dristmechanic:tapebot:1,dristmechanic:tapebot:1",
                    "4:19:50:dristmechanic:totebot:2,dristmechanic:tapebot:2,dristmechanic:tapebot:1",
                    "5:7:1:dristmechanic:haybot:1,dristmechanic:totebot:1",
                    "5:14:10:dristmechanic:haybot:2,dristmechanic:totebot:2",
                    "5:18:50:dristmechanic:totebot:5",
                    "5:21:100:dristmechanic:haybot:3,dristmechanic:totebot:3",
                    "5:24:80:dristmechanic:totebot:6",
                    "5:28:100:dristmechanic:totebot:7",
                    "5:21:50:dristmechanic:tapebot:3,dristmechanic:totebot:3",
                    "5:36:60:dristmechanic:tapebot:3,dristmechanic:haybot:3",
                    "5:31:40:dristmechanic:tapebot:3,dristmechanic:tapebot:2,dristmechanic:haybot:3",
                    "5:56:30:dristmechanic:tapebot:4,dristmechanic:haybot:3",
                    "5:75:60:dristmechanic:farmbot:1",
                    "5:75:60:dristmechanic:red_tapebot:1",
                    "6:7:1:dristmechanic:haybot:1,dristmechanic:totebot:1",
                    "6:14:10:dristmechanic:haybot:2,dristmechanic:totebot:2",
                    "6:18:50:dristmechanic:totebot:5",
                    "6:21:100:dristmechanic:haybot:3,dristmechanic:totebot:3",
                    "6:24:80:dristmechanic:totebot:6",
                    "6:28:100:dristmechanic:totebot:7",
                    "6:21:50:dristmechanic:tapebot:3,dristmechanic:totebot:3",
                    "6:36:60:dristmechanic:tapebot:3,dristmechanic:haybot:3",
                    "6:31:40:dristmechanic:tapebot:3,dristmechanic:tapebot:2,dristmechanic:haybot:3",
                    "6:56:30:dristmechanic:tapebot:4,dristmechanic:haybot:3",
                    "6:75:60:dristmechanic:farmbot:1",
                    "6:75:60:dristmechanic:red_tapebot:1",
                    "7:7:1:dristmechanic:haybot:1,dristmechanic:totebot:1",
                    "7:14:10:dristmechanic:haybot:2,dristmechanic:totebot:2",
                    "7:18:50:dristmechanic:totebot:5",
                    "7:21:100:dristmechanic:haybot:3,dristmechanic:totebot:3",
                    "7:24:80:dristmechanic:totebot:6",
                    "7:28:100:dristmechanic:totebot:7",
                    "7:21:50:dristmechanic:tapebot:3,dristmechanic:totebot:3",
                    "7:36:60:dristmechanic:tapebot:3,dristmechanic:haybot:3",
                    "7:31:40:dristmechanic:tapebot:3,dristmechanic:tapebot:2,dristmechanic:haybot:3",
                    "7:56:30:dristmechanic:tapebot:4,dristmechanic:haybot:3",
                    "7:75:60:dristmechanic:farmbot:1",
                    "7:75:60:dristmechanic:red_tapebot:1"
            ), o -> o instanceof String);

    public static final ModConfigSpec SPEC = BUILDER.build();

    @SubscribeEvent
    static void onConfigChanged(final ModConfigEvent event) {
        if (event.getConfig().getSpec() == SPEC) {
            CropScanningHandler.rebuildCache(CROP_VALUES.get());
        }
    }
}