package com.dristmechanic.dristmechanic.client;

import com.dristmechanic.dristmechanic.Dristmechanic;
import com.dristmechanic.dristmechanic.client.model.ChemicalProjectile;
import com.dristmechanic.dristmechanic.entity.ChemicalCloudEntity;
import com.dristmechanic.dristmechanic.entity.ChemicalProjectileEntity;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.math.Axis;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

import java.util.ArrayList;
import java.util.List;

public class ChemicalProjectileRenderer extends EntityRenderer<ChemicalProjectileEntity> {

    private static final ResourceLocation TEXTURE =
            ResourceLocation.fromNamespaceAndPath(Dristmechanic.MODID, "textures/entity/chemical_projectile.png");

    private final ChemicalProjectile<ChemicalProjectileEntity> model;

    public ChemicalProjectileRenderer(EntityRendererProvider.Context context) {
        super(context);
        this.model = new ChemicalProjectile<>(context.bakeLayer(ChemicalProjectile.LAYER_LOCATION));
    }

    @Override
    public ResourceLocation getTextureLocation(ChemicalProjectileEntity entity) { return TEXTURE; }

    @Override
    public void render(ChemicalProjectileEntity entity, float entityYaw, float partialTicks,
                       PoseStack poseStack, MultiBufferSource buffer, int packedLight) {
        poseStack.pushPose();
        float rot = entity.tickCount + partialTicks;
        poseStack.mulPose(Axis.YP.rotationDegrees(rot * 15.0F));
        poseStack.mulPose(Axis.XP.rotationDegrees(rot * 8.0F));
        this.model.renderToBuffer(poseStack, buffer.getBuffer(RenderType.entityTranslucent(TEXTURE)),
                packedLight, OverlayTexture.NO_OVERLAY, 0xFFFFFFFF);
        poseStack.popPose();
        super.render(entity, entityYaw, partialTicks, poseStack, buffer, packedLight);
    }

    /** Volumetric-рендер столба пестицида. Только клиент; фильтрует НАШ тип облака (ванильные зельевые не трогаем). */
    @EventBusSubscriber(modid = Dristmechanic.MODID, value = Dist.CLIENT)
    public static class CloudEvents {

        private static final RenderType POSITION_COLOR = RenderType.create(
                "chemical_cloud_color",
                DefaultVertexFormat.POSITION_COLOR,
                VertexFormat.Mode.QUADS,
                256, false, false,
                RenderType.CompositeState.builder()
                        .setShaderState(RenderStateShard.POSITION_COLOR_SHADER)
                        .setTransparencyState(RenderStateShard.TRANSLUCENT_TRANSPARENCY)
                        .setCullState(RenderStateShard.NO_CULL)
                        .setDepthTestState(RenderStateShard.LEQUAL_DEPTH_TEST)
                        .setWriteMaskState(RenderStateShard.COLOR_WRITE)
                        .setLightmapState(RenderStateShard.NO_LIGHTMAP)
                        .createCompositeState(false));

        private static final List<VolumetricParticle> PARTICLES = new ArrayList<>();

        @SubscribeEvent
        public static void onClientTick(ClientTickEvent.Post event) {
            for (int i = PARTICLES.size() - 1; i >= 0; i--) {
                VolumetricParticle p = PARTICLES.get(i);
                p.tick();
                if (p.life <= 0) {
                    PARTICLES.set(i, PARTICLES.get(PARTICLES.size() - 1));
                    PARTICLES.remove(PARTICLES.size() - 1);
                }
            }
            ClientLevel level = Minecraft.getInstance().level;
            if (level == null) return;
            for (Entity entity : level.entitiesForRendering()) {
                if (entity instanceof ChemicalCloudEntity cloud && cloud.isAlive()
                        && cloud.getDuration() > 50 && cloud.getRadius() > 0.1F
                        && level.random.nextFloat() < 0.2F) {
                    float radius = cloud.getRadius();
                    for (int i = 0; i < 8; i++) {
                        double theta = 2 * Math.PI * level.random.nextDouble();
                        double phi = Math.acos(2 * level.random.nextDouble() - 1);
                        double r = radius * Math.cbrt(level.random.nextDouble());
                        double xo = r * Math.sin(phi) * Math.cos(theta);
                        double yo = r * Math.sin(phi) * Math.sin(theta) * (5.0 / 7.0);
                        double zo = r * Math.cos(phi);
                        PARTICLES.add(new VolumetricParticle(cloud.getX() + xo, cloud.getY() + yo, cloud.getZ() + zo, level.random));
                    }
                }
            }
        }

        @SubscribeEvent
        public static void onRenderLevelStage(RenderLevelStageEvent event) {
            if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES) return;
            Minecraft mc = Minecraft.getInstance();
            if (mc.level == null || PARTICLES.isEmpty()) return;

            PoseStack poseStack = event.getPoseStack();
            Camera camera = event.getCamera();
            MultiBufferSource.BufferSource bufferSource = mc.renderBuffers().bufferSource();
            VertexConsumer buffer = bufferSource.getBuffer(POSITION_COLOR);
            Vec3 camPos = camera.getPosition();
            float partialTick = event.getPartialTick().getGameTimeDeltaPartialTick(false);

            PARTICLES.sort((a, b) -> Double.compare(
                    distSq(b, camPos), distSq(a, camPos)));

