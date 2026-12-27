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

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Shared networking, decoding and per-screen lifetime across Minecraft renderers. */
public abstract class ScreenPlayback implements ClientModInitializer {
    private record Encoded(long session, long revision, byte[] jpeg, int columns, int rows, int[] maps, FrameAssembler.Frame video) {}
    private record Decoded(long session, long revision, int[] pixels, int width, int height, int columns, int rows, int[] maps) {}
    private static final FrameAssembler assembler = new FrameAssembler();
    private static final Map<Integer, Integer> anchors = new HashMap<>();
    private static final Map<Integer, Integer> tileIndices = new HashMap<>();
    private static final Set<Integer> renderedScreens = new HashSet<>();
    private static final int LIMIT = FrameAssembler.LIMIT;
    private static final Map<Integer, Texture> textures = new LinkedHashMap<>(16, .75f, true);
    private static final Map<Integer, Long> revisions = new HashMap<>();
    private static final ConcurrentMap<Integer, Encoded> pending = new ConcurrentHashMap<>();
    private static final ConcurrentMap<Integer, H264VideoDecoder> videos = new ConcurrentHashMap<>();
    private static final ConcurrentMap<Integer, Encoded> videoSessions = new ConcurrentHashMap<>();
    private static final ConcurrentMap<Integer, Decoded> decoded = new ConcurrentHashMap<>();
    private static final ExecutorService decoder = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "vcb-screen-decoder"); t.setDaemon(true); return t;
    });
    private static final AtomicBoolean decoding = new AtomicBoolean();
    private static long session, revision;
    private static int ticks;
    private static net.minecraft.client.multiplayer.ClientLevel level;

    @Override public void onInitializeClient() {
        VersionNetworking.register();
        ClientPlayNetworking.registerGlobalReceiver(ScreenMetadataPayload.TYPE, (payload, context) -> assembler.metadata(payload.bytes()));
        ClientPlayNetworking.registerGlobalReceiver(ScreenPayload.FRAME, (payload, context) -> accept(payload.bytes()));
        ClientPlayNetworking.registerGlobalReceiver(ClearPayload.TYPE, (payload, context) -> {
            int id = payload.mapId();
            int anchor = anchors.getOrDefault(id, id);
            revisions.remove(anchor); pending.remove(anchor); videos.remove(anchor); videoSessions.remove(anchor); decoded.remove(anchor); assembler.clear(anchor); release(anchor);
        });
        // Fabric can report a closed channel from Netty. Only the client thread owns the textures.
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> {
            var connection = client.getConnection();
            if (connection == null || connection == handler) reset();
        }));
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> reset());
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.level != level) { reset(); level = client.level; }
            if (level != null && helloDue() && ClientPlayNetworking.canSend(HelloPayload.TYPE)) {
                ClientPlayNetworking.send(new HelloPayload());
            }
        });
    }

    // Check on the first world tick, then every five seconds in case the plugin reloaded.
    static boolean helloDue() { return ticks++ % 100 == 0; }

    // Bukkit can advertise its channels after login. Wait for the client tick before sending.
    static void channelsRegistered(List<Identifier> channels) {
        if (channels.contains(HelloPayload.TYPE.id())) ticks = 0;
    }

    /** Called on the render thread before drawing, independently of the 20 Hz game tick. */
    public static void uploadReadyFrames() {
        renderedScreens.clear();
        var client = Minecraft.getInstance();
        if (client.level != level) { reset(); level = client.level; }
        int uploaded = 0;
        for (int id : decoded.keySet()) {
            Decoded frame = decoded.remove(id);
            if (frame != null && frame.session == session && Objects.equals(revisions.get(id), frame.revision)) upload(id, frame);
            if (++uploaded == LIMIT) break;
        }
    }

    private static void accept(byte[] bytes) {
        FrameAssembler.Frame frame = assembler.accept(bytes);
        if (frame == null) return;
        int id = frame.anchor();
        if (!revisions.containsKey(id) && revisions.size() >= LIMIT) return;
        long next = revisions.computeIfAbsent(id, key -> ++revision);
        var encoded = new Encoded(session, next, frame.jpeg(), frame.columns(), frame.rows(), frame.maps(), frame);
        if (frame.codec() == 1) {
            pending.remove(id);
            videoSessions.put(id, encoded);
            videos.computeIfAbsent(id, key -> new H264VideoDecoder()).offer(frame);
        } else {
            videos.remove(id); videoSessions.remove(id);
            pending.put(id, encoded);
        }
        scheduleDecode();
    }

    private static void scheduleDecode() {
        if (!decoding.compareAndSet(false, true)) return;
        decoder.execute(() -> {
            try {
                while (hasPending()) {
                for (int id : videos.keySet()) {
                    var video = videos.get(id);
                    var owner = videoSessions.get(id);
                    if (video == null || owner == null) continue;
                    var encoded = video.poll();
                    if (encoded == null) continue;
                    var image = video.decode(encoded);
                    if (image != null && videos.get(id) == video) decoded.put(id, new Decoded(owner.session, owner.revision,
                        image.pixels(), image.width(), image.height(), encoded.columns(), encoded.rows(), encoded.maps()));
                }
                for (int id : pending.keySet()) {
                    Encoded frame = pending.remove(id);
                    if (frame == null) continue;
                    try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(frame.jpeg))) {
                        var readers = ImageIO.getImageReaders(input);
                        if (!readers.hasNext()) continue;
                        var reader = readers.next();
                        try {
                            reader.setInput(input);
                            if (!VideoDimensions.valid(reader.getWidth(0), reader.getHeight(0))) continue;
                            var image = reader.read(0);
                            decoded.put(id, new Decoded(frame.session, frame.revision, image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth()), image.getWidth(), image.getHeight(), frame.columns, frame.rows, frame.maps));
                        } finally { reader.dispose(); }
                    } catch (Exception ignored) { /* Keep palette or last valid RGB texture. */ }
                }
                }
            } finally {
                decoding.set(false);
                if (hasPending()) scheduleDecode();
            }
        });
    }

    private static boolean hasPending() { return !pending.isEmpty() || videos.values().stream().anyMatch(H264VideoDecoder::hasFrames); }

    private static void upload(int id, Decoded frame) {
        int width = frame.width, height = frame.height;
        if (width > 8192 || height > 8192) return;
        Texture texture = textures.get(id);
        if (texture != null) {
            NativeImage image = texture.pixels();
            if (texture.columns() == frame.columns && texture.rows() == frame.rows
                    && image != null && image.getWidth() == width && image.getHeight() == height
                    && Arrays.equals(texture.maps(), frame.maps)) {
                writePixels(image, frame.pixels);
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
            writePixels(image, frame.pixels);
            texture = Texture.create(name, image, frame.columns, frame.rows, frame.maps.clone());
        } catch (RuntimeException | Error failure) {
            image.close();
            throw failure;
        }
        textures.put(id, texture);
        for (int i = 0; i < frame.maps.length; i++) {
            anchors.put(frame.maps[i], id);
            tileIndices.put(frame.maps[i], i);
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
        session++; videos.clear(); videoSessions.clear(); pending.clear(); decoded.clear(); revisions.clear(); assembler.reset(); renderedScreens.clear();
        for (int id : new ArrayList<>(textures.keySet())) release(id);
        ticks = 0; level = null;
    }
}
