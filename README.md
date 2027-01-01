<img src="https://i.imgur.com/4o67Wn1.png" width="256"/>

<div>
    <a href="https://modrinth.com/mod/plasmo-voice">Plasmo Voice</a>
    <span> | </span>
    <a href="https://modrinth.com/plugin/vc-addon-discs">Upstream on Modrinth</a>
    <span> | </span>
    <a href="https://github.com/saboooor/media-vc-addon/">GitHub</a>
    <span> | </span>
    <a href="https://discord.com/invite/uueEqzwCJJ">Discord</a>
     <span> | </span>
    <a href="https://www.patreon.com/plasmomc">Patreon</a>
</div>

# vc-addon-discs

This Paper fork plays custom music discs and goat horns through Plasmo Voice or Simple Voice Chat. It adds jukebox playlists, linked screens and an optional [Fabric screen companion](screen-companion/README.md) to the [original addon](https://github.com/plasmoapp/pv-addon-discs). The original project credits [AudioPlayer](https://github.com/henkelmax/audio-player) and [CustomDiscs](https://github.com/Navoei/CustomDiscs) as inspirations.

The addon can stream audio from various sources instead of saving audio files on the server. It even supports Youtube and Twitch live streams. Thanks to the brilliant [LavaPlayer](https://github.com/lavalink-devs/lavaplayer) library.

## Installation

1. Install [PacketEvents](https://modrinth.com/plugin/packetevents) and [vc-addon-lavaplayer-lib](https://modrinth.com/mod/vc-addon-lavaplayer-lib) in the server’s `plugins` directory. Choose a PacketEvents build that supports your Minecraft version.
2. Install [Plasmo Voice](https://modrinth.com/mod/plasmo-voice), [Simple Voice Chat](https://modrinth.com/mod/simple-voice-chat), or both on the server. Each listener needs a matching client mod.
3. Choose a successful [build on this fork’s main branch](https://github.com/saboooor/media-vc-addon/actions/workflows/build.yml?query=branch%3Amain). Download and extract the `vc-addon-discs-` artifact. Put the JAR in `plugins`, replacing any previous discs plugin, and restart the server.
4. For full-color video, install the universal JAR from the `vcb-screen-companion-` artifact of the same run. Follow the [client setup instructions](screen-companion/README.md). Players without it still see map video.

On Minecraft 26.3 and later, burned horns have their vanilla instrument component removed to avoid a custom-instrument encoding bug in PacketEvents 2.14.0. Custom audio and cooldowns still work, but the vanilla horn-use animation is unavailable. Erasing a horn restores its original instrument. Reburning an existing custom horn applies this workaround too.

## Commands

`/disc burn <url> [name]` – Create a disc with custom audio from the URL. You need to hold a music disc in your hand.

`/disc erase` – Return a custom disc to a normal one.

`/disc playlist <playlisturl> [shuffle|reverse]` – Load a playlist, then right-click a chest directly above an empty jukebox within two minutes. Each eligible unstacked music disc is overwritten with the next playlist track, in chest slot order, and the chest queue starts playing. Requires both `pv.addon.discs.playlist` and `pv.addon.discs.burn`, plus `pv.addon.discs.play` to start playback.

Use `shuffle` to select random songs from the full playlist without repeating entries, or `reverse` to burn from the last track toward the first. Without an option, tracks follow the original playlist order. The chest's available music discs determine how many tracks are burned.

### Jukebox playlists

- **26.4 and later** use Minecraft’s playlist mode. Place a single chest, trapped chest or copper chest above a jukebox. Minecraft handles the inventory, next-disc indicator, swaps and saved position. If upgrading a double chest or shulker setup, move its discs to a supported single chest. The addon follows the server’s playlist block state, including compatible data packs.
- **26.3 and earlier** use the same playback controls and physical disc swaps. The addon handles the exchange and saves the slot on the jukebox. These versions retain support for double chests and shulker boxes.
- Playlist burning skips non-disc items, stacks and discs that fail the configured burnable-tag requirement. Use `overwrite` to replace previously burned tracks. If reserved discs move during catalog matching, click again to retry.
- Add discs to the container to start playback. The current disc moves into the jukebox. When the next one starts, the previous disc takes its slot. Ordinary discs play through Minecraft. Burned discs use voice chat. Ejecting a disc removes it from the playlist and starts the next available disc.
- Transitions between burned discs crossfade for three seconds by default. Use **Mixing** to adjust the overlap from 0–30 seconds or enable AutoMix. The incoming disc enters the jukebox when the transition starts. Transitions involving ordinary discs use Minecraft’s playback without mixing.
- New playlists loop by default. Use **Queue** to toggle Loop or Shuffle, or choose a track. Chest edits and hopper transfers update the upcoming tracks. **Skip** changes tracks without ejecting an item. **Stop playback** leaves the custom disc in place. Choose **Play container** to restart. On 26.4, the addon holds the native timer while stopped, so the jukebox may still emit notes and redstone power.
- If a song cannot be resolved or its audio stream fails/stalls, playback reports the error and stops the queue. The disc keeps its custom audio and settings. Audio lookup and startup time out after 30 seconds rather than loading indefinitely.
- For autoplay, place a copper golem statue directly above a jukebox instead of a queue container, then insert a custom disc. During playback, autoplay prepares an unheard song from the current song's YouTube mix, falling back to an artist search, then starts it when the current song finishes or is skipped. All oxidized and waxed statue variants work. The inserted disc stays in the jukebox; recommendations never overwrite it. Autoplay takes priority over standalone Loop and avoids the last 50 songs. Skip advances immediately to the next autoplay recommendation. Stop playback or eject the disc to stop; removing the statue prevents further recommendations. If no new song is available or lookup fails, playback stops.

- **Sneak-right-click the jukebox with both hands empty** to open advanced controls. A normal right-click on a playlist jukebox uses Minecraft’s insert or eject action.
- Direct custom disc insertion and playback controls require `pv.addon.discs.play` or the `vc` alias. Playlist advancement runs automatically, including after hopper transfers. Use chest protection to control who can modify the playlist.

`/disc search <youtube|soundcloud|jellyfin> <query>` – Search by source. The aliases `yt`, `sc` and `jf` also work. Jellyfin opens the same paginated browser as `/disc jellyfin search`, including series and episodes. It requires the Jellyfin and burn permissions in addition to search. Browsing results does not create playback grants.

`/disc screen create [name]` – Start interactive screen creation. Click two diagonally opposite corner item frames on a wall to define the screen grid (click the same frame twice for 1x1), then click a jukebox to link it.

`/disc screen list` – View all registered item frame screens and their linked jukeboxes.

`/disc screen link <name>` – Link an existing screen to the jukebox you are looking at.

`/disc screen unlink <name>` – Disconnect the jukebox and keep the wall, maps and screen settings. Reconnect with `/disc screen link <name>` or select the same two corners.

`/disc screen play <name> <url>` – Manually stream a video URL to a screen using server-side FFmpeg.

`/disc screen stop [name]` – Stop video playback on a screen.

`/disc screen clear [name]` – Clear an item frame screen to black.

`/disc screen delete <name>` – Remove the screen, clear its maps from the frames and release the frames.

`/disc screen cancel` – Cancel an active screen selection.

`/disc screen finish` – Finish screen selection without linking a jukebox.

`/disc screen install-ffmpeg` – Download and install a static portable FFmpeg binary directly into `plugins/vc-addon-discs/bin/ffmpeg` for containerized environments (like Pterodactyl or Docker) without system packages or root access.

Music video screens:

Optional full-color Fabric client: see [`screen-companion`](screen-companion/README.md). Players without it keep normal item-frame colors.

- Form a rectangular wall grid of item frames (e.g. 1x1, 2x2, 3x2, 4x3) and run `/disc screen create [name]`.
- Right-click the first corner item frame, then right-click the opposite corner item frame. For a 1x1 screen, click the same frame twice, pausing briefly between clicks. The plugin automatically detects the grid dimensions, facing direction, and orders the tiles. Item frames and glow item frames can be placed directly on a jukebox, including during playback.
- Right-click a nearby jukebox to link the screen to it.
- Whenever a custom music disc or chest queue track plays in that jukebox, the music video streams to the item frames in real time with aspect ratio preservation and black letterboxing.
- Pausing, resuming, or seeking using the jukebox controls automatically keeps the music video in sync.
- Tagged PQ/HDR10 and HLG video is automatically tone-mapped to SDR before map-palette conversion or companion JPEG encoding. Video decoding retains 16-bit RGB precision through the conversion; ordinary SDR colors keep their original transfer curve. No extra FFmpeg filters or client update are needed.
- Screens skip unchanged map tiles and send only the bounding rectangle of changed palette pixels in each tile. New and returning nearby viewers receive full tiles first. Fast-moving scenes may still update an entire tile.
- Screen colors use a 6-bit-per-channel lookup matched against the server's opaque map palette in [Oklab](https://bottosson.github.io/posts/oklab/). The shared table uses 256 KiB and is computed once on first use; per-pixel rendering remains a table lookup. Minecraft's fixed map palette still limits available colors.
- Stable ordered dithering improves apparent gradients within Minecraft's map palette. In `[screen]` in `discs.toml`, `dithering = true` and `dither_strength = 12` are the defaults. Strength accepts 0–32; use 0 or `dithering = false` for the original sharp palette matching. Higher strengths add texture and can increase changed-region traffic. Settings apply to newly started playback.
- Item frames belonging to screens are automatically fixed and protected from rotation or removal.

`/disc cancel [player]` – Cancel user's goat horn playback. You need `pv.addon.discs.cancel.other` permission to cancel for others.

`/disc effect [preset|toggle|clear|gui]` – Configure audio filters and DSP effects on a jukebox. Look at a jukebox within 8 blocks and run `/disc effect gui` (or click "Audio effects" in the jukebox controls) to open the interactive effects menu. Supports equalizer presets (`bass`, `boost`, `maxed`, `party`, `pop`, `radio`, `soft`, `treb`, `flat`) and real-time DSP effects: 8D audio (`8d`), `echo`, `underwater`, `tremolo`, `vibrato`, `nightcore` (1.25x speed/pitch), and `vaporwave` (0.8x speed/pitch). Run `/disc effect clear` to reset all effects back to flat.

`/disc hologram [main|queue] [edit|done|gui|move|offset|reset|show|hide|status]` – Hold a stick and look at a jukebox, then run `/disc hologram` to position its playback hologram directly in the world. `/disc hologram gui` opens the hologram settings, with a Move in world action and position reset. Directional `move`, exact `offset <x> <y> <z>`, and `reset` remain available.

`/disc oauth [force|status]` – Authorize the built-in YouTube source via Google device OAuth2, which may help with "Sign in to confirm you're not a bot" or "This video requires login" errors. Check server console for the pairing code, visit https://www.google.com/device with a burner account, and authorize. Use `/disc oauth force` to re-authorize and refresh the stored token.

`/disc reload` – Reload runtime options from `discs.toml` without interrupting playback. Works from the console.

Reloadable options: debug logging, disc glint and burn/erase lore, mono audio, goat horn settings, jukebox distance and visualization, HTTP whitelist, screen settings (fps, distance, ffmpeg path), and the burnable-tag requirement. Playback settings apply to newly started tracks; item settings apply to future burns/erases. Registered recipe results keep their original glint and lore until restart.

Source line weight/default volume, HTTP proxy, YouTube settings, local source settings, and default recipe settings require a server restart. Reload leaves their active values unchanged and keeps the edited values in the config file for the next restart.

## Playback controls

For playlists, sneak-right-click the jukebox with both hands empty. For standalone playback, right-click the jukebox. Holding an item while sneaking still allows block placement.

- Use a two-column button menu to pause/resume, select queue tracks, seek backward or forward in steps that fit the track, and adjust volume from 0–100%.
- Click a queue track to jump to it, or stop playback entirely. Play/Pause, Refresh, and Stop playback share the first row, with Crossfade settings immediately after them.
- Eject the disc explicitly, or play a stopped disc again.
- View the complete chest queue as clickable track buttons with disc icons, numbered tracks, and the current track highlighted. Click a track to jump to it immediately (clicking the current track restarts it). Playback continues from the selected track in slot order. If someone edits the chest while the menu is open, buttons follow moved discs. Removing a disc cancels its pending jump.
- A floating text display above the jukebox updates progress automatically four times per second, with percentage and elapsed/total time. Live streams show a LIVE indicator and elapsed time. Displays are removed when playback stops, the chunk unloads, or the plugin disables. Text displays require Minecraft 1.19.4 or newer.
- Buttons use Minecraft item icons, following Lumistones' sprite labels.
- Crossfade settings open in their own dialog, with a button to return to playback.
- YouTube playback always selects the best available audio source. Other audio sources are unchanged.
- Close or Escape dismisses the dialog without stopping playback. Use Refresh to update the queue display; progress updates automatically above the jukebox.

Look at a jukebox or its queue chest or shulker box within eight blocks. Use `/disc seek` to open the seek controls, or enter a position in whole seconds, `m:ss`, or `h:mm:ss`. For example, `/disc seek 1:30` goes to 90 seconds, `/disc seek +30` skips ahead 30 seconds, and `/disc seek -1:00` rewinds one minute. The command uses the same play and control permissions, track boundaries, and linked-screen updates as the dialog.

Seeking is available only for seekable tracks. Controls affect both Plasmo Voice and Simple Voice Chat playback. Control menus expire after two minutes, require you to stay within eight blocks, and stop working when their track or disc changes. Servers predating Paper's dialog API use clickable chat controls instead.

## Permissions

Commands are only available to OP by default:

`pv.addon.discs.burn` – Burn command

`pv.addon.discs.playlist` – Bulk-burn a playlist into chest discs (also requires burn permission)

`pv.addon.discs.erase` – Erase command

`pv.addon.discs.search` – Search command

`pv.addon.discs.screen` – Manage item frame music video screens (create, delete, link, clear, play)

`pv.addon.discs.reload` – Reload runtime configuration (also accepts `vc.addon.discs.reload`)

`pv.addon.discs.cancel` – Command to cancel goat horn playback

`pv.addon.discs.cancel.other` – Command to cancel goat horn playback for the other player

`pv.addon.discs.burn.burnable_check_bypass` – If enabled in a config, you can only burn special discs. This permission allows you to bypass this check

Available to everyone by default:

`pv.addon.discs.play` – Use custom music discs

`pv.addon.discs.control` – Open and use jukebox playback controls (also requires play permission)

`pv.addon.discs.effect` – Use `/disc effect` with play and control permissions. Each permission also accepts the `vc.addon.discs.` prefix.

# Supported sources

Addon can load audio from:

- YouTube videos and live streams (could require additional setup, see [Common issues](#common-issues))
- SoundCloud
- Bandcamp
- Vimeo
- Twitch live streams
- Direct HTTP URLs

## Supported file formats

If you want to stream audio from direct URLs

- MP3
- FLAC
- WAV
- Matroska/WebM (AAC, Opus or Vorbis codecs)
- MP4/M4A (AAC codec)
- OGG streams (Opus, Vorbis and FLAC codecs)
- AAC streams
- Stream playlists (M3U and PLS)

# API
![Version](https://img.shields.io/badge/dynamic/xml?color=186EF0&label=release&query=/metadata/versioning/versions/version[not(contains(text(),'%2B'))][last()]&url=https://repo.plasmoverse.com/releases/su/plo/voice/addon/discs-paper/maven-metadata.xml)
![Version](https://img.shields.io/badge/dynamic/xml?color=186EF0&label=snapshot&query=/metadata/versioning/versions/version[not(contains(text(),'%2B'))][last()]&url=https://repo.plasmoverse.com/snapshots/su/plo/voice/addon/discs-paper/maven-metadata.xml)

Bukkit events list: https://github.com/plasmoapp/vc-addon-discs/tree/v1/core/src/main/kotlin/su/plo/voice/discs/api.

### Kotlin DSL
```kotlin
repositories {
    maven("https://repo.plasmoverse.com/releases")
}

dependencies {
    compileOnly("su.plo.voice.addon:discs-paper:$VERSION")
}
```

# Common issues

## Problematic YouTube player script
1) Make sure you're using the latest versions of `vc-addon-discs` and `vc-addon-lavaplayer-lib`.
2) Open `plugins/vc-addon-discs/discs.toml`, uncomment and configure `youtube_source.remote_cipher`:
    ```toml
    [youtube_source.remote_cipher]
    url = "https://cipher.kikkia.dev/"
    password = ""
    ```
   *This uses a public instance of [yt-cipher](https://github.com/kikkia/yt-cipher). To host your own, follow their tutorial.*
3) Restart the server and see if it works.
4) If this doesn't work, [try oauth2](#sign-in-to-confirm-youre-not-a-bot--please-sign-in-using-youtube).

## "Sign in to confirm you're not a bot" / "Please sign in" using YouTube

Repeated authorization is not a reliable fix. Bot checks, rate limits, player-script failures and rejected OAuth tokens are different problems. The addon preserves discs on provider blocks and only starts automatic replacement OAuth for an explicit rejected/expired token. Inspect the underlying console error before forcing another login. OAuth in the built-in source is supported only by particular clients; its upstream documentation describes varying effectiveness.

For a maintained external alternative, use the optional [yt-dlp backend](docs/youtube-ytdlp.md). It handles audio, metadata, searches, playlists and screen video through the same executable/config, with an automatic PO-token provider instead of repeated Google device pairing. The default remains `backend = "lavaplayer"`.

For the built-in backend, `/disc oauth` starts device authorization and `/disc oauth status` checks whether a saved token exists. Use `/disc oauth force` when the credential actually needs replacing. Successful authorization saves the refresh token automatically in `.youtube-token`. Bot/IP restrictions can remain even after successful login; do not repeatedly reauthorize for those failures. See [youtube-source OAuth documentation](https://github.com/lavalink-devs/youtube-source#using-oauth-tokens).

## Read timed out
This usually means that your server can't reach the server hosting the track.
Check your server's internet connection and contact your hosting provider if the issue persists.

If you have HTTP proxy, you can set it using `http_proxy` config option in `plugins/vc-addon-discs/discs.toml`.
This feature is only available starting from 1.1.x.

## Diagnosing YouTube source quality

YouTube playback always uses the source library's best-available audio selection.

For detailed diagnostics, enable `debug = true` in `discs.toml`, run `/disc reload`, and start or reload a track. Look for `YouTube formats:` and `YouTube selected:` in the server log. These show offered formats and the selection without logging signed stream URLs or credentials. These are source stream bitrates, not the final voice transport bitrate.

### Seeking linked video

Open **Seek** on a placed or handheld jukebox to jump backward or forward. The buttons adjust to the track length. A three-second clip offers one-second steps, a four-minute song offers jumps from five seconds to one minute, and a four-hour video offers jumps up to one hour. The dialog stays open for repeated adjustments and has a Back button. Audio and the linked video receive the same position, clamped to the track's bounds. Static artwork is unchanged; live/unseekable tracks do not offer seeking. Video restarts its FFmpeg stream at the selected position, so network video can take time to catch up.

### Block-display visualizer

Open **Visualizer settings** in the jukebox controls and choose **Enable visualizer** to show sixteen colored frequency bars above the jukebox. The bars scale vertically with client interpolation, independently of map screens, at up to twenty updates per second. Choose **Disable visualizer** to remove them. The setting carries across queued tracks and is included in saved jukebox settings. The settings dialog moves the bars north/south/east/west/up/down in quarter-block steps and adjusts width and height independently in 0.25× steps (0.25×–4×). Position offsets are limited to ±16 blocks. Reset restores the default position and size. Changes appear live and are retained in saved jukebox settings.

Audio analysis uses one voice backend's PCM samples without altering the audio. Analysis stops when nobody is within 32 blocks, and paused playback lets bars settle. Enabling analysis can require decoding audio that would otherwise pass through as Opus. Bars are removed on playback end, chunk unload, or plugin shutdown. Requires Minecraft 1.19.4 or newer. CPU and packet costs should be profiled with your expected number of simultaneous jukeboxes.

#### Multiple visualizers and speaker drivers

The Visualizer settings dialog supports up to eight independent visualizers per jukebox. Add **Frequency bars** (16 entities) or **Speaker driver** (three square layers with a fixed surround and a diaphragm that pushes outward on bass beats). New visualizers start enabled. Select a visualizer by its numbered button before moving, resizing, enabling/disabling, changing its type, or removing it. Each instance can face north, south, east, or west. Position offsets are world directions; facing rotates the visualizer around its own base. Settings are retained in saved jukebox settings. All instances share the same audio analysis; additional instances add entity-update traffic.

#### Linked lights

Players receive a flashing-light/epilepsy warning when they first approach linked lights without a saved choice. Effects start hidden until the player opts in. The dialog and the Lights menu offer personal show/hide controls; `/disc lights hide` and `/disc lights show` also work without playback permissions. The preference is saved by player UUID in `light_effect_preferences.json` in the plugin data folder, survives reconnects and server restarts, and affects only that player. Choosing either option dismisses future warnings. Existing player-data preferences migrate automatically. Servers without native dialogs show clickable chat buttons instead.

Players who hide effects see the original blocks and beacon shutters. During an animation the server holds lighting changes in affected chunks and their neighbors for those players. Once the animation settles, it sends the latest lighting for each section. A torch placed during playback can appear delayed until then.

Jukeboxes save the Ripple and Chase toggles and speeds. Breaking a jukebox carries its settings and links on the dropped item. Placing it restores eligible links. Reloading a chunk keeps any lights or screens you have since unlinked disconnected.

Place a solid light-emitting block (such as a redstone lamp, copper bulb, shroomlight, froglight, glowstone, redstone block, or beacon), open the jukebox controls, choose **Lights**, then choose a response (**Bass**, **Mids**, **Highs**, **Deep bass**, **Low mids**, **Vocal range**, **Sparkle**, or **Full spectrum**), then right-click the lamp within two minutes. The lamp must be within 32 blocks of that jukebox. Multiple lamps can link to one jukebox; each lamp has one source. To unlink, choose **Unlink light** and click the lamp. Linking respects cancelled block interactions and requires the playback control/play permissions.

These are ordinary player-placed blocks with actual world lighting. Blocks with a native lit state use it; always-lit blocks temporarily become black concrete while off. Redstone blocks supply power only while on. Beacons stay in place: a black-concrete shutter in the empty space directly above them blocks the beam while off and retracts while on. Leave that space empty when linking a beacon. Beacons still need a valid base and a clear beam path. Shutters are removed when their link is released, the chunk unloads, or the plugin stops. Their original block data is saved and restored when unlinked, unloaded, moved by a piston, broken, or on plugin shutdown. The selected frequency band turns each light on; pausing, stopping, unloading, and plugin shutdown reset them while respecting normal redstone power. Breaking a temporarily darkened block restores its original material before drops are calculated. Breaking the lamp or jukebox removes its link. Links and band selections are saved in `bass_lamp_links.json` across restarts. Existing links default to bass. Choose another band and click an already linked lamp to change its response. Lamps use the shared audio analysis independently of the visualizer settings menu.

Adjust **Light falloff** in **Jukebox controls → Lights**. Higher values keep flashes lit longer; 0% drops the previous pulse immediately, and 100% holds peaks until playback resets. With no manual setting, falloff follows the detected tempo (20% while the tempo is unknown). Tempo analysis runs for linked lights when needed, or for AutoMix; an unlinked jukebox does not enable light analysis. Changes apply live to that jukebox's linked lights and beacon shutters. The setting is saved with the jukebox and carried when it is broken and placed again. This replaces the global `light_falloff` config option.

### Carrying jukebox settings

Mining a jukebox saves its volume, loop/shuffle toggles, stereo channel assignment, crossfade duration/toggle, hologram offset, visualizer instances (type, facing, size, position and enable state), and physical links on the dropped jukebox item. Its lore reads **Saved jukebox settings**. Place that item to restore the setup. Ordinary disc drops are unchanged; playback and queue contents do not travel with the jukebox.

Creative-mode breaks also drop a jukebox carrying its saved settings. Placed jukeboxes also save settings on chunk unload and plugin shutdown and restore them when loaded. Breaking clears the old location's settings. Lamp links reconnect only to available lamps in the same world within 32 blocks, and screen links reconnect only when the original screen exists and has not been linked elsewhere. Lamps and screen frames themselves stay where they were built. Cancelled breaks and placements do not transfer settings.

Large light setups and handheld queues with detailed disc metadata can exceed Minecraft’s 65,535-byte limit for a single saved string. The plugin reads existing saves and switches to byte storage only when needed. Update the plugin on the destination server before transferring oversized items there.

### Moving holograms in the world

Hold a **stick**, look at a jukebox or its chest within six blocks, and run `/disc hologram` (or `/disc hologram edit`). A preview appears even when no music is playing.

- **Right-click** to grab or place the hologram. Look around or walk to move it.
- **Scroll** while grabbed to move it closer or farther away; **sneak** for quarter-block grid snapping.
- **Sneak-right-click** or `/disc hologram done` finishes and saves. Switching items, leaving the area, disconnecting, or five minutes of inactivity also saves and ends editing.

The jukebox controls offer **Move hologram in world**, and visualizer settings offer **Move / resize in world** for the selected visualizer. Hold a stick before choosing either action. Directional movement and size buttons have been replaced by these tools.

Holograms and visualizers share the same stick controls and allow one editor per jukebox. Hologram dragging stays within 24 blocks of its default position. Existing playback/control permissions apply.

### Editing visualizers in the world

Hold a **stick**, look at a jukebox (or its chest) within six blocks, and run `/disc visualizer edit`. The selected visualizer glows, and visualizers remain visible as previews even when music is stopped or they are disabled. Editing requires the existing playback and control permissions. One player can edit a jukebox at a time.

- **Right-click** to grab/release the selected visualizer; look around or walk to move it. Scroll while grabbed to bring it closer or farther away. Sneak while moving for quarter-block steps.
- **Left-click** to select a visualizer you are looking at. Sneak-left-click cycles through them.
- **Scroll** while released to resize both dimensions. **Sneak-scroll** changes width independently.
- **Swap-hand key (F by default)** rotates the selected visualizer 90 degrees.
- `/disc visualizer add bars|speaker`, `remove`, `next`, `type`, `toggle`, `reset`, and `rotate` manage the selected visualizer without opening a menu.
- **Sneak-right-click** or `/disc visualizer done` finishes and keeps your changes. Selecting another item, leaving the area/world, losing permission, disconnecting, or five minutes of inactivity also ends editing. Previewing a disabled visualizer does not enable it; use `toggle` to change its playback visibility.

The existing position and size limits still apply, and edits travel with saved jukebox settings.


### Physical stereo speakers

Use **Link left note block** and **Link right note block** in the jukebox controls to select two distinct note blocks within 32 blocks in the same world. Linking either channel selects **Note block L / Note block R** stereo mode. In this mode, only the two note blocks emit audio; the jukebox remains silent. Both links are saved with jukebox settings. Both speakers must be linked and available before playback can start. Removing either active speaker stops playback. Changes apply on the next song or after restarting playback.

Use **Link note block** in the jukebox controls, then right-click a placed note block within 32 blocks in the same world. The link is saved with jukebox settings. **Unlink note block** restores automatic adjacent detection. Links take priority over adjacent blocks; an unavailable linked speaker falls back to normal jukebox playback. You can also place a note block directly beside the jukebox (north, east, south, or west). The note block automatically plays the original left channel and the jukebox plays the original right channel. Use the Stereo control to swap them or turn the split off. Channel assignment and speaker placement are read at the start of each song; changes take effect on the next song or after restarting playback. Without a note block, normal jukebox playback is used. If several note blocks touch the jukebox, the first in north/east/south/west order is selected. Mono recordings play from both speakers. Removing either active speaker stops playback. Both Plasmo Voice and Simple Voice Chat use the same channel assignment and shared pause, seek, volume, and crossfade controls. Stereo speakers share one decoder and one 20 ms send clock: each audio frame is split into left and right, then both voice backends receive the same encoded frame pair. Buffering stalls both channels together instead of allowing them to drift independently.

### Jellyfin media library

Each player can connect their own Jellyfin server/account, browse its media, and burn a selected item onto a held disc:

1. Run `/disc jellyfin` or `/disc jellyfin connect [server-url]`. Include any reverse-proxy base path, for example `https://media.example/jellyfin`.
2. Follow the private chat prompts for URL, username, and password. Use `<empty>` for a passwordless account, or `cancel` to exit. Prompts expire after two minutes. Do not put your password in a command. The plugin cancels/redacts these chat events; server owners should account for other chat/logging plugins when enabling credential input.
3. Hold one burnable music disc in your main hand and select a song in the menu. Use Previous/Next to page through music, or Search to filter songs/artists. Existing burn permissions and burnable-disc checks still apply.

`/disc jellyfin browse` reopens the menu; `/disc jellyfin search <text>` opens filtered results. `/disc jellyfin cancel` cancels pending input. `/disc jellyfin disconnect` removes the saved token and requests logout from Jellyfin. Reconnecting to the same URL/account restores playback of its existing discs. Connecting a different URL/account will not give old discs access to the new library.

Use `/disc jellyfin transcode` to toggle Jellyfin server transcoding for your saved profile, or `/disc jellyfin transcode on|off|status` to set/check it. Transcoding is on by default. With it off and the video cap set to auto, video and audio use the original media without asking Jellyfin to transcode; the Minecraft server decodes video locally. Original Matroska audio that LavaPlayer cannot decode (such as AC3) also uses FFmpeg locally, so Jellyfin does not need to transcode it. This setting also applies to your shared discs. Restart playback after changing it; existing discs do not need to be burned again. The setting survives server restarts and reconnecting the same saved account.

Use `/disc jellyfin cap auto|480p|720p|off|status` to control video quality independently of audio. In auto mode, the screen height sets the cap when transcoding is enabled. A fixed cap requests that resolution even when audio transcoding is off. Capped playback uses three-second HLS segments. The plugin normally reads two segments ahead. If a download takes at least half a segment’s playing time after startup, it reads up to four ahead for the rest of that playback. It retries stalled or incomplete downloads. Each buffered segment is limited to 6 MiB. If the playlist cannot start, playback falls back to progressive MKV at the current audio position. Use `/disc jellyfin cap off` and restart playback to stream the original video instead.

Requires `pv.addon.discs.jellyfin` (or `vc.addon.discs.jellyfin`, operator by default) and the existing burn permission. Normal play permissions still apply to using discs. Jellyfin must be reachable from the Minecraft server, and the Jellyfin user must have access to the selected media. The URL may point to a local/self-hosted server; HTTPS is recommended for remote servers. Use the final URL because authenticated requests do not follow redirects.

Passwords are exchanged for Jellyfin user tokens and are not saved. Connection tokens and selected-media grants are stored server-side in `plugins/vc-addon-discs/jellyfin.json`; keep that file private. Disc items contain only random `jellyfin:` references, never URLs, passwords, or tokens. A burned disc can be shared and played by other players using its owner's saved connection, including while the owner is offline and after server restarts. Unselected library items cannot be retrieved through the disc reference. Tokens expire if revoked by Jellyfin; reconnect when needed.

Jellyfin songs support chest queues, loop/shuffle, crossfading, pause, seek, volume, and physical stereo through both voice backends. Connection failures preserve the disc reference and stop its queue rather than erasing the song or repeatedly retrying a broken login. The browser includes music, audiobooks, movies, episodes, music videos, and home videos. Audio items stream their original supported files. With transcoding enabled, video items request stereo Opus in Matroska to minimize silence on reconnect. If Jellyfin rejects that format, the plugin retries with MP3. Both formats require audio transcoding permission. Video items also play on linked item-frame screens using server-side FFmpeg. Video requests pass through an authenticated local proxy that keeps the Jellyfin token out of FFmpeg arguments and URLs. Seeking during a movie reopens the transcode at the requested position. Original audio files remain seekable. Jellyfin stream reads allow up to 60 seconds for transcoding startup.

For movies of known duration, the plugin can queue up to five seconds of voice audio. During screen startup it waits for both picture and sound to buffer within the existing time limit. If movie audio stops arriving or Jellyfin closes the stream early, the plugin requests the next audio frame in the selected language while the queued audio plays. A slow reconnect can still cause a pause. The extra buffering can delay changes to audio effects. During playback a language change takes effect after the queued audio plays, usually within five seconds. Seeking or selecting a language while paused discards the old audio immediately.


### Skip crossfade and AutoMix

The queue now keeps the current song playing while a skipped-to song loads, then blends the two with an equal-power fade. Skip and selecting another queue track use the configured crossfade duration; a zero-second duration still switches immediately. Skipping the last song fades it to silence when loop is off. Rapid skips retain at most two playing songs, and stopping cancels the blend and any preparation. Pause and buffering freeze the fade because its clock counts transmitted audio rather than wall time or the seek position.

Open the jukebox's **Mixing** and enable **AutoMix** for adaptive transitions. AutoMix is off by default and is saved with the jukebox. It analyzes a bounded window of the current song and up to eight seconds of the next intro, detects confident rhythmic matches, chooses beat-aligned entry/blend timing for similar tempos, trims detected intro silence, and attenuates a louder incoming track during the overlap. Uncertain or mismatched rhythms use a short equal-power fade. The incoming track returns gradually to the chosen listening volume after the blend. AutoMix uses a two-second blend for manual skips and overrides the fixed crossfade duration while enabled.

This is a lightweight audio-analysis mixer using Java Sonic DSP. For confident close-tempo matches, it time-stretches the incoming track by at most ±8% while preserving its pitch, then eases back to the chosen tempo over four seconds after the overlap. Uncertain matches do not change tempo. It does not use Apple's algorithms. Live or non-seekable sources use fade-only transitions; track-loading delays can still leave a gap if the outgoing song ends before the next source can buffer. Analysis runs only with AutoMix enabled, keeps a sixteen-second energy window, and prepares only one next track per queue. Shuffle, loop, live chest edits, both voice backends, stereo speakers, and existing audio effects remain supported. An outgoing track finishing its fade no longer stops the incoming track's linked screen.

#### Independent tempo and pitch

In **Audio effects**, use Tempo ±5%, Pitch ±1 semitone, or Reset tempo & pitch. `/disc effect tempo <0.5-2.0>` changes duration while preserving pitch; `/disc effect pitch <-12 to 12>` transposes by semitones while preserving duration. These settings are saved with the jukebox. Existing Nightcore/Vaporwave effects still change playback rate and pitch together, and Clear effects resets all three.

AutoMix's temporary tempo multiplier is separate from saved effects. It holds the matched tempo during the overlap and smoothly releases it afterward using the transmitted-audio clock, so pause/buffering freeze recovery. Stereo channels pass through the same processor. The media-time clock accounts for tempo/rate changes for queue timing and linked screens. The DSP is bundled Java code and requires no separate native audio installation; large manual changes can sound less natural than the small changes used by AutoMix.

The jukebox's **Screen** settings show the current video FPS limit and server maximum (`[screen].fps`). Choose a preset or use ±1 to set any rate from 1 FPS to the server maximum, or select **Server default** to follow the server setting. Each screen saves its choice across restarts. Changes apply during playback by restarting the video decoder at the current audio position; audio keeps playing. Sources with a lower frame rate retain their original cadence.

Subtitles for Jellyfin videos appear as a fixed TextDisplay over the lower part of the item-frame screen (Paper 1.19.4+). Open **Screen → Subtitles** to turn captions on/off, use automatic selection, or choose a language/SDH/forced track. Track changes do not restart playback. Text-based subtitles are converted by Jellyfin to SRT; image subtitles such as PGS/DVD require a text alternative.

### Spotify and Apple Music playlists

Use `/disc playlist <playlist-share-link> [shuffle|reverse] [overwrite]`, then right-click a chest above a jukebox with blank discs as usual. Spotify playlist URLs (including regional links and `spotify:playlist:ID`) and public Apple Music catalog playlist URLs are supported. Imports preserve order and duplicates and skip podcasts, local files, and unavailable catalog entries. Optional API imports follow all pages up to 1,000 songs. Spotify and Apple Music commands initially load only song metadata. Right-clicking the chest matches only as many songs as there are eligible blank discs, after applying shuffle or reverse. Already burned discs are preserved by default. Add `overwrite` to include them, for example `/disc playlist <link> shuffle overwrite`; changes to the selected blank slots during matching require a retry. Each selected song is searched on YouTube and the first result supplies the playable disc URL; matches are best effort and may be a different recording. YouTube playback must already work on the server. No subscription audio or previews are streamed from either catalog. A failed match aborts the import before any discs are changed.

Public playlist imports work by default without API tokens or a Lavalink server. They read the metadata on Spotify’s public embed and Apple Music’s public webpage. These unofficial webpage formats can change. Spotify’s embed exposes at most 100 entries; the command warns when this limit is reached and imports only that preview. Apple imports the songs exposed by its public page and warns if the page advertises more songs than it supplies. Private or region-blocked playlists cannot be read anonymously.

For full API pagination, optionally configure these in `discs.toml` and run `/disc reload`:

```toml
[playlist_sources]
spotify_access_token = ""
apple_music_developer_token = ""
```

Alternatively set `SPOTIFY_ACCESS_TOKEN` and/or `APPLE_MUSIC_DEVELOPER_TOKEN` in the server environment before starting it; nonempty environment values take precedence. Keep credentials server-side. The optional Spotify API mode requires a **user OAuth access token**, with playlist read permissions for the selected playlist; client-credentials tokens do not grant user playlist access. API app mode and playlist ownership/access restrictions still apply. Access tokens expire: replace the value and reload when necessary; automatic OAuth login and refresh are not included. See [Spotify authorization](https://developer.spotify.com/documentation/web-api/tutorials/code-flow) and [playlist item access](https://developer.spotify.com/documentation/web-api/reference/get-playlists-items). The optional Apple Music API mode requires a developer JWT from a MusicKit-enabled developer account; use a country-specific public catalog playlist link such as `https://music.apple.com/ca/playlist/name/pl.ID`. Private library playlists are not supported. See [Apple Music developer tokens](https://developer.apple.com/documentation/applemusicapi/generating-developer-tokens). Expired tokens, inaccessible playlists, and API rate limits produce a setup/access error instead of silently importing an incomplete page.

### Manage holograms

Use `/disc hologram queue status` to check the queue display's visibility and offset. Replace `queue` with `main` or omit it for the playback display. Look at the jukebox or its queue container when several are nearby.

- `/disc hologram queue hide` and `/disc hologram queue show` leave the playback display unchanged.
- `/disc hologram queue edit` starts the stick editor. Finish with `/disc hologram done`.
- `/disc hologram queue move up 0.5` moves the queue display half a block. Omitting the amount moves it a quarter block.
- `/disc hologram queue offset 0 1 -0.5` sets an exact offset. Each axis stays within 24 blocks of the default position, as in the stick editor. Use `/disc hologram queue reset` to restore the position without changing visibility.

Open jukebox controls → **Manage holograms** to toggle the main playback hologram and queue hologram independently. The queue display sits above the playback display and shows up to five tracks in chest order, marking the current song and counting remaining entries. Shuffle may play tracks in a different order. Queue displays appear only while a chest queue is playing. Use **Move main hologram** or **Move queue hologram** to position them independently. Each also has its own reset button. Visibility choices are saved per jukebox across restarts and carried with saved jukebox items.

Playback pauses when its chunk unloads. Within the same server session, reloading the chunk resumes the inserted disc or current chest-queue song at its saved position, retaining pause state even with looping disabled. If a queued disc moved to another chest slot, it is located again before resuming; a removed or replaced disc is not resumed. Non-seekable streams reconnect without a saved seek position. Resume snapshots are kept in memory and do not survive a server restart or plugin reload.

When AutoMix is enabled for a chest queue, the playback hologram and controls show its current analysis status. A sparkle means a confident beat-compatible transition is ready; an uncertain beat, incompatible tempos, unavailable intro analysis, or failed preload is explained explicitly. AutoMix still uses a smooth fade when it cannot beat-match. Enable it in **Mixing → Enable AutoMix**; it is off by default. Enabling it after a normal preload reruns that preload with intro analysis. A next-song preload failure leaves the disc intact while current playback continues. The queue retries it through normal playback when selected and stops if playback fails.

For an uncertain next-song intro, AutoMix continues scanning eight-second sections up to 60 seconds into the song, with a 20-second wall-time budget. A confident later beat can supply a cue past the slow intro when tempos match; otherwise the transition retains the original intro and uses a smooth fade. Later cues leave enough audio for the incoming fade.

The current song also keeps listening past uncertain sections: after eight seconds without a reliable beat, live analysis starts a fresh window. Later rhythm can enable a beat match without seeking or interrupting the current song. Confident estimates retain the normal rolling window and tempo stabilization.

Confident AutoMix matches now use a 16-beat overlap (bounded to 16 seconds and shorter for short tracks), beat-aligned incoming cues, and a smooth equal-power volume curve. During the middle 30% of a matched overlap, a smoothed low-shelf cut hands bass from the outgoing song to the incoming song. User EQ settings remain separate and the incoming bass returns fully after the transition. Uncertain matches retain short fades without bass cuts. This is beat-based mixing, not harmonic-key or musical-phrase detection.

AutoMix compares all analyzed eight-second sections in the next song’s first minute, even when its intro already has a beat. It ranks compatible sections by beat confidence, required tempo adjustment, and energy similarity, with a preference for earlier cues. A later cue is selected only for a meaningful improvement and must leave enough time for the overlap. If nothing matches, the original intro remains the fallback.

Seeking within the current song preserves an already announced AutoMix transition and next-song cue. Live beat analysis still clears stale samples after seeking, but its temporary uncertainty does not discard the committed plan. Changing the song pair or speed/tempo, or disabling AutoMix, can reset the plan.

Song playback conservatively trims digital silence from the beginning and ending of seekable, finite tracks. Detection uses a separate unmodified decoder, examines at most 15 seconds at each edge with an eight-second total scan budget, and caches up to 256 track results. Only all-zero decoded PCM frames count as completely silent; quiet music and internal pauses remain intact. Incomplete tail scans leave the original ending unchanged, and live streams are not scanned. Timeline positions retain original song timestamps; the playable ending and seek bounds reflect detected trimming.

Beat-matched transitions now gradually move both songs toward a shared tempo during the first 35% of the overlap, retaining their matched beat-rate ratio. The faster song slows and the slower song speeds up, with each automatic adjustment bounded to ±8% and pitch preserved. The shared tempo holds through the bass handover; after the overlap, the incoming song eases back to its configured tempo over four seconds. Uncertain matches do not apply this tempo ramp.

Crossfade envelopes bring the incoming track up early and hold both tracks at equal-power blend levels through the middle before fading out the outgoing track. Beat-matched transitions hold that overlap across the middle 40% (including the bass handover); ordinary fades hold it across the middle 20%. Existing per-track loudness attenuation still applies.

AutoMix may mix out before the ending during the last third of a song, bounded to its last 45 seconds. It requires strong beat estimates, a close tempo match, and similar energy for the selected next-song section. It schedules four beats ahead, leaves room for the full blend, and must finish at least four seconds before the original transition point. The ready status shows **mix out at** for an earlier exit; that decision remains committed.

Low-pass and high-pass filters are available in **Audio effects** as cutoff-cycle buttons, or with `/disc effect lowpass <20-20000|off>` and `/disc effect highpass <20-20000|off>` (cutoffs in Hz). Low-pass removes treble; high-pass removes bass. Both can be combined and are saved with jukebox settings. Beat-matched AutoMix transitions also sweep an incoming high-pass open and an outgoing low-pass closed. Temporary sweeps reset after the transition and preserve the manually selected cutoffs. Unmatched fades do not apply automatic sweeps.

## Handheld jukeboxes

Craft a portable jukebox with seven copper nuggets, one amethyst shard, and one jukebox:

```text
Copper Nugget | Jukebox       | Copper Nugget
Copper Nugget | Amethyst Shard | Copper Nugget
Copper Nugget | Copper Nugget | Copper Nugget
```

The crafted item is an amethyst shard named **Handheld Jukebox**. Right-click it to open the same playback dialog style as a placed jukebox. Choose **Open Queue** to manage its own track inventory.
The queue is a plain **18-slot chest inventory** containing real burned music discs. Put discs
in, take them out, shift-click, use hotbar keys, or drag them just as in a chest. Adding a
disc moves it out of your inventory; taking it back returns the same item with its original
material and metadata. There are no queue buttons or placeholder discs. Playback follows
slot order. Removing the currently playing disc stops playback; moving it to another slot
preserves the selection. Skipping while paused keeps the next disc paused. Skips and queue edits
preserve the current shuffle pass. Close the chest and right-click the device again to return to controls.

The playback dialog provides play/pause, skip, stop, seeking, loop/shuffle, volume, and the
same audio-effects and equalizer menus as a placed jukebox. Volume, queue modes, and effects
are saved on the device. World links belong to placed jukeboxes.

Keep the device **anywhere in your player inventory**, including the offhand: audio follows
the holder. Dropping it, putting it in an external container, dying, or disconnecting stops
playback. The device cannot be moved or dropped while its queue is open; close the queue
first. Closing the interface leaves music playing. Goat horns keep their separate playback
state and duration rules. Nearby listeners use the installed Plasmo Voice or Simple Voice
Chat integration and the configured horn listening distance.

Older queues only stored copied track references. On first opening the new chest, those
entries become burned Cat discs because the original disc materials were not recorded.
Entries exceeding 18 are returned to your inventory, or dropped at your position if full.
Newly stored discs always preserve their original items.

Queues, volume, and selected track are saved on each item and travel with it; playback
does not automatically resume after reconnecting or restarting. Separately crafted devices
receive independent identities on first use. Separate stacked unused devices before using
them. Crafting is available only on Minecraft versions with copper nuggets and amethyst shards.

All playback and next-song preload errors preserve the disc's burn metadata and settings. A chest queue stops when playback fails, so it does not repeatedly retry its failed discs. Retry playback after fixing the error. Use `/disc erase` to explicitly remove a burn.

### Playback and OAuth webhooks

Configure a private Discord-compatible webhook in `discs.toml`, then run `/disc reload`:

```toml
[webhook]
url = "https://discord.com/api/webhooks/ID/SECRET"
cooldown_seconds = 60
auto_youtube_oauth = true
```

An empty URL disables delivery and automatic authorization. Playback failures and next-song preload failures are logged asynchronously with duplicate suppression. On explicit YouTube token rejection/expiry, automatic OAuth requests a replacement authorization and posts the Google verification URL and pairing code to the webhook. Complete that prompt using the intended account; the replacement token is saved automatically and a success notification follows. Retry playback afterward. `/disc oauth force` still starts authorization manually, and its pairing prompt is also posted. Bot checks, sign-in requests without explicit token rejection, generic client failures and rate limits do not trigger replacement OAuth. The yt-dlp backend does not use the Java OAuth flow.

Use a private admin channel: a pairing code can authorize this server to use the account you choose. Access/refresh tokens, device codes, passwords, and private source URLs are not included. Error notifications redact credential assignments and URLs, and Discord mentions are disabled. Existing saved credentials remain on disk until replacement authorization succeeds. Repeated pairing starts are suppressed for 15 minutes; delivery has a bounded queue, HTTP timeouts, and no redirect following. Failed deliveries warn in the server console without printing the webhook URL.

Jellyfin browsing groups TV episodes under their show. Click a show to open its episodes in numeric season/episode order (including season 0 specials), then click an episode to burn it. Episode lists support pagination and scoped search; **Back to library** restores the library page and filter. Both the dialog and chest views support show navigation.

The Fabric screen companion supports higher-resolution video independently of vanilla map tiles. Set `[screen].companion_resolution` in `discs.toml` to `map`, `720p`, `1080p` (default), or `source` (up to 4K). Video preserves its aspect ratio and source detail without upscaling. Settings apply to newly started playback. Install the updated companion and server together; older companions use vanilla maps. Higher resolution increases server processing, memory, and network use.

Set `[screen].max_resolution` to `map`, `720p`, `1080p` (default), or `source` (up to 4K) to cap the decoded video resolution for both item-frame maps and companion clients, regardless of the number of item frames. This cap is applied in addition to `companion_resolution`.

Set `[screen].map_size_limit` to a size such as `8x5` to limit the vanilla map display to a centered 8-by-5 area; the remaining outer frames show black letterboxing. This does not prevent large screens from being created. Companion users see the full screen, so install the [screen companion](screen-companion/README.md) to view larger screens.

The [companion's optional voice sync](screen-companion/README.md#voice-playback-sync) uses Simple Voice Chat or Plasmo Voice playback timing to align video to the audio you hear. Install the updated server plugin and companion 0.1.4 together. Linked screens normally prebuffer for up to 500 ms at startup and after seeking. When someone is watching a capped Jellyfin video, including on vanilla maps, the plugin allows up to 10 seconds for the voice queue, first video frames and next compressed segment to load. When starting a movie from the beginning, buffered companions can receive the opening pictures just before the first voice packet. That lead stays within the same 10-second limit. The server adjusts the video lead from an initial 200 ms within a default range of 75–500 ms. If pictures keep arriving late, the server sends fewer independent frames to that viewer and gradually restores the frame rate as the connection recovers. Set `[screen].companion_adaptive_sync = false` to disable prebuffering and adaptive delivery. The voice mod still handles audio, proximity and physical stereo.

Players without the companion see a download notice on oversized screens. Set `[screen].companion_download_url` to your own HTTP or HTTPS download page, or leave it blank to hide the button. By default it opens the GitHub build workflow. Download the universal companion artifact from a successful run.

Companion video now uses low-latency H.264 by default, with `[screen].companion_codec = "h264"` and `companion_bitrate_kbps = 4000`. FFmpeg must include `libx264`; encoder failures fall back to JPEG. Set the codec to `jpeg` for independent frames. The companion bundles a pure Java decoder, so no client FFmpeg installation is required. H.264 reduces repeated image data but uses client CPU for software decoding. Both jars must use protocol v5; older companions receive vanilla maps. Settings apply to newly started playback. See [companion streaming details](screen-companion/README.md#h264-streaming).

### Find nearby playing jukeboxes

Use `/disc nearby [radius] [page]` to locate placed jukeboxes around your current position. The default radius is 64 blocks; choose 1–256, for example `/disc nearby 128`. Results list custom playback (including chest queues and paused tracks) and playing vanilla jukeboxes in your current world, nearest first, with XYZ coordinates, distance, state, and track name. Click coordinates to copy them; lists longer than ten entries have clickable page controls. Hidden jukeboxes above and below you are included within the three-dimensional radius.

The search only inspects already-loaded chunks and does not load additional chunks. It is operator-only by default; grant `vc.addon.discs.nearby` or `pv.addon.discs.nearby` to allow other players to use it. The command does not stop playback or move the player.

### Restart playback without losing your place

Open placed or handheld jukebox controls and choose **Restart playback**. The old decoder and voice channels are stopped and cleaned up before fresh playback starts. Seekable tracks resume at the last transmitted media position with pause state, volume, EQ/effects, and visualizer/light analysis settings preserved. Linked screens restart at the same saved media position. Live/non-seekable streams reconnect without seeking.

Chest and handheld queues retain the selected song, loop/shuffle settings, and shuffle history. Restarting a chest queue ends an in-progress crossfade and rebuilds its next-song analysis without advancing the queue. If an incoming song has not produced audio yet, the still-audible outgoing song is resumed. Speaker links and other saved jukebox settings remain attached. Stop, eject, or disc replacement during a restart prevents an old playback request from reappearing.

Shulker boxes (all colors) can be placed above jukeboxes and used like chest queues: playlist burning, disc insertion, hopper input, playback controls, and chunk resume are supported. Sneak-click to open the box.

### Theatre lights

Open jukebox controls → **Lights → Configure theatre lights** to receive a temporary, reusable `minecraft:light` tool for that jukebox. Right-click a surface to place a free level-15 light beside it, or right-click air to place one four blocks ahead. Existing light blocks can also be linked. Theatre lights can be anywhere in the same world, with up to 1,024 total linked lights per jukebox; placement respects build protection. Use slot 9 to unlink a light, then click the jukebox or sneak-right-click air to finish. Theatre mode borrows only slots 1 and 9. Both light editors restore your hotbar and selected slot when you finish or after three minutes of inactivity.

Theatre lights fade to level 0 over three seconds of playback and brighten back to their original level on pause, stop, or the end of a queue. They stay dark across queue tracks/crossfades while playback continues. Links survive restarts and travel with saved jukebox settings. Unlinking, shutdown, and chunk unload restore the saved brightness; replaced blocks are left alone. Requires Minecraft 1.17+ and the existing play/control permissions. Beat-reactive lights remain available through **Configure lights**.

### Jellyfin audio tracks

During movie, episode, or music-video playback, open jukebox controls → **Audio track** to choose a language or commentary track. **Automatic / default** restores Jellyfin's default. Switching preserves pause, volume, effects, and speaker settings. The screen keeps the video it already buffered and resumes at the same position when the new audio is ready. Selecting the current track again leaves playback uninterrupted. Seek and decoder clones retain the selection for the current playback. Wait for an active crossfade to finish before switching. Each new queue song uses its own default audio.

Some Jellyfin servers ignore track selection on their audio-only route. For an explicit selection with a video cap active, the plugin requests stereo Opus in a separate Matroska stream to minimize silence when switching or reconnecting. Jellyfin also encodes a small 1 FPS video track in this stream to save bandwidth. The voice decoder discards that track. The picture on the screen keeps its normal quality and frame rate. With `/disc jellyfin cap off` or if the server rejects this extra transcode, the audio request uses stereo AAC, copies the original video and uses more bandwidth. Authentication stays in the request headers.

Individual Spotify track links (including `spotify:track:` URIs) and Apple Music song share links can be burned with `/disc burn <song-link> [label]`. For Apple Music album links, keep the `?i=...` song selection. Like playlist imports, these read public metadata and burn a playable YouTube search match; public page availability and match accuracy can vary. No Spotify or Apple Music subscription audio is streamed.

Wind charges, including breeze wind charges, no longer stop custom jukebox playback or container queues when triggering blocks.

Silence boundary scans share in-progress work for the same song and retain up to 256 results with least-recently-used eviction. Queue and autoplay preparation scan ahead. An uncached interactive play starts immediately while its scan runs in the background; a completed scan can trim its ending without seeking the current playback. Start trimming applies when boundaries are already available from preparation or the cache.
