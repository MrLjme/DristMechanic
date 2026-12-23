package com.dristmechanic.dristmechanic.entity;

import com.dristmechanic.dristmechanic.init.ModSounds;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;
import software.bernie.geckolib.animatable.GeoEntity;
import software.bernie.geckolib.animatable.instance.AnimatableInstanceCache;
import software.bernie.geckolib.animation.AnimatableManager;
import software.bernie.geckolib.animation.AnimationController;
import software.bernie.geckolib.animation.RawAnimation;
import software.bernie.geckolib.util.GeckoLibUtil;

public class TotebotEntity extends AbstractBotEntity implements GeoEntity {

    private static final EntityDataAccessor<Boolean> ATTACKING =
            SynchedEntityData.defineId(TotebotEntity.class, EntityDataSerializers.BOOLEAN);

    private final AnimatableInstanceCache cache = GeckoLibUtil.createInstanceCache(this);
    private float smoothedSpeed;

    public TotebotEntity(EntityType<? extends Monster> type, Level level) {
        super(type, level, 0.25, 0.30);
    }

    public static AttributeSupplier.Builder createAttributes() {
        return Mob.createMobAttributes()
                .add(Attributes.MAX_HEALTH, 16.0)
                .add(Attributes.MOVEMENT_SPEED, 0.25)
                .add(Attributes.ATTACK_DAMAGE, 3.0)
                .add(Attributes.STEP_HEIGHT, 1.1)
                .add(Attributes.KNOCKBACK_RESISTANCE, 0.7)
                .add(Attributes.JUMP_STRENGTH, 0.0)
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

    @Override
    protected void defineSynchedData(SynchedEntityData.Builder builder) {
        super.defineSynchedData(builder);
        builder.define(ATTACKING, false);
    }

    @Override public void setAttackingState(boolean value) { this.entityData.set(ATTACKING, value); }
    @Override public boolean isAttackingState() { return this.entityData.get(ATTACKING); }

    @Override
    public void tick() {
        super.tick();
        double current = this.getDeltaMovement().horizontalDistance();
        double lerp = current > smoothedSpeed ? 0.5 : 0.85;
        smoothedSpeed = (float) Mth.lerp(lerp, smoothedSpeed, current);
    }

    @Override
    public void registerControllers(AnimatableManager.ControllerRegistrar controllers) {
        AnimationController<TotebotEntity> controller = new AnimationController<>(this, "main_controller", 2, event -> {
            if (this.isAttackingState()) {
                return event.setAndContinue(RawAnimation.begin().thenPlay("totebotattack"));
            }
            if (smoothedSpeed > 0.01) {
                if (this.isAggressive() || smoothedSpeed > 0.22) {
                    return event.setAndContinue(RawAnimation.begin().thenLoop("totebotrun"));
                }
                return event.setAndContinue(RawAnimation.begin().thenLoop("totebotwalk"));
            }
            return event.setAndContinue(RawAnimation.begin().thenLoop("totebotidle"));
        });
        controller.setAnimationSpeedHandler(e ->
                e.isAttackingState() ? 1.0 : Mth.clamp(0.75 + e.smoothedSpeed * 4.0, 0.75, 2.0));
        controllers.add(controller);
    }

    @Override public AnimatableInstanceCache getAnimatableInstanceCache() { return cache; }

    @Override protected @Nullable SoundEvent getAmbientSound() { return ModSounds.TOTEBOT_AMBIENT.get(); }
    @Override protected @Nullable SoundEvent getHurtSound(DamageSource s) { return ModSounds.TOTEBOT_HURT.get(); }
    @Override protected @Nullable SoundEvent getDeathSound() { return ModSounds.TOTEBOT_DEATH.get(); }
}