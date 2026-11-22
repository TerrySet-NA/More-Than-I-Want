package com.vt.vt.mixin;

import com.vt.vt.server.MotionBatchManager;
import com.vt.vt.server.PacketThrottleManager;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

@Mixin(MinecraftServer.class)
public class MixinMinecraftServer {

    @Inject(method = "tickChildren", at = @At("TAIL"))
    private void vt$onTickEnd(BooleanSupplier hasTimeLeft, CallbackInfo ci) {
        // 1. 發送受擊退玩家的「最終單一推力封包」
        MotionBatchManager.flushMotions();

        // 2. 清理受傷動畫與音效計數標記
        PacketThrottleManager.onTickEnd();
    }
}