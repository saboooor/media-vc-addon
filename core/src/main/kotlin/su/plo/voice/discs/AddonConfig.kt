package su.plo.voice.discs

import su.plo.config.Config
import su.plo.config.ConfigField
import su.plo.config.provider.ConfigurationProvider
import su.plo.config.provider.toml.TomlConfiguration
import su.plo.slib.api.server.McServerLib
import su.plo.voice.api.server.PlasmoVoiceServer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI

@Config
class AddonConfig {
    @Config
    class WebhookConfig {
        @ConfigField(comment = "Private Discord-compatible webhook URL for playback failures and OAuth notifications. Empty disables delivery. Treat this URL as a secret.")
        var url = ""
        @ConfigField(comment = "Minimum seconds between repeated notifications of the same issue (1..3600).")
        var cooldownSeconds = 60
        @ConfigField(comment = "Start replacement YouTube OAuth only on explicit token rejection/expiry (not bot checks, rate limits or generic client failures) and post its verification URL and pairing code. Use a private admin channel. Tokens are never posted. Applies only while a webhook URL is configured.")
        var autoYoutubeOauth = true
    }
    @ConfigField
    var webhook = WebhookConfig()


    @Config
    class PlaylistSourcesConfig {
        @ConfigField(comment = "Optional Spotify user OAuth access token for full API pagination. Leave empty to read public playlist pages without setup. Environment override: SPOTIFY_ACCESS_TOKEN.")
        var spotifyAccessToken = ""
        @ConfigField(comment = "Optional Apple Music developer JWT for API pagination. Leave empty to read public playlist pages without setup. Environment override: APPLE_MUSIC_DEVELOPER_TOKEN.")
        var appleMusicDeveloperToken = ""
    }
    @ConfigField
    var playlistSources = PlaylistSourcesConfig()

    @ConfigField
    var sourceLineWeight = 10

    @ConfigField(
        comment = """
            Enables debug logging (such as track start/end location and cause).
            Also enabled automatically if Plasmo Voice debug is enabled.
        """
    )
    var debug = false

    @ConfigField(
        comment = """
            The default volume. Volume is configured on the client side
            and can be adjusted via the mod settings.
        """
    )
    var defaultSourceLineVolume = 0.5

    @ConfigField(
        comment = """
            Add enchantment glint to custom discs.
        """
    )
    var addGlintToCustomDiscs = false

    enum class LoreMethod {
        DISABLE,
        REPLACE,
        APPEND
    }
    @ConfigField(
        comment = """
            The method for creating/removing a lore on burning/erasing the discs:
            
            DISABLE — Disables any lore manipulations on burn/erase.
            REPLACE — Replaces the whole lore with a string containing the song name on burn, and removes the lore completely on erase.
            APPEND — Adds a new line to the end of the lore on burn, and removes the last line on erase.
            
            Default is REPLACE.
        """
    )
    val burnLoreMethod = LoreMethod.REPLACE

    @ConfigField(
        comment = """
            Uses mono sources to play tracks.
            Quality is worse, but they will now have panning.
            
            Conversion happens on client side, so there is no server overhead.
        """
    )
    val monoSources: Boolean = false

    @ConfigField(
        comment = """
            HTTP/HTTPS proxy. Valid formats:
            http://user:password@ip:port
            https://user:password@ip:port
        """,
        nullComment = "http_proxy = \"http://user:password@ip:port\""
    )
    var httpProxy: String? = null

    @Config class GoatHornConfig {

        @ConfigField(
            comment = """
                Enable goat horns.
                Allows burning audio onto the goat horn using /disc burn.
                When a custom goat horn is used, the audio will be loaded and attached to the player.
                Use /disc cancel to stop the goat horn audio from playing.
            """
        )
        val enabled: Boolean = false

        @ConfigField(
            comment = """
                Visualizes the distance to the player who used a custom goat horn.
                Visualization will be seen only by players with "Visualize Voice Distance" enabled.
            """
        )
        val visualizeDistance: Boolean = true

