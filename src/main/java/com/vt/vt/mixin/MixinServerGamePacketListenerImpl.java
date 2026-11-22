package com.vt.vt.mixin;

import com.vt.vt.server.MotionBatchManager;
import com.vt.vt.server.PacketThrottleManager;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class MixinServerGamePacketListenerImpl {

    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;)V", at = @At("HEAD"), cancellable = true)
    private void vt$throttlePackets(Packet<?> packet, CallbackInfo ci) {
        if (!PacketThrottleManager.ENABLED) return;

        if (!((Object) this instanceof ServerGamePacketListenerImpl gameListener)) {
            return;
        }

        int playerId = gameListener.player.getId();

        // 1. 受傷動作 (byte 2 / 33) 節流
        if (packet instanceof ClientboundEntityEventPacket entityEventPacket) {
            byte eventId = entityEventPacket.getEventId();
            if (eventId == 2 || eventId == 33) {
                int entityId = entityEventPacket.getEntity(gameListener.player.level()).getId();
                if (!PacketThrottleManager.shouldSendAnimation(playerId, entityId)) {
                    ci.cancel();
                    return;
                }
            }
        }

        // 2. 受傷音效節流
        if (packet instanceof ClientboundSoundPacket soundPacket) {
            String soundPath = soundPacket.getSound().value().getLocation().getPath();
            if (soundPath.contains("hurt")) {
                if (!PacketThrottleManager.shouldSendSound(playerId, soundPacket.getX(), soundPacket.getY(), soundPacket.getZ())) {
                    ci.cancel();
                    return;
                }
            }
        }

        // 3. 擊退與推力整合：攔截發給該玩家自己的運動封包，改為 Tick 末結算唯一單包
        if (packet instanceof ClientboundSetEntityMotionPacket motionPacket) {
            if (motionPacket.getId() == playerId) {
                Vec3 serverMovement = gameListener.player.getDeltaMovement();
                MotionBatchManager.recordPendingMotion(gameListener.player, serverMovement);
                ci.cancel();
            }
        }
    }
}