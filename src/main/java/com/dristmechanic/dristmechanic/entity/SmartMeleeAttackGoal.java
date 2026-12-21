package com.dristmechanic.dristmechanic.entity;

import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;

import java.util.EnumSet;

@SuppressWarnings("resource")
public class SmartMeleeAttackGoal extends Goal {

    protected final PathfinderMob mob;
    private final double speedModifier;
    private final boolean followingTargetEvenIfNotSeen;
    private int ticksUntilNextPathRecalculation;
    private long lastCanUseTime;
    private final double approachDistanceSq;
    private final double attackReachSq;
    private final double extendedReachSq;
    private final double attackAngleCos;
    private final int attackAnimationLength;
    private final int attackInterval;
    private int attackAnimationTicks = 0;
    private final int attackImpactFrame;
    private final boolean dropBlockItems;
    private final boolean shouldStopOnAttack;
    private final boolean canShootChemicals;
    private LivingEntity pendingTarget = null;
    private boolean isAttacking = false;
    private boolean hasCompletedOneCycle = false;
    private int pesticideDelay = -1;
    private int outOfRangeTicks = 0;

    public SmartMeleeAttackGoal(PathfinderMob mob, double speedModifier, boolean followingTargetEvenIfNotSeen,
                                int animationTicks, double approachDistance, double attackReach, double extendedReach,
                                double attackAngleDegrees, boolean dropBlockItems) {
        this(mob, speedModifier, followingTargetEvenIfNotSeen, animationTicks, approachDistance, attackReach,
                extendedReach, attackAngleDegrees, dropBlockItems, true, false);
    }

    public SmartMeleeAttackGoal(PathfinderMob mob, double speedModifier, boolean followingTargetEvenIfNotSeen,
                                int animationTicks, double approachDistance, double attackReach, double extendedReach,
                                double attackAngleDegrees, boolean dropBlockItems, boolean shouldStopOnAttack) {
        this(mob, speedModifier, followingTargetEvenIfNotSeen, animationTicks, approachDistance, attackReach,
                extendedReach, attackAngleDegrees, dropBlockItems, shouldStopOnAttack, false);
    }

    public SmartMeleeAttackGoal(PathfinderMob mob, double speedModifier, boolean followingTargetEvenIfNotSeen,
                                int animationTicks, double approachDistance, double attackReach, double extendedReach,
                                double attackAngleDegrees, boolean dropBlockItems, boolean shouldStopOnAttack, boolean canShootChemicals) {
        this.mob = mob;
        this.speedModifier = speedModifier;
        this.followingTargetEvenIfNotSeen = followingTargetEvenIfNotSeen;
        this.approachDistanceSq = approachDistance * approachDistance;
        this.attackReachSq = attackReach * attackReach;
        this.extendedReachSq = extendedReach * extendedReach;
        this.attackAngleCos = Math.cos(Math.toRadians(attackAngleDegrees));
        this.dropBlockItems = dropBlockItems;
        this.shouldStopOnAttack = shouldStopOnAttack;
        this.canShootChemicals = canShootChemicals;
        this.attackAnimationLength = animationTicks;
        this.attackInterval = animationTicks;
        if (mob instanceof AnimatedAttacker attacker) {
            this.attackImpactFrame = attacker.getAttackImpactFrame();
        } else {
            this.attackImpactFrame = animationTicks / 2;
        }
        this.setFlags(EnumSet.of(Goal.Flag.MOVE, Goal.Flag.LOOK));
    }

    @Override
    public boolean canUse() {
        LivingEntity target = this.mob.getTarget();
        if (target != null && target.isAlive()) {
            return true;
        }
        return isAttacking;
    }

    @Override
    public boolean canContinueToUse() {
        if (isAttacking) return true;
        if (this.mob instanceof AnimatedAttacker aa && aa.getBreakingBlock() != null) return true;
        if (this.canShootChemicals && this.pesticideDelay > 0) return true;
        return canUse();
    }

    @Override
    public void start() {
        LivingEntity target = this.mob.getTarget();
        if (target != null) {
            // FIX: moveTo(Entity) включает трекинг цели и точность 0 в BotNavigation
            this.mob.getNavigation().moveTo(target, this.speedModifier);
        }
        this.mob.setAggressive(true);
        this.ticksUntilNextPathRecalculation = 0;
        this.attackAnimationTicks = 0;
        this.isAttacking = false;
        this.hasCompletedOneCycle = false;
        this.pendingTarget = null;
        this.pesticideDelay = -1;
        this.outOfRangeTicks = 0;
    }

