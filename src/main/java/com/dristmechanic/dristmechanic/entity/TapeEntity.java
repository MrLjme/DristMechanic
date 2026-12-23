package com.dristmechanic.dristmechanic.entity;

import com.dristmechanic.dristmechanic.init.ModEntities;
import com.dristmechanic.dristmechanic.init.ModSounds;
import com.dristmechanic.dristmechanic.procedures.ImpactProcedure;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.entity.projectile.ItemSupplier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;

public class TapeEntity extends AbstractArrow implements ItemSupplier {

    private int knockback;

    public TapeEntity(EntityType<? extends TapeEntity> type, Level level) {
        super(type, level);
        this.pickup = Pickup.DISALLOWED;
    }

    public TapeEntity(EntityType<? extends TapeEntity> type, LivingEntity shooter, Level level) {
        super(type, shooter, level, ItemStack.EMPTY, null);
        this.pickup = Pickup.DISALLOWED;
    }

    @Override protected ItemStack getDefaultPickupItem() { return ItemStack.EMPTY; }
    @Override @OnlyIn(Dist.CLIENT) public ItemStack getItem() { return ItemStack.EMPTY; }

    @Override
    protected void doPostHurtEffects(LivingEntity entity) {
        super.doPostHurtEffects(entity);
        entity.setArrowCount(entity.getArrowCount() - 1);
    }

    public void setKnockback(int knockback) { this.knockback = knockback; }

    @Override
    protected void doKnockback(LivingEntity target, DamageSource source) {
        if (knockback > 0) {
            double resist = Math.max(0.0, 1.0 - target.getAttributeValue(Attributes.KNOCKBACK_RESISTANCE));
            Vec3 push = this.getDeltaMovement().multiply(1.0, 0.0, 1.0).normalize().scale(knockback * 0.6 * resist);
            if (push.lengthSqr() > 0.0) target.push(push.x, 0.1, push.z);
        } else {
            super.doKnockback(target, source);
        }
    }

    @Override
    protected void onHitEntity(EntityHitResult hit) {
        super.onHitEntity(hit);
        if (!this.level().isClientSide) {
            this.level().playSound(null, hit.getEntity().getX(), hit.getEntity().getY(), hit.getEntity().getZ(),
                    ModSounds.TAPE_HIT.get(), SoundSource.HOSTILE, 1.0F, 1.0F);
            ImpactProcedure.execute(this.level(), hit.getEntity().getX(), hit.getEntity().getY(), hit.getEntity().getZ());
        }
    }

    @Override
    protected void onHitBlock(BlockHitResult hit) {
        super.onHitBlock(hit);
        if (!this.level().isClientSide) {
            this.level().playSound(null, hit.getBlockPos().getX(), hit.getBlockPos().getY(), hit.getBlockPos().getZ(),
                    ModSounds.TAPE_HIT.get(), SoundSource.HOSTILE, 1.0F, 1.0F);
            ImpactProcedure.execute(this.level(), hit.getBlockPos().getX(), hit.getBlockPos().getY(), hit.getBlockPos().getZ());
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (this.inGround) this.discard();
    }

    /** Разброс 6 — как у скелета на normal; урон 2 (было 3 при разбросе 12). */
    public static void shoot(LivingEntity shooter, LivingEntity target) {
        TapeEntity arrow = new TapeEntity(ModEntities.TAPE.get(), shooter, shooter.level());
        double dx = target.getX() - shooter.getX();
        double dy = target.getY() + target.getEyeHeight() - 1.1;
        double dz = target.getZ() - shooter.getZ();
        arrow.shoot(dx, dy - arrow.getY() + Math.hypot(dx, dz) * 0.2, dz, 2.0F, 6.0F);
        arrow.setSilent(true);
        arrow.setCritArrow(false);
        arrow.setBaseDamage(2.0);
        arrow.setKnockback(1);
        shooter.level().addFreshEntity(arrow);
    }
}