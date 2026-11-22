package com.vt.vt.network;

import com.vt.vt.VTMod;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

public record PacketInterruptMining() implements CustomPacketPayload {

    public static final CustomPacketPayload.Type<PacketInterruptMining> TYPE =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(VTMod.MODID, "interrupt_mining"));

    public static final StreamCodec<ByteBuf, PacketInterruptMining> STREAM_CODEC =
            StreamCodec.unit(new PacketInterruptMining());

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}