    @Override
    public void stop() {
        this.mob.setAggressive(false);
        this.mob.getNavigation().stop();
        if (isAttacking && this.mob instanceof AnimatedAttacker attacker) {
            attacker.setAttackingState(false);
            this.isAttacking = false;
        }
        if (this.mob instanceof AnimatedAttacker aa) {
            if (aa.getBreakingBlock() != null) {
                aa.setBreakingBlock(null);
                aa.setAttackingState(false);
            }
            aa.resetStuckDetection();
        }
        this.hasCompletedOneCycle = false;
        this.attackAnimationTicks = 0;
        this.pendingTarget = null;
        this.pesticideDelay = -1;
        this.outOfRangeTicks = 0;
    }

    @Override
    public boolean requiresUpdateEveryTick() { return true; }

    private boolean isOnCooldown() {
        long gameTime = this.mob.level().getGameTime();
        return gameTime - this.lastCanUseTime < (long) this.attackInterval;
    }

    private boolean isInAttackAngle(LivingEntity target) {
        float bodyYaw = this.mob.yBodyRot;
        float rad = bodyYaw * ((float)Math.PI / 180.0F);
        Vec3 bodyVector = new Vec3((double)(-Mth.sin(rad)), 0.0D, (double)Mth.cos(rad));
        Vec3 toTarget = target.position().subtract(this.mob.position());
        Vec3 horizontalToTarget = new Vec3(toTarget.x, 0.0D, toTarget.z);
        if (horizontalToTarget.lengthSqr() > 0.01D) {
            horizontalToTarget = horizontalToTarget.normalize();
            return bodyVector.dot(horizontalToTarget) >= this.attackAngleCos;
        }
        return true;
    }

    private void recalculatePath(LivingEntity target) {
        double distSqr = this.mob.distanceToSqr(target);
        this.ticksUntilNextPathRecalculation = Math.max(this.ticksUntilNextPathRecalculation - 1, 0);

        if (distSqr > this.approachDistanceSq) {
            if (this.ticksUntilNextPathRecalculation <= 0) {
                this.ticksUntilNextPathRecalculation = 4 + this.mob.getRandom().nextInt(7);
                if (distSqr > 1024.0D) this.ticksUntilNextPathRecalculation += 10;
                else if (distSqr > 256.0D) this.ticksUntilNextPathRecalculation += 5;

                // FIX: трекинг цели вместо статичной точки
                if (!this.mob.getNavigation().moveTo(target, this.speedModifier)) {
                    this.ticksUntilNextPathRecalculation += 15;
                }
            } else if (this.mob.getNavigation().isDone()) {
                this.mob.getNavigation().moveTo(target, this.speedModifier);
            }
        }
    }

