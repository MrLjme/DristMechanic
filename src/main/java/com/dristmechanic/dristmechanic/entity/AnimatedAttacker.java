package com.dristmechanic.dristmechanic.entity;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.phys.Vec3;

/** Мост анимации. Ломание и застревание теперь делает BotNavigation; тут только состояние/анимация. */
public interface AnimatedAttacker {
    void setAttackingState(boolean attacking);
    boolean isAttackingState();
    int getAttackAnimationLength();
    int getAttackImpactFrame();

    int getStuckTicks(); void setStuckTicks(int ticks);
    Vec3 getLastPos(); void setLastPos(Vec3 pos);
    int getAttackTicks(); void setAttackTicks(int ticks);
    BlockPos getBreakingBlock(); void setBreakingBlock(BlockPos pos);

    default void startBreakingBlock(PathfinderMob mob, BlockPos pos) {
        setBreakingBlock(pos); setAttackTicks(0); setAttackingState(true);
    }
    /** Пассивно: реальное копание тикает BotNavigation. */
    default boolean tickBreakingBlock(PathfinderMob mob, boolean dropItems) { return getBreakingBlock() != null; }
    /** No-op: застревание обрабатывает навигация. */
    default boolean tickStuckDetection(PathfinderMob mob, Vec3 target, boolean dropItems) { return false; }
    default void resetStuckDetection() { setStuckTicks(0); setLastPos(null); }
}