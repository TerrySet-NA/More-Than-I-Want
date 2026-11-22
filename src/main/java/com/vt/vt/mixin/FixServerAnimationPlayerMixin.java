package com.vt.vt.mixin;

import net.minecraft.world.entity.Entity;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.reflect.Method;

@Pseudo
@Mixin(targets = "net.unusual.block_factorys_bosses.geckolib.ServerAnimationPlayer", remap = false)
public abstract class FixServerAnimationPlayerMixin {

    @Shadow
    public abstract Entity getEntity();

    /**
     * 攔截骨骼座標計算：
     * 若骨骼不存在或找不到時，回傳實體自身座標 (Vector3f)，避免 requireNonNull 拋出 NPE
     */
    @Inject(
        method = "getBoneWorldPosition",
        at = @At("HEAD"),
        cancellable = true
    )
    private void vt$safeGetBoneWorldPosition(String boneName, CallbackInfoReturnable<Vector3f> cir) {
        Entity entity = this.getEntity();
        Vector3f fallbackPos = entity != null 
                ? new Vector3f((float) entity.getX(), (float) entity.getY(), (float) entity.getZ())
                : new Vector3f(0.0f, 0.0f, 0.0f);

        if (boneName == null || boneName.isEmpty()) {
            cir.setReturnValue(fallbackPos);
            return;
        }

        try {
            Method getBoneMethod = this.getClass().getMethod("getBone", String.class);
            Object bone = null;
            try {
                bone = getBoneMethod.invoke(this, boneName);
            } catch (Exception ignored) {
                // 原版 getBone 內部 requireNonNull 拋出的 NPE 在此被吞除
            }

            if (bone == null) {
                cir.setReturnValue(fallbackPos);
            }
        } catch (Throwable t) {
            cir.setReturnValue(fallbackPos);
        }
    }
}