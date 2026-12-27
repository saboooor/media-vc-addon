package ca.saboor.discs.screen.companion;

import ca.saboor.discs.screen.companion.ScreensClient.Texture;
import com.mojang.blaze3d.platform.NativeImage;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Shared networking, decoding and per-screen lifetime across Minecraft renderers. */
public abstract class ScreenPlayback implements ClientModInitializer {
    private static final FrameAssembler assembler = new FrameAssembler();
    private static final Map<Integer, Integer> anchors = new HashMap<>();
    private static final Map<Integer, Integer> tileIndices = new HashMap<>();
    private static final Set<Integer> renderedScreens = new HashSet<>();
    private static final int LIMIT = FrameAssembler.LIMIT;
    private static final ScreenSlots slots = new ScreenSlots(LIMIT);
    private static boolean needsMetadata = true;
    private static final Map<Integer, Texture> textures = new LinkedHashMap<>(16, .75f, true);
    private static final ConcurrentMap<Integer, ScreenDecoder> streams = new ConcurrentHashMap<>();
    private static final PresentationQueue<ScreenDecoder.Decoded> presentation = new PresentationQueue<>();
    private static final ExecutorService decoder = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "vcb-screen-decoder"); t.setDaemon(true); return t;
    });
    private static final AtomicBoolean decoding = new AtomicBoolean();
    private static int ticks;
    private static net.minecraft.client.multiplayer.ClientLevel level;

    @Override public void onInitializeClient() {
        VersionNetworking.register();
        if (VoicePlayback.ENABLED && net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("plasmovoice")) {
            try { PlasmoMonitor.load(); }
            catch (LinkageError | RuntimeException e) {
                VoicePlayback.LOG.warn("Plasmo Voice timing unavailable", e);
            }
        }
        ClientPlayNetworking.registerGlobalReceiver(ClockPayload.TYPE, (payload, context) -> {
            if (payload.bytes().length == 4) flush(java.nio.ByteBuffer.wrap(payload.bytes()).getInt());
            else if (payload.bytes().length >= 32) {
                int anchor = java.nio.ByteBuffer.wrap(payload.bytes()).getInt();
                if (assembler.known(anchor) && admit(anchor)) VoicePlayback.receive(payload.bytes());
            }
        });
        ClientPlayNetworking.registerGlobalReceiver(ScreenMetadataPayload.TYPE, (payload, context) -> assembler.metadata(payload.bytes()));
        ClientPlayNetworking.registerGlobalReceiver(ScreenPayload.FRAME, (payload, context) -> accept(payload.bytes()));
        ClientPlayNetworking.registerGlobalReceiver(ClearPayload.TYPE, (payload, context) -> {
            int id = payload.mapId();
            int anchor = anchors.getOrDefault(id, id);
            retire(anchor);
            assembler.clear(anchor);
        });
        // Fabric can report a closed channel from Netty. Only the client thread owns the textures.
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> {
            var connection = client.getConnection();
            if (connection == null || connection == handler) reset();
        }));
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> reset());
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.level != level) { reset(); level = client.level; }
            if (level == null) return;
            // Announce RGB before the level-ready signal so the first picture needn't
            // travel as vanilla tiles. Retry periodically for plugin reloads.
            boolean refresh = helloDue();
            if (refresh && ClientPlayNetworking.canSend(HelloPayload.TYPE)) {
                ClientPlayNetworking.send(new HelloPayload());
            }
            if ((needsMetadata || refresh) && ClientPlayNetworking.canSend(ClockPayload.TYPE)) {
                if (VoicePlayback.installed) {
                    ClientPlayNetworking.send(new ClockPayload(new byte[] {1}));
                    ClientPlayNetworking.send(new ClockPayload(new byte[] {2}));
                }
                if (needsMetadata) ClientPlayNetworking.send(new ClockPayload(new byte[] {3}));
                needsMetadata = false;
            }
        });
    }

    // Check on the first world tick, then every five seconds in case the plugin reloaded.
    static boolean helloDue() { return ticks++ % 100 == 0; }

    // Bukkit can advertise its channels after login. Wait for the client tick before sending.
    static void channelsRegistered(List<Identifier> channels) {
        if (channels.contains(HelloPayload.TYPE.id())) { ticks = 0; needsMetadata = true; }
    }

    /** Called on the render thread before drawing, independently of the 20 Hz game tick. */
    public static void uploadReadyFrames() {
        renderedScreens.clear();
        var client = Minecraft.getInstance();
        if (client.level != level) { reset(); level = client.level; }
        long now = System.nanoTime();
        for (var entry : streams.entrySet()) {
            int id = entry.getKey();
            var stream = entry.getValue();
            var due = stream.buffer.poll(now);
            if (due != null) decode(stream, due);
            byte[] report = stream.buffer.report(id, now);
            if (report != null && client.getConnection() != null && ClientPlayNetworking.canSend(ClockPayload.TYPE))
                ClientPlayNetworking.send(new ClockPayload(report));
            var frame = stream.take();
            if (frame != null) stream.buffer.decoded(frame.timing(), now);
            var ready = presentation.present(id, frame, frame == null ? null : frame.timing(),
                    frame == null ? 0 : frame.pixels().length * Integer.BYTES, now);
            if (ready != null) upload(id, ready);
        }
    }

    private static void accept(byte[] bytes) {
        FrameAssembler.Frame frame = assembler.accept(bytes);
        if (frame == null) return;
        int id = frame.anchor();
        if (!admit(id)) return;
        var stream = streams.get(id);
        if (stream == null || stream.codec != frame.codec()) {
            presentation.clear(id);
            stream = new ScreenDecoder(frame.codec());
            streams.put(id, stream);
        }
        if (!stream.buffer.offer(frame, System.nanoTime())) decode(stream, frame);
    }

    private static boolean admit(int anchor) {
        return slots.admit(anchor, System.nanoTime(), ScreenPlayback::retire);
    }

    private static void retire(int anchor) {
        slots.remove(anchor);
        flush(anchor);
        release(anchor);
        VoicePlayback.clear(anchor);
    }

    private static void flush(int anchor) {
        streams.remove(anchor);
        assembler.discardPartial(anchor);
        presentation.clear(anchor);
    }

    private static void decode(ScreenDecoder stream, FrameAssembler.Frame frame) {
        stream.offer(frame);
        scheduleDecode();
    }

    private static void scheduleDecode() {
        if (!decoding.compareAndSet(false, true)) return;
        decoder.execute(() -> {
            try {
                boolean work;
                do {
                    work = false;
                    for (var stream : streams.values()) work |= stream.decodeNext();
                } while (work);
            } finally {
                decoding.set(false);
                // Catch arrivals between the final poll and releasing the worker.
                for (var stream : streams.values()) if (stream.hasPending()) {
                    scheduleDecode();
                    break;
                }
            }
        });
    }

    private static void upload(int id, ScreenDecoder.Decoded frame) {
        int width = frame.width(), height = frame.height();
        if (width > 8192 || height > 8192) return;
        Texture texture = textures.get(id);
        if (texture != null) {
            NativeImage image = texture.pixels();
            if (texture.columns() == frame.columns() && texture.rows() == frame.rows()
                    && image != null && image.getWidth() == width && image.getHeight() == height
                    && Arrays.equals(texture.maps(), frame.maps())) {
                writePixels(image, frame.pixels());
                texture.upload();
                return;
            }
            release(id);
        }
        if (textures.size() >= LIMIT) release(textures.keySet().iterator().next());
        Identifier name = Identifier.fromNamespaceAndPath("vcb_screens", "screen/" + id);
        NativeImage image = new NativeImage(width, height, false);
        try {
            // Both Minecraft texture constructors upload the supplied image immediately.
            writePixels(image, frame.pixels());
            texture = Texture.create(name, image, frame.columns(), frame.rows(), frame.maps().clone());
        } catch (RuntimeException | Error failure) {
            image.close();
            throw failure;
        }
        textures.put(id, texture);
        for (int i = 0; i < frame.maps().length; i++) {
            anchors.put(frame.maps()[i], id);
            tileIndices.put(frame.maps()[i], i);
        }
    }

    static void writePixels(NativeImage image, int[] pixels) {
        int width = image.getWidth(), height = image.getHeight();
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                image.setPixel(x, y, pixels[y * width + x] | 0xff000000);
            }
        }
    }

    public static Texture surface(int mapId) {
        Integer anchor = anchors.get(mapId);
        return anchor == null ? null : textures.get(anchor);
    }
    public static boolean isAnchor(int mapId) { return Objects.equals(anchors.get(mapId), mapId); }
    /** Claims rendering of a screen for the current render pass and returns the tile index, or -1 if already drawn. */
    public static int claimRender(int mapId) {
        Integer anchor = anchors.get(mapId);
        if (anchor == null || !renderedScreens.add(anchor)) return -1;
        return tileIndices.getOrDefault(mapId, 0);
    }
    private static void release(int id) {
        Texture old = textures.remove(id);
        if (old != null) {
            for (int map : old.maps()) {
                anchors.remove(map, id);
                tileIndices.remove(map);
            }
            renderedScreens.remove(id);
            old.close();
        }
    }
    private static void reset() {
        VoicePlayback.reset(); presentation.reset(); slots.clear(); streams.clear();
        assembler.reset(); renderedScreens.clear();
        needsMetadata = true;
        for (int id : new ArrayList<>(textures.keySet())) release(id);
        ticks = 0; level = null;
    }
}