        @ConfigField(
            comment = """
                Goat horn distance.
            """
        )
        val distance: Short = 15

        @ConfigField(
            comment = """
                Goat horn maximum audio duration in seconds.
                Set to 0 to disable duration limit.
            """
        )
        val maxDurationSeconds: Int = 200
    }

    @ConfigField
    val goatHorn: GoatHornConfig = GoatHornConfig()

    @Config class DistanceConfig {

        @ConfigField(
            comment = """
                Visualizes the distance to the player who inserted a custom disc into the jukebox.
                Visualization will be seen only by players with "Visualize Voice Distance" enabled.
            """
        )
        var visualizeDistance: Boolean = true

        @ConfigField(
            comment = """
                Distance if 'enable_beacon_like_distance_amplification' is set
                to false.
            """
        )
        var jukeboxDistance: Short = 65

        @ConfigField(
            path = "enable_beacon_like_distance_amplification",
            comment = """
                With this option enabled you can build a beacon-like pyramid
                under a jukebox to change the distance of the sound.
            """
        )
        var enableBeaconLikeDistance = false

        @ConfigField(
            path = "beacon_like_distances",
            comment = """
                The first element is the distance without any pyramid layers.
                You can add as much layers as you want. Even more or less
                than the vanilla beacon, but at least one layer is required.  
            """
        )
        var beaconLikeDistanceList: List<Short> = listOf(12, 24, 32, 48, 64)
    }

    @ConfigField
    val distance = DistanceConfig()

    @Config
    class HttpSourceConfig {
        @ConfigField(
            comment = """
                Only allow links from trusted sources. You can disable this if
                the server IP is public and leaking it is not a problem.
            """
        )
        val whitelistEnabled = true
        @ConfigField
        val whitelist = listOf(
            "dropbox.com",
            "dropboxusercontent.com"
        )
    }

    @ConfigField
    val httpSource = HttpSourceConfig()

    @Config
    class YouTubeSourceConfig {
        @ConfigField(comment = "YouTube backend: lavaplayer (built in) or yt-dlp (external executable and optional PO-token provider). Restart after changing.")
        var backend: String = "lavaplayer"

        @ConfigField(comment = "yt-dlp executable for the yt-dlp YouTube backend, shared by audio and screen video.")
        var ytdlpPath: String = "yt-dlp"

        @ConfigField(comment = "Optional explicit yt-dlp config file for proxy, cookies or PO-token provider options. Other yt-dlp config files are ignored. Empty uses yt-dlp defaults and automatic provider plugin discovery. Restart after changing.")
        var ytdlpConfig: String = ""

        @ConfigField(
            comment = """
                If you see a error like "Sign in to confirm you're not a bot",
                you can try using YouTube oauth2 authorization.

                On the first start with authorization enabled,
                you will see "OAUTH INTEGRATION" in your console.
                Follow the instructions in this prompt.
                If you do everything right, you will see "Token retrieved successfully" in your console.
                OAuth is not a guaranteed fix for bot checks or server IP restrictions;
                the refresh token will be stored in "vc-addon-discs/.youtube-token" after successful authorization.
            """
        )
        val useOauth2: Boolean = false

        @ConfigField(
            comment = """
                https://github.com/lavalink-devs/youtube-source?tab=readme-ov-file#using-a-potoken
               
                You don't need to specify a poToken if using oauth2, and vice versa.
                If poToken is specified, oauth2 will be disabled.
            """,
            nullComment = """
                [youtube_source.po_token]
                token = "paste your po_token here"
                visitor_data = "paste your visitor_data here"
            """
        )
        val poToken: PoToken? = null

        @ConfigField(
            comment = """
                https://github.com/lavalink-devs/youtube-source?tab=readme-ov-file#using-a-remote-cipher-server
            """,
            nullComment = """
                [youtube_source.remote_cipher]
                url = "http://localhost:8001"
                password = "your_secret_password"
            """
        )
        val remoteCipher: RemoteCipher? = null

