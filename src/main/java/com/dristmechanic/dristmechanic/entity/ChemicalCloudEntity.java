package com.dristmechanic.dristmechanic.entity;

import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;

/** Высокий столб пестицида. Registered-тип (переживает перезагрузку чанка). */
public class ChemicalCloudEntity extends AreaEffectCloud {

    public ChemicalCloudEntity(EntityType<? extends ChemicalCloudEntity> type, Level level) {
        super(type, level);
    }

    @Override
    public EntityDimensions getDimensions(Pose pose) {
        return EntityDimensions.scalable(this.getRadius() * 2.0F, 5.0F);
    }

    @Override
    public void refreshDimensions() {
        super.refreshDimensions();
        float r = this.getRadius();
        this.setBoundingBox(new AABB(getX() - r, getY() - 2.5, getZ() - r, getX() + r, getY() + 2.5, getZ() + r));
    }
}