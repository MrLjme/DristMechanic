package com.dristmechanic.dristmechanic;

import com.dristmechanic.dristmechanic.client.ChemicalProjectileRenderer;
import com.dristmechanic.dristmechanic.client.FarmbotRenderer;
import com.dristmechanic.dristmechanic.client.FlashParticle;
import com.dristmechanic.dristmechanic.client.HaybotRenderer;
import com.dristmechanic.dristmechanic.client.RedTapeRenderer;
import com.dristmechanic.dristmechanic.client.RedTapebotRenderer;
import com.dristmechanic.dristmechanic.client.ScrapParticle;
import com.dristmechanic.dristmechanic.client.TapeRenderer;
import com.dristmechanic.dristmechanic.client.TapebotRenderer;
import com.dristmechanic.dristmechanic.client.TotebotRenderer;
import com.dristmechanic.dristmechanic.client.model.ChemicalProjectile;
import com.dristmechanic.dristmechanic.client.model.Modelfarmbot;
import com.dristmechanic.dristmechanic.client.model.Modelhaybot;
import com.dristmechanic.dristmechanic.client.model.Modelred_tapebot;
import com.dristmechanic.dristmechanic.client.model.Modeltape;
import com.dristmechanic.dristmechanic.client.model.Modeltapebot;
import com.dristmechanic.dristmechanic.init.ModEntities;
import net.minecraft.client.renderer.entity.NoopRenderer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.EntityRenderersEvent;
import net.neoforged.neoforge.client.event.RegisterParticleProvidersEvent;

@EventBusSubscriber(modid = Dristmechanic.MODID, value = Dist.CLIENT)
public class ClientModEvents {

    @SubscribeEvent
    public static void registerRenderers(EntityRenderersEvent.RegisterRenderers event) {
        event.registerEntityRenderer(ModEntities.TOTEBOT.get(), TotebotRenderer::new);
        event.registerEntityRenderer(ModEntities.FARMBOT.get(), FarmbotRenderer::new);
        event.registerEntityRenderer(ModEntities.HAYBOT.get(), HaybotRenderer::new);
        event.registerEntityRenderer(ModEntities.RED_TAPEBOT.get(), RedTapebotRenderer::new);
        event.registerEntityRenderer(ModEntities.TAPEBOT.get(), TapebotRenderer::new);
        event.registerEntityRenderer(ModEntities.TAPE.get(), TapeRenderer::new);
        event.registerEntityRenderer(ModEntities.RED_TAPE.get(), RedTapeRenderer::new);
        event.registerEntityRenderer(ModEntities.CHEMICAL_PROJECTILE.get(), ChemicalProjectileRenderer::new);
        // Облако пестицида рисуется партиклами (ChemicalProjectileRenderer.CloudEvents), как ванильное.
        event.registerEntityRenderer(ModEntities.CHEMICAL_CLOUD.get(), NoopRenderer::new);
    }

    @SubscribeEvent
    public static void registerLayerDefinitions(EntityRenderersEvent.RegisterLayerDefinitions event) {
        event.registerLayerDefinition(Modelfarmbot.LAYER_LOCATION, Modelfarmbot::createBodyLayer);
        event.registerLayerDefinition(Modelhaybot.LAYER_LOCATION, Modelhaybot::createBodyLayer);
        event.registerLayerDefinition(Modelred_tapebot.LAYER_LOCATION, Modelred_tapebot::createBodyLayer);
        event.registerLayerDefinition(Modeltapebot.LAYER_LOCATION, Modeltapebot::createBodyLayer);
        event.registerLayerDefinition(Modeltape.LAYER_LOCATION, Modeltape::createBodyLayer);
        event.registerLayerDefinition(ChemicalProjectile.LAYER_LOCATION, ChemicalProjectile::createBodyLayer);
    }

    @SubscribeEvent
    public static void registerParticles(RegisterParticleProvidersEvent event) {
        event.registerSpriteSet(Dristmechanic.FLASH.get(), spriteSet ->
                (options, level, x, y, z, xs, ys, zs) -> new FlashParticle(level, x, y, z, xs, ys, zs));
        event.registerSpecial(Dristmechanic.SCRAP.get(), new ScrapParticle.Factory());
    }
}