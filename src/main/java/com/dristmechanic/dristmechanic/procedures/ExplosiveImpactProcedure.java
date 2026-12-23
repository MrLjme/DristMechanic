package com.dristmechanic.dristmechanic.procedures;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;

/** Взрыв красного скотча: сила 1.5 (было 3.0 = крипер каждую секунду), атрибуция стрелку. */
public class ExplosiveImpactProcedure {
    public static void execute(LevelAccessor world, double x, double y, double z, Entity projectile) {
        if (projectile == null || !(world instanceof Level level) || level.isClientSide) return;
        Entity source = projectile instanceof Projectile p && p.getOwner() instanceof LivingEntity owner
                ? owner : projectile;
        level.explode(source, x, y, z, 1.5F, Level.ExplosionInteraction.MOB);
        projectile.discard();
    }
}