            poseStack.pushPose();
            for (VolumetricParticle p : PARTICLES) {
                poseStack.pushPose();
                double rx = p.prevX + (p.x - p.prevX) * partialTick;
                double ry = p.prevY + (p.y - p.prevY) * partialTick;
                double rz = p.prevZ + (p.z - p.prevZ) * partialTick;
                poseStack.translate(rx - camPos.x, ry - camPos.y, rz - camPos.z);

                float life = p.prevLife + (p.life - p.prevLife) * partialTick;
                float scale = p.scale * (1.0F + (float) Math.sin(life * 0.3) * 0.2F);
                poseStack.scale(scale, scale, scale);
                poseStack.translate(-0.5, -0.5, -0.5);
                poseStack.mulPose(Axis.XP.rotationDegrees(p.prevRotX + (p.rotX - p.prevRotX) * partialTick));
                poseStack.mulPose(Axis.YP.rotationDegrees(p.prevRotY + (p.rotY - p.prevRotY) * partialTick));
                poseStack.mulPose(Axis.ZP.rotationDegrees(p.prevRotZ + (p.rotZ - p.prevRotZ) * partialTick));

                float alpha = 0.5F;
                if (life > p.maxLife - 10) alpha *= (p.maxLife - life) / 10.0F;
                else if (life < 10) alpha *= life / 10.0F;

                renderCube(poseStack, buffer, 0.988F, 0.165F, 1.0F, alpha);
                poseStack.popPose();
            }
            bufferSource.endBatch(POSITION_COLOR);
            poseStack.popPose();
        }

        private static double distSq(VolumetricParticle p, Vec3 cam) {
            double dx = p.x - cam.x, dy = p.y - cam.y, dz = p.z - cam.z;
            return dx * dx + dy * dy + dz * dz;
        }

        private static void renderCube(PoseStack poseStack, VertexConsumer buffer, float r, float g, float b, float a) {
            PoseStack.Pose pose = poseStack.last();
            vertex(buffer, pose, 0, 0, 0, r, g, b, a, 0, -1, 0);
            vertex(buffer, pose, 1, 0, 0, r, g, b, a, 0, -1, 0);
            vertex(buffer, pose, 1, 0, 1, r, g, b, a, 0, -1, 0);
            vertex(buffer, pose, 0, 0, 1, r, g, b, a, 0, -1, 0);
            vertex(buffer, pose, 0, 1, 1, r, g, b, a, 0, 1, 0);
            vertex(buffer, pose, 1, 1, 1, r, g, b, a, 0, 1, 0);
            vertex(buffer, pose, 1, 1, 0, r, g, b, a, 0, 1, 0);
            vertex(buffer, pose, 0, 1, 0, r, g, b, a, 0, 1, 0);
            vertex(buffer, pose, 0, 0, 0, r, g, b, a, 0, 0, -1);
            vertex(buffer, pose, 0, 1, 0, r, g, b, a, 0, 0, -1);
            vertex(buffer, pose, 1, 1, 0, r, g, b, a, 0, 0, -1);
            vertex(buffer, pose, 1, 0, 0, r, g, b, a, 0, 0, -1);
            vertex(buffer, pose, 1, 0, 1, r, g, b, a, 0, 0, 1);
            vertex(buffer, pose, 1, 1, 1, r, g, b, a, 0, 0, 1);
            vertex(buffer, pose, 0, 1, 1, r, g, b, a, 0, 0, 1);
            vertex(buffer, pose, 0, 0, 1, r, g, b, a, 0, 0, 1);
            vertex(buffer, pose, 0, 0, 1, r, g, b, a, -1, 0, 0);
            vertex(buffer, pose, 0, 1, 1, r, g, b, a, -1, 0, 0);
            vertex(buffer, pose, 0, 1, 0, r, g, b, a, -1, 0, 0);
            vertex(buffer, pose, 0, 0, 0, r, g, b, a, -1, 0, 0);
            vertex(buffer, pose, 1, 0, 0, r, g, b, a, 1, 0, 0);
            vertex(buffer, pose, 1, 1, 0, r, g, b, a, 1, 0, 0);
            vertex(buffer, pose, 1, 1, 1, r, g, b, a, 1, 0, 0);
            vertex(buffer, pose, 1, 0, 1, r, g, b, a, 1, 0, 0);
        }

        private static void vertex(VertexConsumer buffer, PoseStack.Pose pose, float x, float y, float z,
                                   float r, float g, float b, float a, float nx, float ny, float nz) {
            buffer.addVertex(pose, x, y, z).setColor(r, g, b, a).setNormal(pose, nx, ny, nz);
        }

        private static class VolumetricParticle {
            double x, y, z, prevX, prevY, prevZ;
            int life, prevLife, maxLife;
            float rotX, rotY, rotZ, prevRotX, prevRotY, prevRotZ, scale;

            VolumetricParticle(double x, double y, double z, RandomSource random) {
                this.x = x; this.y = y; this.z = z;
                this.prevX = x; this.prevY = y; this.prevZ = z;
                this.maxLife = 45 + random.nextInt(15);
                this.life = this.maxLife;
                this.prevLife = this.life;
                this.rotX = random.nextFloat() * 360;
                this.rotY = random.nextFloat() * 360;
                this.rotZ = random.nextFloat() * 360;
                this.prevRotX = rotX; this.prevRotY = rotY; this.prevRotZ = rotZ;
                this.scale = 1.2F + random.nextFloat() * 1.5F;
            }

            void tick() {
                prevX = x; prevY = y; prevZ = z;
                prevLife = life;
                prevRotX = rotX; prevRotY = rotY; prevRotZ = rotZ;
                y += 0.02;
                life--;
                rotY += 5;
            }
        }
    }
}