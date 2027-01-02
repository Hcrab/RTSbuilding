package com.rtsbuilding.rtsbuilding.server.loadout;

import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 挖掘规则定义工具类，判断方块所需的挖掘等级。
 */
public final class RtsMiningRules {
    private RtsMiningRules() {
    }

    public static int requiredLevel(BlockState state) {
        if (state.is(BlockTags.NEEDS_DIAMOND_TOOL)) {
            return 3;
        }
        if (state.is(BlockTags.NEEDS_IRON_TOOL)) {
            return 2;
        }
        if (state.is(BlockTags.NEEDS_STONE_TOOL)) {
            return 1;
        }
        if (state.is(BlockTags.MINEABLE_WITH_PICKAXE)) {
            return 1;
        }
        return 0;
    }
}
