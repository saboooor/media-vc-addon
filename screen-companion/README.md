# Voice Bridge Screens companion

Client-only Fabric mod that draws one continuous video surface across an existing vc-addon-discs screen. The server sends H.264 video access units (or JPEG artwork/fallback images), and the client uploads one texture and draws one full-screen quad. The companion bypasses frame models, individual map tiles, borders, labels, and decorations. The upper-left map identifies the screen. Any visible frame can draw the entire surface once per render pass.

Video targets the configured screen FPS. Companion texture resolution is independent of map tiles: `[screen].companion_resolution` accepts `map`, `720p`, `1080p` (default), or `source` (bounded at 3840×2160). Video is fitted to the screen aspect ratio with black bars, without upscaling source content. Vanilla clients keep columns × 128 by rows × 128 map pixels. Texture uploads run before each rendered frame, independently of Minecraft's 20 Hz game tick. The companion displays the newest picture due for presentation. Actual playback cadence depends on source FPS, decoding speed, network delivery, and client rendering FPS. Network fragments are reassembled before decoding, so they are never drawn as tiles. Players without the mod keep the vanilla map display. Audio stays on the voice bridge. Media credentials and URLs remain on the server; no client FFmpeg or extra port is needed.

## Install

1. Replace the server's discs plugin with the updated `vc-addon-discs/plugin/build/libs/vc-addon-discs-1.2.1.jar` and restart. Both server and companion must use protocol v5; older companions fall back to vanilla maps.
2. Install Fabric API for your Minecraft version. Use Fabric Loader 0.20.1 or later on 26.4 and 26.4.1. Earlier supported versions require Loader 0.19.5 or later.
3. Put `screen-companion/build/libs/vcb-screen-companion-0.1.4.jar` in the client's `mods` directory. The same JAR supports all eight Minecraft versions below. Remove any separately installed companion JAR first.
4. Join and play a linked screen normally. Negotiation happens automatically within five seconds. Clients on servers without the updated plugin behave normally.

| Minecraft | Client Java | Optional single-version build output |
| --- | --- | --- |
| 1.21.11 | 21+ | `mc12111/build/libs/vcb-screen-companion-1.21.11-0.1.4.jar` |
| 26.1 | 25+ | `mc261/build/libs/vcb-screen-companion-26.1-0.1.4.jar` |
| 26.1.1 | 25+ | `mc2611/build/libs/vcb-screen-companion-26.1.1-0.1.4.jar` |
| 26.1.2 | 25+ | `mc2612/build/libs/vcb-screen-companion-26.1.2-0.1.4.jar` |
| 26.2 | 25+ | `mc262/build/libs/vcb-screen-companion-26.2-0.1.4.jar` |
| 26.3 | 25+ | `mc263/build/libs/vcb-screen-companion-26.3-0.1.4.jar` |
| 26.4 | 25+ | `mc264/build/libs/vcb-screen-companion-26.4-0.1.4.jar` |
| 26.4.1 | 25+ | `mc2641/build/libs/vcb-screen-companion-26.4.1-0.1.4.jar` |

In the server's `discs.toml`, under `[screen]`, `companion_rgb = true` enables negotiation and `companion_quality = 85` sets JPEG quality (40–95). Set `companion_rgb = false` before restarting playback to disable RGB. Dithering and Oklab palette conversion affect vanilla fallback only, not RGB clients.

When `[screen].map_size_limit` is smaller than the physical screen, vanilla viewers see a centered letterboxed region and receive a clickable notice to download this companion. Companion viewers receive the full screen.

## Voice playback sync

Version 0.1.4 can time linked video to Simple Voice Chat or Plasmo Voice. Install the updated server plugin and companion together for this feature. Audio still goes through the voice mod with its existing proximity, stereo speakers, effects and volume controls. The companion observes timing for the linked jukebox channels. It does not copy or transmit audio.

