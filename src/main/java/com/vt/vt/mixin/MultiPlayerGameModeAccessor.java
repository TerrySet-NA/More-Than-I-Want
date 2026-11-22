package com.vt.vt.mixin;

import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(MultiPlayerGameMode.class)
public interface MultiPlayerGameModeAccessor {

    @Accessor("destroyBlockPos")
    void vt$setDestroyBlockPos(BlockPos pos);

    @Accessor("destroyProgress")
    void vt$setDestroyProgress(float progress);

    @Accessor("destroyTicks")
    void vt$setDestroyTicks(float ticks);

    @Accessor("destroyDelay")
    void vt$setDestroyDelay(int delay);

    @Accessor("isDestroying")
    void vt$setIsDestroying(boolean destroying);
}