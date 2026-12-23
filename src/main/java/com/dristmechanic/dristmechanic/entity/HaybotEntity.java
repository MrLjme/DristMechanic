package com.dristmechanic.dristmechanic.entity;

import com.dristmechanic.dristmechanic.init.ModSounds;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

public class HaybotEntity extends AbstractBotEntity {

    public HaybotEntity(EntityType<? extends Monster> type, Level level) {
        super(type, level, 0.25, 0.30);
    }

    public static AttributeSupplier.Builder createAttributes() {
        return Mob.createMobAttributes()
                .add(Attributes.MAX_HEALTH, 24.0)
                .add(Attributes.MOVEMENT_SPEED, 0.25)
                .add(Attributes.ATTACK_DAMAGE, 5.0)
                .add(Attributes.STEP_HEIGHT, 1.1)
                .add(Attributes.KNOCKBACK_RESISTANCE, 0.7)
                .add(Attributes.FOLLOW_RANGE, 16.0);
    }

    @Override
    protected void addCombatGoals() {
        this.goalSelector.addGoal(1, new SmartMeleeAttackGoal(this, 1.0, true,
                getAttackAnimationLength(), 0.0, 1.4, 2.7, 90, true));
        this.goalSelector.addGoal(2, new MoveToRaidCenterGoal(this, 1.0));
        this.goalSelector.addGoal(3, new RemoveCropGoal(this, 1.0, 1));
    }

    @Override
    protected PathNavigation createNavigation(Level level) {
        return new BotNavigation(this, level);
    }

    @Override protected @Nullable SoundEvent getAmbientSound() { return ModSounds.HAYBOT_AMBIENT.get(); }
    @Override protected @Nullable SoundEvent getHurtSound(DamageSource s) { return ModSounds.HAYBOT_HURT.get(); }
    @Override protected @Nullable SoundEvent getDeathSound() { return ModSounds.HAYBOT_DEATH.get(); }
}