    @Override
    public void tick() {
        LivingEntity target = this.mob.getTarget();

        if (this.mob instanceof AnimatedAttacker aa && aa.getBreakingBlock() != null) {
            return;
        }

        if (isAttacking) {
            if (this.shouldStopOnAttack) {
                this.mob.getNavigation().stop();
            } else {
                if (target != null && target.isAlive()) {
                    recalculatePath(target);
                }
            }

            boolean shouldStop = false;
            if (target == null || !target.isAlive()) {
                shouldStop = true;
            } else {
                double distSqr = this.mob.distanceToSqr(target);
                if (distSqr > this.extendedReachSq || !isInAttackAngle(target)) {
                    shouldStop = true;
                }
            }

            if (target != null) {
                this.mob.getLookControl().setLookAt(target, 30.0F, 30.0F);
            }

            this.attackAnimationTicks++;

            // FIX: после короткого импульса в конце цикла снова включаем анимацию,
            // чтобы каждый следующий удар проигрывался с начала (GeckoLib thenPlay не рестартит сам)
            if (this.mob instanceof AnimatedAttacker aa && !aa.isAttackingState()) {
                aa.setAttackingState(true);
            }

            if (this.attackAnimationTicks == this.attackImpactFrame) {
                if (!isOnCooldown()) {
                    if (this.pendingTarget != null && this.pendingTarget.isAlive()) {
                        double distSqr = this.mob.distanceToSqr(this.pendingTarget);
                        if (distSqr <= this.extendedReachSq && isInAttackAngle(this.pendingTarget)) {
                            this.mob.doHurtTarget(this.pendingTarget);
                        }
                    }
                    this.lastCanUseTime = this.mob.level().getGameTime();
                }
            }

            if (this.attackAnimationTicks >= this.attackAnimationLength) {
                this.attackAnimationTicks = 0;
                this.hasCompletedOneCycle = true;
                // FIX: гасим флаг на 1 тик, если продолжаем серию ударов -> анимация рестартует
                if (!shouldStop && this.mob instanceof AnimatedAttacker attacker) {
                    attacker.setAttackingState(false);
                }
            }

            if (shouldStop && this.hasCompletedOneCycle && this.attackAnimationTicks == 0) {
                isAttacking = false;
                if (this.mob instanceof AnimatedAttacker attacker) {
                    attacker.setAttackingState(false);
                }
                this.pendingTarget = null;
            }

            return;
        }

        if (target != null && target.isAlive()) {
            this.mob.getLookControl().setLookAt(target, 30.0F, 30.0F);

            double distSqr = this.mob.distanceToSqr(target);
            boolean canReachTarget = false;
            Path path = this.mob.getNavigation().getPath();
            if (path != null && path.getNodeCount() > 0) {
                Node endNode = path.getEndNode();
                if (endNode != null) {
                    if (endNode.asBlockPos().distSqr(target.blockPosition()) <= 4.0D) {
                        canReachTarget = true;
                    }
                }
            }

            if (this.canShootChemicals && !canReachTarget) {
                outOfRangeTicks++;
            } else if (this.canShootChemicals) {
                outOfRangeTicks = 0;
            }

            if (this.canShootChemicals && outOfRangeTicks > 40 && pesticideDelay < 0 && !isOnCooldown()) {
                pesticideDelay = 60;
            }

            if (this.canShootChemicals && pesticideDelay > 0) {
                pesticideDelay--;
                if (pesticideDelay == 20 && !this.mob.level().isClientSide) {
                    ChemicalProjectileEntity projectile = new ChemicalProjectileEntity(this.mob, this.mob.level());
                    projectile.setPos(this.mob.getX(), this.mob.getY() + 1.5D, this.mob.getZ());

                    double dx = target.getX() - this.mob.getX();
                    double dy = target.getY() + target.getBbHeight() / 2.0 - (this.mob.getY() + 1.5D);
                    double dz = target.getZ() - this.mob.getZ();
                    double R = Math.sqrt(dx * dx + dz * dz);

                    double gravity = 0.04D;
                    double angle = Math.PI / 3.0;
                    double tanAngle = Math.tan(angle);
                    double denom = R * tanAngle - dy;

                    double vx, vy, vz;
                    if (denom > 0.1D) {
                        double vHorizontal = Math.sqrt((gravity * R * R) / (2.0D * denom));
                        double dragCompensation = 1.2D;
                        vx = vHorizontal * (dx / R) * dragCompensation;
                        vz = vHorizontal * (dz / R) * dragCompensation;
                        vy = vHorizontal * tanAngle * dragCompensation;
                    } else {
                        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        double speed = 1.2D;
                        vx = (dx / dist) * speed;
                        vy = (dy / dist) * speed;
                        vz = (dz / dist) * speed;
                    }

                    projectile.setDeltaMovement(vx, vy, vz);
                    this.mob.level().addFreshEntity(projectile);
                    this.lastCanUseTime = this.mob.level().getGameTime();
                }
                return;
            }

            if (this.canShootChemicals && pesticideDelay == 0) {
                pesticideDelay = -1;
                outOfRangeTicks = 0;
            }

            recalculatePath(target);

            if (distSqr <= this.attackReachSq && isInAttackAngle(target)) {
                if (!isOnCooldown()) {
                    isAttacking = true;
                    if (this.shouldStopOnAttack) {
                        this.mob.getNavigation().stop();
                    }
                    this.pendingTarget = target;
                    if (this.mob instanceof AnimatedAttacker attacker) {
                        attacker.setAttackingState(true);
                    }
                    this.attackAnimationTicks = 0;
                    this.hasCompletedOneCycle = false;
                    return;
                }
            }

            Vec3 targetCenter = target.position().add(0, target.getBbHeight() / 2.0, 0);
            if (this.mob instanceof AnimatedAttacker aa) {
                aa.tickStuckDetection(this.mob, targetCenter, this.dropBlockItems);
            }
        } else {
            this.mob.getNavigation().stop();
        }
    }
}