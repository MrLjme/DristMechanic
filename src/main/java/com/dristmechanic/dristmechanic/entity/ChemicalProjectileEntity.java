package com.dristmechanic.dristmechanic.entity;

import com.dristmechanic.dristmechanic.init.ModEntities;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import org.joml.Vector3f;

import java.util.List;
import java.util.Optional;

/** Снаряд пестицида фермобота. Весь рендер облака — в client/ChemicalProjectileRenderer. */
public class ChemicalProjectileEntity extends AbstractArrow {

    public ChemicalProjectileEntity(EntityType<? extends ChemicalProjectileEntity> type, Level level) {
        super(type, level);
        this.pickup = Pickup.DISALLOWED;
    }

    public ChemicalProjectileEntity(LivingEntity shooter, Level level) {
        super(ModEntities.CHEMICAL_PROJECTILE.get(), shooter, level, ItemStack.EMPTY, null);
        this.pickup = Pickup.DISALLOWED;
    }

    @Override protected ItemStack getDefaultPickupItem() { return ItemStack.EMPTY; }

    /** Гравитация совпадает с баллистикой SmartMeleeAttackGoal (0.04). */
    @Override protected double getDefaultGravity() { return 0.04; }

    @Override
    protected void onHitEntity(EntityHitResult result) {
        if (!this.level().isClientSide) {
            spawnChemicalCloud();
            this.discard();
        }
    }

    @Override
    protected void onHitBlock(BlockHitResult result) {
        if (!this.level().isClientSide) {
            spawnChemicalCloud();
            this.discard();
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (this.tickCount > 100) {
            if (!this.level().isClientSide) spawnChemicalCloud();
            this.discard();
        }
    }

    private void spawnChemicalCloud() {
        ChemicalCloudEntity cloud = new ChemicalCloudEntity(ModEntities.CHEMICAL_CLOUD.get(), this.level());
        cloud.setPos(this.getX(), this.getY(), this.getZ());
        if (this.getOwner() instanceof LivingEntity owner) cloud.setOwner(owner);
        cloud.setRadius(3.5F);
        cloud.setDuration(100);
        cloud.setWaitTime(0);
        cloud.setRadiusPerTick((cloud.getRadius() - cloud.getRadiusOnUse()) / cloud.getDuration());
        // Невидимая ванильная пыль: визуал облака рисует клиентский volumetric-рендер.
        cloud.setParticle(new DustParticleOptions(new Vector3f(0f, 0f, 0f), 0.0F));
        cloud.setPotionContents(new PotionContents(Optional.empty(), Optional.empty(),
                List.of(new MobEffectInstance(MobEffects.HARM, 1, 0))));
        this.level().addFreshEntity(cloud);
    }
}