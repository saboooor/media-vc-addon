package ca.saboor.discs.screen.companion;

import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.events.ClientReceiveSoundEvent;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.OpenALSoundEvent;
import java.lang.reflect.Field;
import org.lwjgl.openal.AL11;

/** Loaded only by the optional Simple Voice Chat entrypoint. */
public final class SimpleVoiceMonitor implements VoicechatPlugin {
    private volatile Field sequence;
    private volatile boolean disabled;

    @Override public String getPluginId() { return "vcb_screens"; }

    @Override public void registerEvents(EventRegistration events) {
        if (!VoicePlayback.ENABLED) return;
        events.registerEvent(ClientReceiveSoundEvent.LocationalSound.class, this::onWrite);
        events.registerEvent(OpenALSoundEvent.Post.class, this::onQueued);
        VoicePlayback.installed = true;
        VoicePlayback.LOG.info("Monitoring Simple Voice Chat jukebox playback");
    }

    private void onWrite(ClientReceiveSoundEvent.LocationalSound event) {
        if (disabled) return;
        var source = VoicePlayback.find(event.getId());
        if (source == null || event.getRawAudio().length == 0) return;
        // SVC 2.6 runs the receive event on the channel thread. Its public event
        // omits the packet sequence. Counting callbacks would break for late joins.
        var channel = Thread.currentThread();
        try {
            var field = sequence;
            if (field == null) {
                if (!channel.getClass().getName().equals("de.maxhenkel.voicechat.voice.client.AudioChannel")) return;
                field = channel.getClass().getDeclaredField("lastSequenceNumber");
                field.setAccessible(true);
                sequence = field;
            }
            if (field.getDeclaringClass().isInstance(channel)) source.write(field.getLong(channel), System.nanoTime());
        } catch (ReflectiveOperationException | RuntimeException e) {
            disable(e);
        }
    }

    private void onQueued(OpenALSoundEvent.Post event) {
        if (disabled || !"discs".equals(event.getCategory())) return;
        var source = VoicePlayback.find(event.getChannelId());
        if (source == null) return;
        try {
            int id = event.getSource();
            source.queued(AL11.alGetSourcei(id, AL11.AL_BUFFERS_QUEUED), AL11.alGetSourcei(id, AL11.AL_SAMPLE_OFFSET),
                    AL11.alGetSourcei(id, AL11.AL_SOURCE_STATE) == AL11.AL_PLAYING, System.nanoTime());
        } catch (RuntimeException | LinkageError e) { disable(e); }
    }

    private void disable(Throwable e) {
        disabled = true;
        VoicePlayback.LOG.warn("Simple Voice Chat timing unavailable, using server pacing", e);
    }
}
