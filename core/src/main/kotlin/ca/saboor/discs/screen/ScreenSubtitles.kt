package ca.saboor.discs.screen

import ca.saboor.discs.utils.extend.suspendSyncAt
import kotlinx.coroutines.*
import net.kyori.adventure.text.Component
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.plugin.java.JavaPlugin
import org.koin.core.component.inject
import su.plo.voice.api.server.PlasmoVoiceServer
import su.plo.voice.discs.utils.PluginKoinComponent
import su.plo.voice.discs.utils.extend.*

/** A fixed plane just in front of the map wall, never a player-facing hologram. */
class ScreenSubtitles(private val screen: Screen, private val player: VideoPlayer) : PluginKoinComponent {
    private val plugin: JavaPlugin by inject()
    private val scope: CoroutineScope by inject()
    private val voiceServer: PlasmoVoiceServer? by getterOrNull()
    private val location = screen.getCenterLocation()?.apply {
        add(screen.facing.modX * 0.09, -screen.rows / 2.0 + 0.15, screen.facing.modZ * 0.09)
        yaw = when (screen.facing.name) { "NORTH" -> 180f; "EAST" -> 270f; "WEST" -> 90f; else -> 0f }
    }
    internal data class Chunk(val world: String, val x: Int, val z: Int)
    internal val chunk = location?.let { Chunk(screen.worldName, it.blockX shr 4, it.blockZ shr 4) }
    @Volatile private var closed = false
    @Volatile private var display: Entity? = null
    @Volatile private var lastText = ""
    private var job: Job? = null

    @Volatile var cues = SubtitleCues.EMPTY
        @Synchronized set(value) {
            field = value
            wake()
        }

    @Synchronized fun start() {
        if (closed) return
        player.audienceChanged = ::wake
        wake()
    }

    fun onUnload(event: ChunkUnloadEvent) {
        val target = chunk ?: return
        if (target.world == event.world.name && target.x == event.chunk.x && target.z == event.chunk.z) clear()
    }

    @Synchronized private fun wake() {
        if (closed || job?.isActive == true || cues.isEmpty || !player.hasViewers) return
        val location = location ?: return
        val type = runCatching { EntityType.valueOf("TEXT_DISPLAY") }.getOrNull() ?: return
        val textMethod = Class.forName("org.bukkit.entity.TextDisplay").getMethod("text", Component::class.java)
        job = scope.launch {
            while (isActive && !closed) {
                val visible = !cues.isEmpty && player.hasViewers
                val text = if (visible) cues.textAt(player.displayedPositionMs) else ""
                if (text == lastText && (display != null || text.isEmpty())) {
                    if (!visible) synchronized(this@ScreenSubtitles) {
                        if (cues.isEmpty || !player.hasViewers) { job = null; return@launch }
                    }
                    delay(50)
                    continue
                }
                suspendSyncAt(location, voiceServer, plugin) {
                    if (closed) return@suspendSyncAt
                    if (!location.world!!.isChunkLoaded(location.blockX shr 4, location.blockZ shr 4)) return@suspendSyncAt
                    if (text.isEmpty()) { clear(); return@suspendSyncAt }
                    val entity = display?.takeIf { it.isValid } ?: location.world!!.spawnEntity(location, type).also {
                        display = it
                        it.isPersistent = false
                        val cls = Class.forName("org.bukkit.entity.Display")
                        val billboard = Class.forName("org.bukkit.entity.Display\$Billboard")
                        cls.getMethod("setBillboard", billboard).invoke(it, billboard.enumConstants.first { e -> (e as Enum<*>).name == "FIXED" })
                        val textClass = Class.forName("org.bukkit.entity.TextDisplay")
                        textClass.getMethod("setLineWidth", Int::class.javaPrimitiveType).invoke(it, (screen.columns * 32).coerceAtLeast(32))
                        textClass.getMethod("setShadowed", Boolean::class.javaPrimitiveType).invoke(it, true)
                        textClass.getMethod("setSeeThrough", Boolean::class.javaPrimitiveType).invoke(it, false)
                    }
                    textMethod.invoke(entity, Component.text(text))
                    lastText = text
                    if (closed) clear()
                }
                delay(50)
            }
        }
    }
    private fun clear() {
        display?.remove()
        display = null
        lastText = ""
    }
    @Synchronized fun stop(immediate: Boolean = false) {
        closed = true
        player.audienceChanged = null
        job?.cancel()
        val entity = display ?: return
        display = null
        if (immediate) entity.remove()
        else location?.let { scope.launch { suspendSyncAt(it, voiceServer, plugin) { entity.remove() } } }
    }
}