        @ConfigField(
            comment = """
                You can check available clients here: https://github.com/lavalink-devs/youtube-source?tab=readme-ov-file#available-clients
            """,
            nullComment = """
                clients = ["MUSIC", "ANDROID_VR", "WEB", "WEBEMBEDDED", "TV", "TVHTML5_SIMPLY"]
            """
        )
        val clients: List<String>? = null

        @Config
        class PoToken {
            @ConfigField
            val token: String = ""

            @ConfigField
            val visitorData: String = ""
        }

        @Config
        class RemoteCipher {
            @ConfigField
            val url: String = ""

            @ConfigField
            val password: String = ""
        }
    }

    @ConfigField
    var youtubeSource = YouTubeSourceConfig()

    @ConfigField
    var localSource = LocalSourceConfig()

    @Config
    class LocalSourceConfig {
        @ConfigField(
            comment = """
                Enable local source. Local source allows to load audio files from specified "path" folder.
                
                Example format:
                file://test.mp3
                local://test.mp3
            """
        )
        val enabled = false

        @ConfigField(comment = """
            Path used as a root to resolve audio files.
            If path is empty, "local" folder inside addon's plugin folder will be used ("plugins/vc-addon-discs/local").
        """)
        val path = ""
    }

    @Config
    class BurnableTag {
        @ConfigField(
            comment = """
                With this option you can only burn discs that have a special NBT
                tag. You can use this to add a custom way of getting burnable
                discs, like buying for in-game currency, or crafting.
            """
        )
        var requireBurnableTag = false
        @ConfigField(
            comment = """
                Enable a recipe for burnable discs. It's a shapeless craft.
                By default you need a disc + 4 diamonds to get a burnable disc.
                You can configure recipe item and cost. 
            """
        )
        var enableDefaultRecipe = false
        @ConfigField
        var defaultRecipeItem = "minecraft:diamond"
        @ConfigField
        var defaultRecipeCost = 4
        @ConfigField(
            comment = """
                A lore that will be added to a burnable disc crafted with the
                default recipe.
            """
        )
        var defaultRecipeLore = "Burnable"
    }

    @ConfigField
    val burnableTag = BurnableTag()

    @Config
    class ScreenConfig {
        @ConfigField(comment = "Enable item frame music video screens")
        var enabled: Boolean = true

        @ConfigField(comment = "Framerate for video playback on item frame screens (e.g. 10-20 FPS)")
        var fps: Int = 15

        @ConfigField(comment = "Enable stable ordered dithering for smoother screen colors and gradients")
        var dithering: Boolean = true

        @ConfigField(comment = "Dithering pattern: 'ign' (interleaved gradient / blue-noise, prevents distance moire) or 'bayer' (classic 4x4 grid)")
        var ditherMode: String = "ign"

        @ConfigField(comment = "Automatically reduce dithering strength as viewers move away from the screen to prevent distance moire artifacts")
        var distanceAdaptiveDithering: Boolean = true

        @ConfigField(comment = "Send full-color video to negotiated Fabric screen companion clients")
        var companionRgb: Boolean = true

        @ConfigField(comment = "Companion JPEG quality, 40-95. Higher uses more network bandwidth")
        var companionQuality: Int = 85

        @ConfigField(comment = "Companion resolution: map, 720p, 1080p, or source (up to 4K). Source content is never upscaled; settings apply to new playback")
        var companionResolution: String = "1080p"

        @ConfigField(comment = "Maximum video resolution for both item-frame maps and companion clients: map, 720p, 1080p, or source (up to 4K). Source content is never upscaled; settings apply to new playback")
        var maxResolution: String = "1080p"

        @ConfigField(comment = "Maximum vanilla map display area as columns x rows, for example '8x5'. Outer frames show black letterboxing. Set to '0x0' to use the full screen. Companion clients always see the full screen.")
        var mapSizeLimit: String = "0x0"

        @ConfigField(comment = "Companion video codec: h264 (native FFmpeg libx264) or jpeg. Artwork uses JPEG. Applies to new playback")
        var companionCodec: String = "h264"

