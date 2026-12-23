package com.dristmechanic.dristmechanic.entity;

import com.dristmechanic.dristmechanic.handler.CropScanningHandler;
import com.dristmechanic.dristmechanic.handler.FarmManager;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.level.ChunkPos;

import java.util.EnumSet;

/** Бот ломает культуры своей фермы. Список культур берётся из конфига (работает и с модовыми культурами). */
public class RemoveCropGoal extends Goal {

    private final PathfinderMob mob;
    private final double speedModifier;
    private final int radius;
    private final int attackImpactFrame;
    private final int animationLength;

    private int ticksAnimating;
    private boolean isAnimating;
    private BlockPos targetPos;
    private int nextStartTick;
    private int stuckCheckTicks;

    public RemoveCropGoal(PathfinderMob mob, double speedModifier, int radius) {
        this.mob = mob;
        this.speedModifier = speedModifier;
        this.radius = radius;
        this.setFlags(EnumSet.of(Flag.MOVE, Flag.LOOK));
        if (mob instanceof AnimatedAttacker a) {
            this.attackImpactFrame = a.getAttackImpactFrame();
            this.animationLength = a.getAttackAnimationLength();
        } else {
            this.attackImpactFrame = 9;
            this.animationLength = 20;
        }
    }

    private boolean isCrop(BlockPos pos) {
        return CropScanningHandler.getCropValue(this.mob.level().getBlockState(pos)) > 0;
    }

    private FarmManager.FarmData findFarm() {
        if (!(this.mob.level() instanceof ServerLevel level)) return null;
        CompoundTag data = this.mob.getPersistentData();
        if (!data.contains(AbstractBotEntity.TAG_FARM_CHUNK)) return null;
        return FarmManager.getData(level).getFarmByMainChunk(new ChunkPos(data.getLong(AbstractBotEntity.TAG_FARM_CHUNK)));
    }

    @Override
    public boolean canUse() {
        if (this.nextStartTick > 0) {
            --this.nextStartTick;
            return false;
        }
        FarmManager.FarmData farm = findFarm();
        if (farm == null) {
            this.nextStartTick = 40;
            return false;
        }
        BlockPos nearest = null;
        double best = Double.MAX_VALUE;
        BlockPos mobPos = this.mob.blockPosition();
        for (BlockPos crop : farm.getSpentCrops()) {
            double d = mobPos.distSqr(crop);
            if (d < best) { best = d; nearest = crop; }
        }
        for (BlockPos crop : farm.getRawCrops()) {
            double d = mobPos.distSqr(crop);
            if (d < best) { best = d; nearest = crop; }
        }
        if (nearest != null) {
            this.targetPos = nearest;
            this.stuckCheckTicks = 0;
            return true;
        }
        this.nextStartTick = 20;
        return false;
    }

    @Override
    public boolean canContinueToUse() {
        if (this.targetPos == null || !isCrop(this.targetPos)) return false;
        double distSq = this.mob.distanceToSqr(targetPos.getX() + 0.5, targetPos.getY() + 0.5, targetPos.getZ() + 0.5);
        if (distSq <= 4.0 && this.isAnimating) {
            this.stuckCheckTicks = 0;
            return true;
        }
        if (this.mob.getNavigation().isDone() && distSq > 4.0) {
            if (++this.stuckCheckTicks > 40) return false;
        } else {
            this.stuckCheckTicks = 0;
        }
        return true;
    }

    @Override
    public void start() {
        ticksAnimating = 0;
        isAnimating = false;
        this.mob.setAggressive(true);
        if (this.mob instanceof AnimatedAttacker a) a.resetStuckDetection();
        navigateToTarget();
    }

    private void navigateToTarget() {
        if (this.targetPos != null) {
            this.mob.getNavigation().moveTo(targetPos.getX() + 0.5, targetPos.getY(), targetPos.getZ() + 0.5, speedModifier);
        }
    }

    @Override
    public void stop() {
        ticksAnimating = 0;
        targetPos = null;
        this.mob.setAggressive(false);
        this.mob.getNavigation().stop();
        nextStartTick = 0;
        stuckCheckTicks = 0;
        if (this.mob instanceof AnimatedAttacker a) {
            a.resetStuckDetection();
            if (a.getBreakingBlock() != null) {
                a.setBreakingBlock(null);
                a.setAttackingState(false);
            }
        }
        if (isAnimating && this.mob instanceof AnimatedAttacker a) {
            a.setAttackingState(false);
            isAnimating = false;
        }
    }

    @Override
    public void tick() {
        if (this.targetPos == null) return;
        double distSq = this.mob.distanceToSqr(targetPos.getX() + 0.5, targetPos.getY() + 0.5, targetPos.getZ() + 0.5);
        if (distSq <= 4.0 && this.mob.getNavigation().isDone()) {
            this.mob.getNavigation().stop();
            this.mob.getLookControl().setLookAt(targetPos.getX() + 0.5, targetPos.getY() + 0.5, targetPos.getZ() + 0.5, 10.0F, 30.0F);
            if (!isAnimating && this.mob instanceof AnimatedAttacker a) {
                a.setAttackingState(true);
                isAnimating = true;
            }
            if (isAnimating) {
                ticksAnimating++;
                if (ticksAnimating == this.attackImpactFrame) destroyCrops(this.targetPos);
                if (ticksAnimating >= this.animationLength) {
                    if (this.mob instanceof AnimatedAttacker a) a.setAttackingState(false);
                    isAnimating = false;
                    ticksAnimating = 0;
                }
            }
        } else {
            if (this.mob.tickCount % 20 == 0) navigateToTarget();
            if (isAnimating && this.mob instanceof AnimatedAttacker a) {
                a.setAttackingState(false);
                isAnimating = false;
                ticksAnimating = 0;
            }
        }
    }

    private void destroyCrops(BlockPos center) {
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx * dx + dy * dy + dz * dz <= radius * radius) {
                        BlockPos pos = center.offset(dx, dy, dz);
                        if (isCrop(pos)) this.mob.level().destroyBlock(pos, false, this.mob);
                    }
                }
            }
        }
    }
}