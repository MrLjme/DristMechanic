package com.dristmechanic.dristmechanic.handler;

import com.dristmechanic.dristmechanic.Config;
import com.dristmechanic.dristmechanic.Dristmechanic;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FarmBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.level.block.CropGrowEvent;

@EventBusSubscriber(modid = Dristmechanic.MODID)
public class CropGrowthHandler {

    @SubscribeEvent
    public static void onCropGrowPre(CropGrowEvent.Pre event) {
        if (!Config.CROPS_REQUIRE_WATER.get() || event.getLevel().isClientSide()) return;
        BlockPos pos = event.getPos();
        BlockState below = event.getLevel().getBlockState(pos.below());
        if (below.is(Blocks.FARMLAND) && below.getValue(FarmBlock.MOISTURE) == 0) {
            event.setResult(CropGrowEvent.Pre.Result.DO_NOT_GROW);
        }
    }
}