The client estimates audio position from voice packet sequence numbers, queued OpenAL buffers and the current sample offset. Every two seconds it reports the tenth percentile of the time left when pictures arrived, along with a flag for sustained decoding or buffer pressure. A low percentile helps account for network jitter. The server increases lead quickly when frames arrive late and reduces it gradually when there is time to spare. Buffered viewers share a stream sent at the largest requested lead. Each client uses its own voice clock to decide when to display each picture. Sustained overload temporarily halves frame delivery for the affected viewer. The client keeps up to 32 compressed pictures or 8 MiB per screen and normally starts decoding about 55 ms before display. Up to four decoded pictures per screen share a 64 MiB budget. When several are due, the newest wins.

With a compatible viewer nearby, linked playback buffers about 300 ms of source video on start and seek, or until the decode pool fills. Audio waits at most 500 ms for this step. Pause and seek discard queued pictures while keeping the current texture visible. Slow sources, high resolutions and mixed map and companion audiences can limit the actual lead. Timing estimates exclude physical output device and display latency.

These defaults in the server's `discs.toml` apply to new playback.

```toml
[screen]
companion_adaptive_sync = true
companion_initial_lead_ms = 200
companion_min_lead_ms = 75
companion_max_lead_ms = 500
```

Set `companion_adaptive_sync = false` to keep voice monitoring and ordinary server pacing. The minimum is clamped to 40–500 ms and the maximum to the minimum through 500 ms. The initial value stays within that range.

Monitoring is automatic. Older servers, clients without a supported voice mod and viewers outside audio range keep server-paced video. Simple Voice Chat 2.6 needs a guarded lookup of the channel's internal sequence counter because the public callback omits it. If the mod changes that field the companion falls back to server pacing. Plasmo Voice uses its client write and buffer events.

For a playback test, add `-Dvcb.screen.debugSync=true` to the client's Java arguments. Check the client log for `arrival margin` reports every two seconds and `Screen sync` every five seconds during playback. The log reports the mean absolute offset from the estimated audio position when a picture is ready and when the client selects it for upload. `held` counts early pictures, `skipped` counts discarded pictures and `fallback` counts timed frames without a usable voice estimate. To compare against normal server pacing, restart with `-Dvcb.screen.disableVoiceSync=true`.

## Build and verify

Run `./gradlew build` here to build and test all eight targets and create the universal JAR in `build/libs/`. Use `./gradlew universalJar` to package without running tests, or `./gradlew :mc12111:build` for one standalone target. Gradle downloads the matching Java toolchains.

The universal JAR contains eight nested Fabric mods. Fabric Loader selects the implementation whose exact Minecraft and Java dependencies match; the outer mod requires an implementation so unsupported versions fail clearly. Each implementation has a distinct version to keep the alternatives separate during dependency resolution. The 1.21.11 implementation is remapped to intermediary names; 26.x implementations ship unobfuscated. Fabric API is still installed separately for your Minecraft version. This packaging supports the listed versions only, not arbitrary older or future releases.

Before distributing, verify in a real client: join a server without the plugin; join with one vanilla and one companion client; start, stop, pause, seek, switch tracks, leave/re-enter screen range, reconnect, and switch worlds. Test ordinary maps, multiple screens, and resource reloads. Check edge-to-edge alignment, all wall directions, floor/ceiling screens, rotated frames, and restoration after stopping. Compiling a mixin does not replace checking its injection during game startup.

## Protocol v5

All integers use network byte order, with no VarInt envelope inside plugin messages.

