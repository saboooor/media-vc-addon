package ca.saboor.discs.screen.companion;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

public record ClockPayload(byte[] bytes) implements CustomPacketPayload {
    public static final Type<ClockPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("vcb", "screen_clock"));
    public static final StreamCodec<RegistryFriendlyByteBuf, ClockPayload> CODEC = new StreamCodec<>() {
        @Override public ClockPayload decode(RegistryFriendlyByteBuf buf) {
            if (buf.readableBytes() > 84)
                throw new IllegalArgumentException("Oversized screen timing");
            byte[] bytes = new byte[buf.readableBytes()];
            buf.readBytes(bytes);
            return new ClockPayload(bytes);
        }
        @Override public void encode(RegistryFriendlyByteBuf buf, ClockPayload payload) {
            buf.writeBytes(payload.bytes);
        }
    };
    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
