package com.vt.vt.network;

import com.vt.vt.VTMod;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.BlockPos;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.List;

public record PacketChainFeedback(BlockPos originPos, List<BlockPos> blocks, int stateId) implements CustomPacketPayload {

    public static final CustomPacketPayload.Type<PacketChainFeedback> TYPE =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(VTMod.MODID, "chain_feedback"));

    public static final StreamCodec<ByteBuf, PacketChainFeedback> STREAM_CODEC = StreamCodec.composite(
            BlockPos.STREAM_CODEC, PacketChainFeedback::originPos,
            BlockPos.STREAM_CODEC.apply(ByteBufCodecs.list()), PacketChainFeedback::blocks,
            ByteBufCodecs.VAR_INT, PacketChainFeedback::stateId,
            PacketChainFeedback::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}