package com.vt.vt.server;

import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Map;

public class MotionBatchManager {

    private static final Map<ServerPlayer, Vec3> PENDING_FINAL_MOTIONS = new HashMap<>();

    public static void recordPendingMotion(ServerPlayer player, Vec3 deltaMovement) {
        PENDING_FINAL_MOTIONS.put(player, deltaMovement);
    }

    public static void flushMotions() {
        if (!PENDING_FINAL_MOTIONS.isEmpty()) {
            for (Map.Entry<ServerPlayer, Vec3> entry : PENDING_FINAL_MOTIONS.entrySet()) {
                ServerPlayer player = entry.getKey();
                Vec3 finalMotion = entry.getValue();

                if (player.connection != null && !player.hasDisconnected()) {
                    player.connection.send(new ClientboundSetEntityMotionPacket(player.getId(), finalMotion));
                }
            }
            PENDING_FINAL_MOTIONS.clear();
        }
    }
}