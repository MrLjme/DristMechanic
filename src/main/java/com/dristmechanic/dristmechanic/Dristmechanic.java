package com.dristmechanic.dristmechanic;

import com.dristmechanic.dristmechanic.entity.FarmbotEntity;
import com.dristmechanic.dristmechanic.entity.HaybotEntity;
import com.dristmechanic.dristmechanic.entity.RedTapebotEntity;
import com.dristmechanic.dristmechanic.entity.TapebotEntity;
import com.dristmechanic.dristmechanic.entity.TotebotEntity;
import com.dristmechanic.dristmechanic.init.ModAttachments;
import com.dristmechanic.dristmechanic.init.ModEntities;
import com.dristmechanic.dristmechanic.init.ModSounds;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.SpawnEggItem;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent;
import net.neoforged.neoforge.event.entity.EntityAttributeCreationEvent;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;

@Mod(Dristmechanic.MODID)
public class Dristmechanic {
    public static final String MODID = "dristmechanic";

    public static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(MODID);
    public static final DeferredRegister<CreativeModeTab> CREATIVE_MODE_TABS =
            DeferredRegister.create(Registries.CREATIVE_MODE_TAB, MODID);
    public static final DeferredRegister<ParticleType<?>> PARTICLES =
            DeferredRegister.create(BuiltInRegistries.PARTICLE_TYPE, MODID);

    public static final DeferredHolder<ParticleType<?>, SimpleParticleType> FLASH =
            PARTICLES.register("flash", () -> new SimpleParticleType(false));
    public static final DeferredHolder<ParticleType<?>, SimpleParticleType> SCRAP =
            PARTICLES.register("scrap", () -> new SimpleParticleType(false));

    public static final DeferredItem<SpawnEggItem> TOTEBOT_SPAWN_EGG = ITEMS.registerItem("totebot_spawn_egg",
            p -> new SpawnEggItem(ModEntities.TOTEBOT.get(), 0x648e3d, 0xa5c5e5, p));
    public static final DeferredItem<SpawnEggItem> HAYBOT_SPAWN_EGG = ITEMS.registerItem("haybot_spawn_egg",
            p -> new SpawnEggItem(ModEntities.HAYBOT.get(), 0xdb6241, 0xf3b93f, p));
    public static final DeferredItem<SpawnEggItem> FARMBOT_SPAWN_EGG = ITEMS.registerItem("farmbot_spawn_egg",
            p -> new SpawnEggItem(ModEntities.FARMBOT.get(), 0xec5234, 0xffffff, p));
    public static final DeferredItem<SpawnEggItem> TAPEBOT_SPAWN_EGG = ITEMS.registerItem("tapebot_spawn_egg",
            p -> new SpawnEggItem(ModEntities.TAPEBOT.get(), 0x2859c9, 0xcda03a, p));
    public static final DeferredItem<SpawnEggItem> RED_TAPEBOT_SPAWN_EGG = ITEMS.registerItem("red_tapebot_spawn_egg",
            p -> new SpawnEggItem(ModEntities.RED_TAPEBOT.get(), 0xc63530, 0xcda03a, p));

    public Dristmechanic(IEventBus modBus, ModContainer container) {
        ModAttachments.ATTACHMENT_TYPES.register(modBus);
        ITEMS.register(modBus);
        CREATIVE_MODE_TABS.register(modBus);
        PARTICLES.register(modBus);
        ModEntities.ENTITIES.register(modBus);
        ModSounds.SOUND_EVENTS.register(modBus);

        modBus.addListener((EntityAttributeCreationEvent e) -> {
            e.put(ModEntities.TOTEBOT.get(), TotebotEntity.createAttributes().build());
            e.put(ModEntities.FARMBOT.get(), FarmbotEntity.createAttributes().build());
            e.put(ModEntities.HAYBOT.get(), HaybotEntity.createAttributes().build());
            e.put(ModEntities.TAPEBOT.get(), TapebotEntity.createAttributes().build());
            e.put(ModEntities.RED_TAPEBOT.get(), RedTapebotEntity.createAttributes().build());
        });
        modBus.addListener(this::addCreative);

        container.registerConfig(ModConfig.Type.SERVER, Config.SPEC);
    }

    private void addCreative(BuildCreativeModeTabContentsEvent event) {
        if (event.getTabKey() == CreativeModeTabs.SPAWN_EGGS) {
            event.accept(TOTEBOT_SPAWN_EGG);
            event.accept(HAYBOT_SPAWN_EGG);
            event.accept(FARMBOT_SPAWN_EGG);
            event.accept(TAPEBOT_SPAWN_EGG);
            event.accept(RED_TAPEBOT_SPAWN_EGG);
        }
    }
}