package ca.saboor.discs.screen.companion;

import org.lwjgl.openal.AL11;
import su.plo.voice.api.addon.AddonInitializer;
import su.plo.voice.api.addon.AddonLoaderScope;
import su.plo.voice.api.addon.annotation.Addon;
import su.plo.voice.api.client.PlasmoVoiceClient;
import su.plo.voice.api.client.event.audio.device.source.AlSourceBufferQueuedEvent;
import su.plo.voice.api.client.event.audio.source.AudioSourceWriteEvent;
import su.plo.voice.api.event.EventSubscribe;

@Addon(id = "vcb-screens", name = "Voice Bridge Screens", scope = AddonLoaderScope.CLIENT,
        version = "1.0.0", authors = {"saboooor"})
public final class PlasmoMonitor implements AddonInitializer {
    private volatile boolean disabled;

    static void load() { PlasmoVoiceClient.getAddonsLoader().load(new PlasmoMonitor()); }

    @Override public void onAddonInitialize() {
        VoicePlayback.installed = true;
        VoicePlayback.LOG.info("Monitoring Plasmo Voice jukebox playback");
    }

    @EventSubscribe
    public void onWrite(AudioSourceWriteEvent event) {
        if (disabled) return;
        try {
            var channel = event.getSource();
            var source = VoicePlayback.find(channel.getSourceInfo().getId());
            if (source == null || channel.getEffectiveVolume() <= 0) return;
            source.device = channel.getSource();
            source.write(event.getSequenceNumber(), System.nanoTime());
        } catch (RuntimeException | LinkageError e) { disable(e); }
    }

    @EventSubscribe
    public void onQueued(AlSourceBufferQueuedEvent event) {
        if (disabled) return;
        try {
            var device = event.getSource();
            var source = VoicePlayback.device(device);
            if (source == null) return;
            source.queued(device.getInt(AL11.AL_BUFFERS_QUEUED), device.getInt(AL11.AL_SAMPLE_OFFSET),
                    device.getInt(AL11.AL_SOURCE_STATE) == AL11.AL_PLAYING, System.nanoTime());
        } catch (RuntimeException | LinkageError e) { disable(e); }
    }

    private void disable(Throwable e) {
        disabled = true;
        VoicePlayback.LOG.warn("Plasmo Voice timing unavailable, using server pacing", e);
    }
}
