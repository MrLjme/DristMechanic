package com.dristmechanic.dristmechanic.entity;

import com.dristmechanic.dristmechanic.init.ModSounds;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.RangedAttackGoal;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.monster.RangedAttackMob;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

public class RedTapebotEntity extends AbstractBotEntity implements RangedAttackMob {

    public RedTapebotEntity(EntityType<? extends Monster> type, Level level) {
        super(type, level, 0.30, 0.30);
    }

    public static AttributeSupplier.Builder createAttributes() {
        return Mob.createMobAttributes()
                .add(Attributes.MAX_HEALTH, 12.0)
                .add(Attributes.MOVEMENT_SPEED, 0.30)
                .add(Attributes.FOLLOW_RANGE, 32.0);
    }

    @Override
    protected void addCombatGoals() {
        this.goalSelector.addGoal(1, new RangedAttackGoal(this, 1.0, 30, 16.0F));
        this.goalSelector.addGoal(2, new MoveToRaidCenterGoal(this, 1.0));
    }

    @Override
    public void performRangedAttack(LivingEntity target, float velocity) {
        RedTapeEntity.shoot(this, target);
        this.level().playSound(null, getX(), getY(), getZ(),
                ModSounds.TAPEBOT_SHOOT.get(), SoundSource.HOSTILE, 1.0F, 1.0F);
    }

    @Override protected @Nullable SoundEvent getAmbientSound() { return ModSounds.TAPEBOT_AMBIENT.get(); }
    @Override protected @Nullable SoundEvent getHurtSound(DamageSource s) { return ModSounds.TAPEBOT_HURT.get(); }
    @Override protected @Nullable SoundEvent getDeathSound() { return ModSounds.TAPEBOT_DEATH.get(); }
}