- Client → server `vcb:screen_hello`: exactly one byte, `5`.
- Server → client `vcb:screen_metadata`: anchor map ID, columns, rows, map count, and the map IDs in row-major order. This is sent once per screen and viewer.
- Server → client `vcb:screen_rgb`: four 32-bit integers (upper-left map ID, frame sequence, complete body length, chunk offset), then up to 32748 body bytes. Total payload is at most 32764 bytes.
- The reassembled body contains nine 32-bit integers: columns, rows, codec (0 JPEG, 1 H.264), pixel width, pixel height, stream ID, frame number, keyframe flag (0/1), and reserved (0). Then comes one JPEG or Annex B H.264 access unit. JPEG dimensions come from its header; its width/height fields are zero. H.264 streams use baseline, 8-bit YUV420, one reference frame, no B-frames, AUD delimiters and SPS/PPS repeated at every IDR.
- Optional `vcb:screen_clock` extension. A monitoring client sends the single byte `1` on this channel alongside its normal v5 hello if the server advertises it. Before a timed frame, the server sends the anchor and transport sequence as two 32-bit integers, a 64-bit target in milliseconds on the voice packet timeline, then one to four 128-bit source UUIDs. Only a matching frame uses this timing. Untimed v5 frames are unchanged.
- Companion 0.1.4 sends a single byte `3` on `vcb:screen_clock` when the client level changes. The server resends screen metadata before the next frame. Leaving range releases the screen slot. With older servers, a new screen can reclaim a slot after three seconds without frames.
- Companion 0.1.3 and later also sends a separate single byte `2` on `vcb:screen_clock` to opt into buffering. For early frames the server inserts a 32-bit fallback lead in milliseconds before the UUIDs. A four-byte anchor alone flushes pending pictures. After receiving extended timing, the client sends ten-byte reports on the same channel with byte `2`, a 32-bit anchor, a signed 32-bit arrival margin in milliseconds (`Int.MIN_VALUE` when unavailable) and an overload byte (0 or 1). Older v5 clients retain the original format.
- Server → client `vcb:screen_clear`: one 32-bit map ID; release the containing screen and restore vanilla rendering.

Chunks must arrive in sequence with contiguous offsets and matching frame sequence/length. Partial images are never uploaded. The client bounds reassembly and decoding to eight screens, 256 frame positions per screen, 4 MiB encoded access units, 8192 pixels per dimension, and 8,294,400 decoded pixels per image. JPEG dimensions are read and checked before decoding; they are independent of the map layout. Unsupported dimensions retain vanilla fallback. JPEG and H.264 decoding run on a background worker; texture upload and drawing run on the client thread. Disconnect invalidates pending work and releases textures.

Resolution changes apply to newly started playback. Higher resolutions increase decoding, encoding, memory, and bandwidth costs, including server-side processing for vanilla fallback. A JPEG exceeding the 4 MiB transport limit falls back to a map-sized RGB image. Updating the server and companion together is required; protocol v2/v3 companions are not negotiated.

## H.264 streaming

`[screen].companion_codec = "h264"` is the default. The server uses its existing FFmpeg executable with `libx264`; no extra client executable or port is needed. `[screen].companion_bitrate_kbps = 4000` sets the VBV maximum video bitrate (256–20000 kbit/s), excluding protocol overhead and short bursts. Set `companion_codec = "jpeg"` for independent-frame transport. `companion_quality` affects JPEG only. Codec settings apply to new playback.

The encoder keeps one pending raw frame and reuses three input buffers. FFmpeg sends the encoded packet length via `framecrc` before writing the H.264 data. The server can forward each complete picture immediately, even at 1 FPS, without waiting for the next frame delimiter. Every picture is independently decodable, so late joins and dropped frames can recover on the next picture. The decoder queue holds up to four access units or 8 MiB per screen. Serving both ordinary and buffered RGB streams can require two encoders. An encoder error or a three-second stall with outstanding input switches that stream to JPEG. Artwork always uses JPEG.

The companion bundles [JCodec 0.2.5](https://github.com/jcodec/jcodec) under its BSD license (`META-INF/LICENSE-jcodec.txt`). Decoding is software-based and adds client CPU work; 720p or JPEG can work better on slower clients. Baseline decoding, colors, sequence-gap recovery and queue limits are tested across all eight Java/Minecraft targets. Test startup, disconnects, world changes, resource reloads and sustained playback with both vanilla and companion viewers before release.