        @ConfigField(comment = "H.264 maximum bitrate in kilobits/second per screen (256-20000); default 4000")
        var companionBitrateKbps: Int = 4000

        @ConfigField(comment = "Buffer linked video ahead of voice playback for compatible companions")
        var companionAdaptiveSync: Boolean = true

        @ConfigField(comment = "Initial video lead in milliseconds, bounded by the minimum and maximum")
        var companionInitialLeadMs: Int = 200

        @ConfigField(comment = "Minimum adaptive video lead in milliseconds (40-500)")
        var companionMinLeadMs: Int = 75

        @ConfigField(comment = "Maximum adaptive video lead in milliseconds (up to 500)")
        var companionMaxLeadMs: Int = 500

        @ConfigField(comment = "Ordered dithering strength in RGB levels (0-32; 0 disables, default 12). Higher values add more visible texture")
        var ditherStrength: Int = 12

        @ConfigField(comment = "Maximum distance in blocks for players to receive video map updates")
        var maxDistance: Int = 48

        @ConfigField(comment = "Path to ffmpeg executable on server (can be 'ffmpeg', or a relative path like 'plugins/vc-addon-discs/bin/ffmpeg')")
        var ffmpegPath: String = "ffmpeg"

        @ConfigField(comment = "Web link for the Screen Companion download button. Leave blank to hide the button.")
        var companionDownloadUrl: String = "https://github.com/saboooor/media-vc-addon/actions/workflows/build.yml"

        @ConfigField(comment = "Automatically download static portable FFmpeg into plugins/vc-addon-discs/bin/ffmpeg if not found on the server")
        var autoInstallFfmpeg: Boolean = true

        @ConfigField(comment = "Path to yt-dlp executable on server (used as YouTube video resolver if present)")
        var ytdlpPath: String = "yt-dlp"
    }

    @ConfigField
    var screen = ScreenConfig()

    /** Keep settings whose consumers are initialized only during startup. */
    fun preserveRestartSettings(current: AddonConfig) {
        sourceLineWeight = current.sourceLineWeight
        defaultSourceLineVolume = current.defaultSourceLineVolume
        httpProxy = current.httpProxy
        youtubeSource = current.youtubeSource
        localSource = current.localSource
        burnableTag.enableDefaultRecipe = current.burnableTag.enableDefaultRecipe
        burnableTag.defaultRecipeItem = current.burnableTag.defaultRecipeItem
        burnableTag.defaultRecipeCost = current.burnableTag.defaultRecipeCost
        burnableTag.defaultRecipeLore = current.burnableTag.defaultRecipeLore
    }

    companion object {
        fun loadConfig(
            server: PlasmoVoiceServer?,
            dataFolder: File? = null,
            registerLanguages: Boolean = true,
        ): AddonConfig {
            val addonFolder = if (server != null) {
                getAddonFolder(server.minecraftServer)
            } else {
                dataFolder ?: File("plugins/vc-addon-discs")
            }

            if (server != null && registerLanguages) {
                try {
                    server.languages.register(
                        URI.create("https://github.com/plasmoapp/plasmo-voice-crowdin/archive/refs/heads/addons.zip").toURL(),
                        "server/discs.toml",
                        { resourcePath: String -> getLanguageResource(resourcePath)
                            ?: throw Exception("Can't load language resource") },
                        File(addonFolder, "languages")
                    )
                } catch (_: Throwable) {}
            }

            val configFile = File(addonFolder, "discs.toml")

            return toml.load<AddonConfig>(AddonConfig::class.java, configFile, false)
                .also { toml.save(AddonConfig::class.java, it, configFile) }
        }

        @Throws(IOException::class)
        private fun getLanguageResource(resourcePath: String): InputStream? {
            return AddonConfig::class.java.classLoader.getResourceAsStream(String.format("discs/%s", resourcePath))
        }

        private val toml = ConfigurationProvider.getProvider<ConfigurationProvider>(
            TomlConfiguration::class.java
        )

        private fun getAddonFolder(minecraftServer: McServerLib): File =
            File(minecraftServer.configsFolder, "vc-addon-discs")
    }
}

