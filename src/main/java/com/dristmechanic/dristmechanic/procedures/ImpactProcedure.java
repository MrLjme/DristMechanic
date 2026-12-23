package com.dristmechanic.dristmechanic.procedures;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;

/** Скотч может выбить мягкий блок. Управляется геймрулом mobGriefing. */
public class ImpactProcedure {
    public static void execute(LevelAccessor world, double x, double y, double z) {
        if (!(world instanceof ServerLevel level)) return;
        if (!level.getGameRules().getBoolean(GameRules.RULE_MOBGRIEFING)) return;

        BlockPos pos = BlockPos.containing(x, y, z);
        float hardness = level.getBlockState(pos).getDestroySpeed(level, pos);
        if (hardness > -0.1 && hardness < 30) {
            int chance = Mth.nextInt(level.getRandom(), 0, 100);
            int threshold = (int) (100 / (1 + hardness * 2.5));
            if (chance < threshold) {
                level.getServer().execute(() -> {
                    Block.dropResources(level.getBlockState(pos), level, pos, null);
                    level.destroyBlock(pos, false);
                });
            }
        }
    }
}