package com.dristmechanic.dristmechanic.handler;

import com.dristmechanic.dristmechanic.Dristmechanic;
import com.dristmechanic.dristmechanic.entity.AbstractBotEntity;
import com.dristmechanic.dristmechanic.init.ModEntities;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.SpawnPlacementTypes;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.RegisterSpawnPlacementsEvent;

import java.util.List;

@EventBusSubscriber(modid = Dristmechanic.MODID)
public class ModSpawns {

    @SubscribeEvent
    public static void registerSpawnPlacements(RegisterSpawnPlacementsEvent event) {
        List<EntityType<?>> bots = List.of(
                ModEntities.TOTEBOT.get(), ModEntities.HAYBOT.get(), ModEntities.TAPEBOT.get(),
                ModEntities.FARMBOT.get(), ModEntities.RED_TAPEBOT.get());
        for (EntityType<?> type : bots) {
            event.register(type, SpawnPlacementTypes.ON_GROUND, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                    (t, level, spawnType, pos, random) -> AbstractBotEntity.checkBotSpawnRules(level, spawnType, pos),
                    RegisterSpawnPlacementsEvent.Operation.REPLACE);
        }
    }
}