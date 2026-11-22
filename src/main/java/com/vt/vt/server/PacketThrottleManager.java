package com.vt.vt.server;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;

public class PacketThrottleManager {

    public static boolean ENABLED = true;

    private static final LongSet SENT_ANIMATIONS = new LongOpenHashSet();
    private static final LongSet SENT_SOUND_POSITIONS = new LongOpenHashSet();

    public static boolean shouldSendAnimation(int playerId, int entityId) {
        long key = (((long) playerId) << 32) | (entityId & 0xFFFFFFFFL);
        return SENT_ANIMATIONS.add(key);
    }

    public static boolean shouldSendSound(int playerId, double x, double y, double z) {
        int bx = (int) Math.floor(x);
        int by = (int) Math.floor(y);
        int bz = (int) Math.floor(z);
        int posHash = (bx * 31 + by) * 31 + bz;

        long key = (((long) playerId) << 32) | (posHash & 0xFFFFFFFFL);
        return SENT_SOUND_POSITIONS.add(key);
    }

    public static void onTickEnd() {
        if (!SENT_ANIMATIONS.isEmpty()) SENT_ANIMATIONS.clear();
        if (!SENT_SOUND_POSITIONS.isEmpty()) SENT_SOUND_POSITIONS.clear();
    }
}