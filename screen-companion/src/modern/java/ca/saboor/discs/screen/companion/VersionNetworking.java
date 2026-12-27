package ca.saboor.discs.screen.companion;

import net.fabricmc.fabric.api.client.networking.v1.ServerboundPlayChannelEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;

final class VersionNetworking {
    static void register() {
        PayloadTypeRegistry.clientboundPlay().register(ScreenPayload.FRAME, ScreenPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(ScreenMetadataPayload.TYPE, ScreenMetadataPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(ClearPayload.TYPE, ClearPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(HelloPayload.TYPE, HelloPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(ClockPayload.TYPE, ClockPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(ClockPayload.TYPE, ClockPayload.CODEC);
        ServerboundPlayChannelEvents.REGISTER.register((handler, sender, client, channels) -> ScreensClient.channelsRegistered(channels));
    }
}
