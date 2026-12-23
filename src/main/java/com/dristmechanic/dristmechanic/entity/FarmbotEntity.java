package com.dristmechanic.dristmechanic.entity;

import com.dristmechanic.dristmechanic.init.ModSounds;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

public class FarmbotEntity extends AbstractBotEntity {

    public FarmbotEntity(EntityType<? extends Monster> type, Level level) {
        super(type, level, 0.25, 0.30);
    }

    public static AttributeSupplier.Builder createAttributes() {
        return Mob.createMobAttributes()
                .add(Attributes.MAX_HEALTH, 80.0)
                .add(Attributes.ARMOR, 6.0)
                .add(Attributes.MOVEMENT_SPEED, 0.25)
                .add(Attributes.ATTACK_DAMAGE, 8.0)
                .add(Attributes.STEP_HEIGHT, 1.1)
                .add(Attributes.KNOCKBACK_RESISTANCE, 0.8)
                .add(Attributes.FOLLOW_RANGE, 32.0);
    }

    @Override
    protected void addCombatGoals() {
        this.goalSelector.addGoal(1, new SmartMeleeAttackGoal(this, 1.0, true,
                getAttackAnimationLength(), 0.0, 2.4, 3.4, 90, true, false, true));
        this.goalSelector.addGoal(2, new MoveToRaidCenterGoal(this, 1.0));
        this.goalSelector.addGoal(3, new RemoveCropGoal(this, 1.0, 2));
    }

    @Override
    protected PathNavigation createNavigation(Level level) {
        return new BotNavigation(this, level);
    }

    @Override
    public boolean hurt(DamageSource source, float amount) {
        // Фермобот неуязвим к прямым атакам живых существ (ближний бой) — как в оригинале.
        if (source.isDirect() && source.getEntity() instanceof LivingEntity) return false;
        return super.hurt(source, amount);
    }

    @Override
    public void die(DamageSource source) {
        if (!this.level().isClientSide) {
            scrapBurst(15, 1.0, 2.0, 1.0, 0.35);
            this.level().explode(this, getX(), getY(0.5), getZ(), 2.0F, Level.ExplosionInteraction.NONE);
        }
        super.die(source);
    }

    @Override protected @Nullable SoundEvent getAmbientSound() { return ModSounds.FARMBO_AMBIENT.get(); }
    @Override protected @Nullable SoundEvent getHurtSound(DamageSource s) { return ModSounds.FARMBO_HURT.get(); }
    @Override protected @Nullable SoundEvent getDeathSound() { return ModSounds.FARMBO_DEATH.get(); }
}