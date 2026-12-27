package ca.saboor.discs.event

import ca.saboor.discs.PlaybackControls
import ca.saboor.discs.settings.LightMotion
import ca.saboor.discs.utils.LightHotbar
import ca.saboor.discs.utils.PlayerAudience
import ca.saboor.discs.utils.extend.inBatches
import ca.saboor.discs.utils.extend.suspendSyncFor
import ca.saboor.discs.utils.extend.suspendSyncAt
import ca.saboor.discs.visualizer.BassLampEnvelope
import ca.saboor.discs.visualizer.BeaconShutter
import ca.saboor.discs.visualizer.LightBand
import ca.saboor.discs.visualizer.LightBandFrame
import ca.saboor.discs.visualizer.LightPulse
import ca.saboor.discs.visualizer.TheatreLightFade
import ca.saboor.discs.visualizer.LightBlock
import com.google.gson.GsonBuilder
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.Block
import org.bukkit.block.data.Levelled
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.Player
import org.bukkit.event.*
import org.bukkit.event.block.*
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerInteractAtEntityEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.java.JavaPlugin
import org.koin.core.component.inject
import su.plo.voice.api.server.PlasmoVoiceServer
import su.plo.voice.discs.event.JukeboxEventListener
import su.plo.voice.discs.utils.PluginKoinComponent
import su.plo.voice.discs.utils.extend.*

/** Links player-placed lights and restores temporary off-state replacements on release. */
class JukeboxBassLamps(private val jukeboxes: JukeboxEventListener) : Listener, PluginKoinComponent {
    data class Position(val world: String, val x: Int, val y: Int, val z: Int) {
        fun loadedBlock(): Block? {
            val level = runCatching { Bukkit.getWorld(UUID.fromString(world)) }.getOrNull() ?: return null
            return if (level.isChunkLoaded(x shr 4, z shr 4)) level.getBlockAt(x, y, z) else null
        }
        companion object { fun of(block: Block) = Position(block.world.uid.toString(), block.x, block.y, block.z) }
    }
    data class Link(val lamp: Position, val jukebox: Position, val band: LightBand? = LightBand.BASS, val originalData: String? = null, val shutterData: String? = null, val theatre: Boolean = false) {
        // Templates are read-only. Changing a link creates a new instance with fresh caches.
        @Transient @Volatile internal var template: BlockData? = null
        @Transient @Volatile internal var shutterTemplate: BlockData? = null
        @Transient @Volatile private var cachedDistance: Double? = null
        internal val distance: Double get() = cachedDistance ?: run {
            val dx = (lamp.x - jukebox.x).toDouble()
            val dy = (lamp.y - jukebox.y).toDouble()
            val dz = (lamp.z - jukebox.z).toDouble()
            kotlin.math.sqrt(dx * dx + dy * dy + dz * dz).also { cachedDistance = it }
        }
        val blockTypeName: String
            get() {
                val raw = originalData?.substringBefore('[')?.substringAfter(':')
                val mat = raw?.let { name -> Material.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } }
                    ?: LightBlock.original(originalData)?.material
                    ?: lamp.loadedBlock()?.type
                    ?: Material.REDSTONE_LAMP
                return mat.name.lowercase().split('_').joinToString(" ") { it.replaceFirstChar(Char::titlecase) }
            }
    }
    private class Pending(val jukebox: Block, val theatre: Boolean, val band: LightBand,
                          val hotbar: LightHotbar) {
        var timeout: Job? = null
    }
    private val toolKey by lazy { NamespacedKey(plugin, "light_dye_tool") }

    companion object {
        private const val EDIT_TIMEOUT_MS = 180_000L
        fun bandDyeMaterial(band: LightBand): Material = when (band) {
            LightBand.DEEP_BASS -> Material.RED_DYE
            LightBand.BASS -> Material.ORANGE_DYE
            LightBand.LOW_MIDS -> Material.YELLOW_DYE
            LightBand.MID -> Material.LIME_DYE
            LightBand.VOCALS -> Material.CYAN_DYE
            LightBand.HIGHS -> Material.LIGHT_BLUE_DYE
            LightBand.SPARKLE -> Material.MAGENTA_DYE
            LightBand.FULL -> Material.WHITE_DYE
        }

        fun bandFromDyeMaterial(material: Material): LightBand? =
            LightBand.entries.firstOrNull { bandDyeMaterial(it) == material }
    }
    private val plugin: JavaPlugin by inject()
    private val scope: CoroutineScope by inject()
    private val voiceServer: PlasmoVoiceServer? by getterOrNull()
    private val links = ConcurrentHashMap<Position, Link>()
    private val playerEffects by lazy { PlayerLightEffects(plugin, ::refreshPlayerLights) }
    fun lightEffectsEnabled(player: Player) = playerEffects.enabled(player)
    private fun refreshPlayerLights(player: Player) {
        val world = player.world
        val worldId = world.uid.toString()
        val location = player.location
        val range = (plugin.server.viewDistance + 1) * 16.0
        scope.launch {
            val nearby = links.values.filter {
                it.lamp.world == worldId && kotlin.math.abs(it.lamp.x - location.x) <= range &&
                    kotlin.math.abs(it.lamp.z - location.z) <= range
            }
            nearby.groupBy { ChunkKey(worldId, it.lamp.x shr 4, it.lamp.z shr 4) }.values.inBatches { group ->
                val first = group.first().lamp
                val origin = Location(world, first.x.toDouble(), first.y.toDouble(), first.z.toDouble())
                val changes = suspendSyncAt(origin, voiceServer, plugin) {
                    group.flatMap { link ->
                        listOfNotNull(link.lamp, link.shutterData?.let { link.lamp.copy(y = link.lamp.y + 1) })
                    }.mapNotNull { pos -> pos.loadedBlock()?.let { it.location to it.blockData } }
                }
                if (changes.isNotEmpty()) suspendSyncFor(player, voiceServer, plugin) {
                    if (player.isOnline && player.world == world) {
                        changes.forEach { (pos, data) -> player.sendBlockChange(pos, data) }
                    }
                }
            }
        }
    }

    private val pending = ConcurrentHashMap<UUID, Pending>()
    private val falloffs = ConcurrentHashMap<Position, Double>()
    private val motions = ConcurrentHashMap<Position, LightMotion>()
    private val speedPresets = listOf(0.5, 1.0, 1.5, 2.0, 3.0)
    fun isAutoFalloff(jukebox: Block): Boolean = !falloffs.containsKey(Position.of(jukebox))
    fun setAutoFalloff(jukebox: Block, auto: Boolean = true) {
        val pos = Position.of(jukebox)
        if (auto) {
            falloffs.remove(pos)
        } else if (!falloffs.containsKey(pos)) {
            falloffs[pos] = jukeboxes.controlsByBlock[jukebox]?.tempoFalloff() ?: 0.2
        }
    }
    fun isLinking(player: Player) = pending.containsKey(player.uniqueId)
    fun linkedPositions(jukebox: Block) = linkedLights(jukebox).map { it.lamp }
    fun theatrePositions(jukebox: Block) = linkedLights(jukebox).filter { it.theatre }.map { it.lamp }
    fun linkedBands(jukebox: Block) = linkedLights(jukebox).map { it.band ?: LightBand.BASS }
    fun isWaveMode(jukebox: Block) = motion(jukebox).ripple
    fun isChaseMode(jukebox: Block) = motion(jukebox).chase
    fun waveSpeed(jukebox: Block) = motion(jukebox).rippleSpeed
    fun chaseSpeed(jukebox: Block) = motion(jukebox).chaseSpeed
    fun setWaveMode(jukebox: Block, enabled: Boolean = true) { changeMotion(jukebox) { it.copy(ripple = enabled) } }
    fun setChaseMode(jukebox: Block, enabled: Boolean = true) { changeMotion(jukebox) { it.copy(chase = enabled) } }
    fun setWaveSpeed(jukebox: Block, speed: Double) { changeMotion(jukebox) { it.copy(rippleSpeed = speed) } }
    fun setChaseSpeed(jukebox: Block, speed: Double) { changeMotion(jukebox) { it.copy(chaseSpeed = speed) } }
    fun motion(jukebox: Block) = motions[Position.of(jukebox)] ?: LightMotion.DEFAULT
    fun restoreMotion(jukebox: Block, value: LightMotion) {
        value.validate()
        val key = Position.of(jukebox)
        if (value == LightMotion.DEFAULT) motions.remove(key) else motions[key] = value
    }
    fun hasSettings(jukebox: Block): Boolean {
        val key = Position.of(jukebox)
        return falloffs.containsKey(key) || motions.containsKey(key)
    }
    fun unloadSettings(jukebox: Block) {
        val key = Position.of(jukebox)
        falloffs.remove(key)
        motions.remove(key)
    }
    private fun changeMotion(jukebox: Block, change: (LightMotion) -> LightMotion): LightMotion =
        change(motion(jukebox)).also { restoreMotion(jukebox, it) }

    fun toggleWaveMode(jukebox: Block) = changeMotion(jukebox) { it.copy(ripple = !it.ripple) }.ripple
    fun toggleChaseMode(jukebox: Block) = changeMotion(jukebox) { it.copy(chase = !it.chase) }.chase
    private fun nextSpeed(speed: Double) = speedPresets[(speedPresets.indexOf(speed) + 1) % speedPresets.size]
    fun cycleWaveSpeed(jukebox: Block) = changeMotion(jukebox) { it.copy(rippleSpeed = nextSpeed(it.rippleSpeed)) }.rippleSpeed
    fun cycleChaseSpeed(jukebox: Block) = changeMotion(jukebox) { it.copy(chaseSpeed = nextSpeed(it.chaseSpeed)) }.chaseSpeed
    private fun effectiveFalloff(jukebox: Position, controls: PlaybackControls?): Double {
        val manual = falloffs[jukebox]
        if (manual != null) return manual
        return controls?.tempoFalloff() ?: 0.2
    }
    fun falloff(jukebox: Block): Double =
        effectiveFalloff(Position.of(jukebox), jukeboxes.controlsByBlock[jukebox])
    fun setFalloff(jukebox: Block, value: Double) {
        require(value.isFinite() && value in 0.0..1.0)
        falloffs[Position.of(jukebox)] = value
    }
    fun currentBpm(jukebox: Block): Double? = jukeboxes.controlsByBlock[jukebox]?.currentBpm
    private data class LightHighlight(val blockDisplay: Entity?, val textDisplay: Entity?)
    private class HighlightGroup {
        val lamps = ConcurrentHashMap<Position, LightHighlight>()
        var timeout: Job? = null
    }
    private val highlights = ConcurrentHashMap<Position, HighlightGroup>()
    private val blockDisplayType = runCatching { EntityType.valueOf("BLOCK_DISPLAY") }.getOrNull()
    private val textDisplayType = runCatching { EntityType.valueOf("TEXT_DISPLAY") }.getOrNull()

    fun isHighlighting(jukebox: Block): Boolean = !highlights[Position.of(jukebox)]?.lamps.isNullOrEmpty()

    private fun safeRemove(entity: Entity?) {
        if (entity == null) return
        if (Bukkit.isPrimaryThread()) entity.remove()
        else scope.launch {
            suspendSyncFor(entity, voiceServer, plugin) { entity.remove() }
        }
    }

    private fun removeDisplays(highlight: LightHighlight) {
        safeRemove(highlight.blockDisplay)
        safeRemove(highlight.textDisplay)
    }

    private fun removeHighlight(link: Link) {
        highlights[link.jukebox]?.lamps?.remove(link.lamp)?.let(::removeDisplays)
    }

    private fun clearHighlights(group: HighlightGroup) {
        group.timeout?.cancel()
        group.lamps.values.forEach(::removeDisplays)
        group.lamps.clear()
    }

    fun hideHighlights(jukebox: Block) {
        highlights.remove(Position.of(jukebox))?.let(::clearHighlights)
    }

    private fun showHighlight(link: Link, block: Block) {
        val glow = spawnBlockGlow(block, link)
        val label = spawnTextHologram(block, link)
        if (glow == null && label == null) return
        val group = highlights.computeIfAbsent(link.jukebox) { HighlightGroup() }
        group.lamps.put(link.lamp, LightHighlight(glow, label))?.let(::removeDisplays)
    }

    private fun highlightLinks(jukebox: Block) {
        hideHighlights(jukebox)
        for (link in linkedLights(jukebox)) {
            link.lamp.loadedBlock()?.let { showHighlight(link, it) }
        }
    }

    fun toggleHighlights(jukebox: Block, durationMs: Long = 30_000L): Boolean {
        if (isHighlighting(jukebox)) {
            hideHighlights(jukebox)
            return false
        }
        return showHighlights(jukebox, durationMs) > 0
    }

    fun showHighlights(jukebox: Block, durationMs: Long = 30_000L): Int {
        highlightLinks(jukebox)
        // Editing has its own inactivity timer. Only a standalone preview expires here.
        val source = Position.of(jukebox)
        val group = highlights[source] ?: return 0
        group.timeout = scope.launch {
            delay(durationMs)
            if (highlights.remove(source, group)) clearHighlights(group)
        }
        return group.lamps.size
    }

    private fun bandTextColor(band: LightBand): NamedTextColor = when (band) {
        LightBand.DEEP_BASS -> NamedTextColor.RED
        LightBand.BASS -> NamedTextColor.GOLD
        LightBand.LOW_MIDS -> NamedTextColor.YELLOW
        LightBand.MID -> NamedTextColor.GREEN
        LightBand.VOCALS -> NamedTextColor.AQUA
        LightBand.HIGHS -> NamedTextColor.BLUE
        LightBand.SPARKLE -> NamedTextColor.LIGHT_PURPLE
        LightBand.FULL -> NamedTextColor.WHITE
    }

    private fun bandGlowColor(band: LightBand): org.bukkit.Color = when (band) {
        LightBand.DEEP_BASS -> org.bukkit.Color.fromRGB(220, 20, 60)
        LightBand.BASS -> org.bukkit.Color.fromRGB(255, 140, 0)
        LightBand.LOW_MIDS -> org.bukkit.Color.fromRGB(255, 215, 0)
        LightBand.MID -> org.bukkit.Color.fromRGB(50, 205, 50)
        LightBand.VOCALS -> org.bukkit.Color.fromRGB(0, 220, 220)
        LightBand.HIGHS -> org.bukkit.Color.fromRGB(30, 144, 255)
        LightBand.SPARKLE -> org.bukkit.Color.fromRGB(255, 105, 180)
        LightBand.FULL -> org.bukkit.Color.fromRGB(255, 255, 255)
    }

    private fun spawnBlockGlow(block: Block, link: Link): Entity? {
        val type = blockDisplayType ?: return null
        val loc = Location(block.world, block.x.toDouble(), block.y.toDouble(), block.z.toDouble())
        val entity = runCatching { block.world.spawnEntity(loc, type) }.getOrNull() ?: return null
        try {
            entity.isPersistent = false
            entity.isGlowing = true
            val blockData = LightBlock.original(link.originalData) ?: block.blockData
            entity.javaClass.getMethod("setBlock", org.bukkit.block.data.BlockData::class.java).invoke(entity, blockData)
            val glowColor = if (link.theatre) org.bukkit.Color.fromRGB(255, 215, 0) else bandGlowColor(link.band ?: LightBand.BASS)
            runCatching {
                entity.javaClass.getMethod("setGlowColorOverride", org.bukkit.Color::class.java).invoke(entity, glowColor)
            }
            applyBlockDisplayScale(entity, 1.004f, -0.002f)
            return entity
        } catch (_: Throwable) {
            entity.remove()
            return null
        }
    }

    private fun spawnTextHologram(block: Block, link: Link): Entity? {
        val type = textDisplayType ?: return null
        val yOffset = if (block.getRelative(org.bukkit.block.BlockFace.UP).type.isAir) 1.25
            else if (block.getRelative(org.bukkit.block.BlockFace.DOWN).type.isAir) -0.35
            else 0.5
        val loc = Location(block.world, block.x + 0.5, block.y + yOffset, block.z + 0.5)
        val entity = runCatching { block.world.spawnEntity(loc, type) }.getOrNull() ?: return null
        try {
            entity.isPersistent = false
            val band = link.band ?: LightBand.BASS
            val textComponent = Component.text("✦ ", NamedTextColor.GOLD)
                .append(Component.text(if (link.theatre) "Theatre" else band.label, bandTextColor(band)))
                .append(Component.text(" ✦", NamedTextColor.GOLD))
                .append(Component.newline())
                .append(Component.text(link.blockTypeName, NamedTextColor.GRAY))

            Class.forName("org.bukkit.entity.TextDisplay").getMethod("text", Component::class.java)
                .invoke(entity, textComponent)

            val billboardClass = Class.forName("org.bukkit.entity.Display\$Billboard")
            val center = billboardClass.enumConstants.first { (it as Enum<*>).name == "CENTER" }
            entity.javaClass.getMethod("setBillboard", billboardClass).invoke(entity, center)
            entity.javaClass.getMethod("setShadowed", Boolean::class.javaPrimitiveType).invoke(entity, true)

            runCatching {
                entity.javaClass.getMethod("setSeeThrough", Boolean::class.javaPrimitiveType).invoke(entity, true)
            }
            runCatching {
                entity.javaClass.getMethod("setDefaultBackground", Boolean::class.javaPrimitiveType).invoke(entity, false)
            }
            return entity
        } catch (_: Throwable) {
            entity.remove()
            return null
        }
    }

    private fun applyBlockDisplayScale(display: Entity, scale: Float, offset: Float) {
        runCatching {
            val transfClass = Class.forName("org.bukkit.util.Transformation")
            val vec3fClass = Class.forName("org.joml.Vector3f")
            val quatClass = Class.forName("org.joml.Quaternionf")
            val vec3fCtor = vec3fClass.getConstructor(Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
            val translation = vec3fCtor.newInstance(offset, offset, offset)
            val scaleVec = vec3fCtor.newInstance(scale, scale, scale)
            val quat = quatClass.getConstructor().newInstance()
            val transfCtor = transfClass.getConstructor(vec3fClass, quatClass, vec3fClass, quatClass)
            val transf = transfCtor.newInstance(translation, quat, scaleVec, quat)
            display.javaClass.getMethod("setTransformation", transfClass).invoke(display, transf)
        }
    }

    private data class SourceBandKey(val jukebox: Position, val band: LightBand)
    private val envelopes = ConcurrentHashMap<SourceBandKey, BassLampEnvelope>()
    private val bandHistories = ConcurrentHashMap<SourceBandKey, ArrayDeque<LightPulse>>()
    private val theatreFades = ConcurrentHashMap<Position, TheatreLightFade>()
    private val litLamps = ConcurrentHashMap.newKeySet<Position>()
    private val consumers = ConcurrentHashMap.newKeySet<PlaybackControls>()
    private val tempoConsumers = ConcurrentHashMap.newKeySet<PlaybackControls>()
    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val file get() = File(plugin.dataFolder, "bass_lamp_links.json")
    private var updater: Job? = null
    private val reportedUpdateFailures = ConcurrentHashMap.newKeySet<Position>()
    private data class ChunkKey(val world: String, val x: Int, val z: Int)
    private data class Index(val version: Long, val sources: Map<Position, List<Link>>, val chunks: Map<ChunkKey, List<Link>>,
        val parities: Map<Position, Int> = emptyMap(), val bandSizes: Map<SourceBandKey, Int> = emptyMap())
    private val linksVersion = AtomicLong()
    @Volatile private var index = Index(-1, emptyMap(), emptyMap())
    private fun linkedIndex(): Index {
        val version = linksVersion.get()
        if (index.version == version) return index
        val snapshot = links.values.toList()
        val sources = snapshot.groupBy { it.jukebox }
        val parities = HashMap<Position, Int>()
        val sizes = HashMap<SourceBandKey, Int>()
        for ((source, links) in sources) for ((band, group) in links.filterNot { it.theatre }.groupBy { it.band ?: LightBand.BASS }) {
            val sorted = group.sortedWith(compareBy({ it.lamp.x }, { it.lamp.y }, { it.lamp.z }))
            sizes[SourceBandKey(source, band)] = sorted.size
            sorted.forEachIndexed { i, link -> parities[link.lamp] = i and 1 }
        }
        return Index(version, sources, snapshot.groupBy {
            ChunkKey(it.lamp.world, it.lamp.x shr 4, it.lamp.z shr 4)
        }, parities, sizes).also { index = it }
    }

    private fun createToolItem(action: String, material: Material, name: Component, loreLines: List<Component>): ItemStack {
        val stack = ItemStack(material)
        val meta = checkNotNull(stack.itemMeta)
        meta.displayName(name.decoration(TextDecoration.ITALIC, false))
        meta.lore(loreLines.map { it.decoration(TextDecoration.ITALIC, false) })
        meta.persistentDataContainer.set(toolKey, PersistentDataType.STRING, action)
        stack.itemMeta = meta
        return stack
    }

    private fun toolAction(item: ItemStack): String? {
        if (item.type.isAir) return null
        val tags = item.itemMeta?.persistentDataContainer ?: return null
        if (!tags.has(toolKey, PersistentDataType.STRING)) return null
        return tags.get(toolKey, PersistentDataType.STRING)
    }

    private fun isToolItem(item: ItemStack): Boolean = toolAction(item) != null

    private fun finishTools(player: Player, request: Pending, drops: MutableList<ItemStack>? = null) {
        request.timeout?.cancel()
        request.hotbar.finish(player.inventory, drops, ::isToolItem) {
            player.world.dropItemNaturally(player.location, it)
        }
    }

    private fun renewTimeout(player: Player, request: Pending) {
        request.timeout?.cancel()
        request.timeout = scope.launch {
            val timer = coroutineContext.job
            delay(EDIT_TIMEOUT_MS)
            suspendSyncFor(player, voiceServer, plugin) {
                if (request.timeout === timer && pending[player.uniqueId] === request)
                    cancelLink(player, notify = true)
            }
        }
    }

    fun beginLink(player: Player, jukebox: Block, unlink: Boolean = false, band: LightBand = LightBand.BASS, theatre: Boolean = false) {
        val lightMaterial = Material.matchMaterial("LIGHT")
        if (theatre && lightMaterial == null) {
            player.sendMessage(Component.text("Theatre lights require Minecraft 1.17 or newer.")); return
        }
        cancelLink(player, notify = false)
        val tools = buildMap {
            if (theatre) {
                put(0, createToolItem("THEATRE", lightMaterial!!,
                    Component.text("Theatre light — place / link", NamedTextColor.GOLD),
                    listOf(Component.text("Right-click to place a free light or link an existing light"),
                        Component.text("Click the jukebox or sneak-click air to finish"))))
                put(8, createToolItem("UNLINK", lightMaterial,
                    Component.text("Unlink theatre light", NamedTextColor.RED),
                    listOf(Component.text("Right-click a light to unlink it"))))
            } else {
                val finish = Component.text("Sneak-right-click or click jukebox to finish", NamedTextColor.DARK_GRAY)
                LightBand.entries.forEachIndexed { idx, b ->
                    put(idx, createToolItem(b.name, bandDyeMaterial(b),
                        Component.text("✦ ${b.label} ✦", bandTextColor(b)),
                        listOf(Component.text("Right-click a light block to set to ${b.label}", NamedTextColor.GRAY), finish)))
                }
                put(8, createToolItem("UNLINK", Material.BLACK_DYE,
                    Component.text("✦ Unlink Light / Finish ✦", NamedTextColor.RED),
                    listOf(Component.text("Right-click a linked light to unlink it", NamedTextColor.GRAY), finish)))
            }
        }
        val selected = if (unlink) 8 else if (theatre) 0 else band.ordinal
        val request = Pending(jukebox, theatre, band, LightHotbar(player.inventory, tools, selected))
        pending[player.uniqueId] = request
        renewTimeout(player, request)
        highlightLinks(jukebox)
        player.sendMessage(
            Component.text(
                if (theatre) "Right-click a surface or air to place a free theatre light, or an existing light to link it. Slot 9 unlinks. Click the jukebox or sneak-click air to finish." else "Equipped light dyes in your hotbar! Select a dye and right-click lights within 32 blocks to set their type (slot 9 unlinks). Sneak-right-click or click the jukebox when done.",
                NamedTextColor.GOLD
            )
        )
    }

    fun cancelLink(player: Player, notify: Boolean = false) {
        val removed = pending.remove(player.uniqueId) ?: return
        finishTools(player, removed)
        hideHighlights(removed.jukebox)
        if (notify) {
            player.sendMessage(Component.text("Finished configuring lights.", NamedTextColor.GREEN))
        }
    }
    fun linkedLights(jukebox: Block) = linkedIndex().sources[Position.of(jukebox)].orEmpty()
    fun restoreLinks(jukebox: Block, lamps: List<Position>, bands: List<LightBand> = emptyList(), theatre: List<Position> = emptyList()) {
        val source = Position.of(jukebox)
        val theatreSet = theatre.toHashSet()
        var changed = false
        for ((index, lamp) in lamps.withIndex()) {
            val isTheatre = lamp in theatreSet
            if (lamp.world != source.world) continue
            val distance = (lamp.x.toLong() - source.x).let { it * it } + (lamp.y.toLong() - source.y).let { it * it } + (lamp.z.toLong() - source.z).let { it * it }
            if (distance > 1024 && !isTheatre) continue
            val existing = links[lamp]
            if (existing != null && existing.jukebox != source) continue
            val block = lamp.loadedBlock() ?: continue
            val original = existing?.originalData ?: block.blockData.takeIf {
                if (isTheatre) it.material.name == "LIGHT" else LightBlock.supports(it)
            }?.asString ?: continue
            val shutter = existing?.shutterData ?: if (block.type == Material.BEACON) {
                BeaconShutter.capture(block)?.asString ?: continue
            } else null
            val link = Link(lamp, source, bands.getOrElse(index) { LightBand.BASS }, original, shutter, isTheatre)
            if (existing != link && links.put(lamp, link) != link) changed = true
        }
        if (changed) save()
    }
    fun count(jukebox: Block) = linkedIndex().sources[Position.of(jukebox)]?.size ?: 0

    fun unlinkAll(jukebox: Block): Int = unsetAll(jukebox)

    fun unsetAll(jukebox: Block): Int {
        hideHighlights(jukebox)
        val target = Position.of(jukebox)
        finishEditors(setOf(target))
        clearAnalysis(target)
        return unlink(linkedIndex().sources[target].orEmpty())
    }

    private fun finishEditors(sources: Set<Position>) {
        for ((id, request) in pending) {
            if (Position.of(request.jukebox) !in sources) continue
            val player = Bukkit.getPlayer(id) ?: continue
            if (Bukkit.isPrimaryThread()) cancelLink(player)
            else scope.launch {
                suspendSyncFor(player, voiceServer, plugin) {
                    if (pending[id] === request) cancelLink(player)
                }
            }
        }
    }

    private fun clearAnalysis(source: Position) {
        for (band in LightBand.entries) {
            val key = SourceBandKey(source, band)
            envelopes.remove(key)
            bandHistories.remove(key)
        }
    }

    private fun unlink(affected: Collection<Link>): Int {
        val removed = affected.filter { links.remove(it.lamp, it) }
        if (removed.isEmpty()) return 0
        // Retire every packet override before restoring the first real block.
        save()
        for (link in removed) {
            removeHighlight(link)
            litLamps.remove(link.lamp)
            reportedUpdateFailures.remove(link.lamp)
            link.lamp.loadedBlock()?.let { restore(it, link) }
        }
        return removed.size
    }

    private fun canConfigure(player: Player) =
        (player.hasPermission("pv.addon.discs.control") || player.hasPermission("vc.addon.discs.control")) &&
        (player.hasPermission("pv.addon.discs.play") || player.hasPermission("vc.addon.discs.play"))

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onClick(event: PlayerInteractEvent) {
        if (event.hand != EquipmentSlot.HAND) return
        val player = event.player
        val request = pending[player.uniqueId] ?: return
        // Vanilla marks air interactions as cancelled when only block use is denied.
        if (event.useItemInHand() == Event.Result.DENY ||
            (event.action == Action.RIGHT_CLICK_BLOCK && event.useInteractedBlock() == Event.Result.DENY)) return
        val rightClick = event.action == Action.RIGHT_CLICK_BLOCK || event.action == Action.RIGHT_CLICK_AIR
        if (!rightClick) return
        var lamp = event.clickedBlock
        if (lamp == request.jukebox) {
            event.isCancelled = true
            cancelLink(player, notify = true)
            return
        }
        val heldAction = toolAction(player.inventory.itemInMainHand) ?: return
        // Never let vanilla place or consume the temporary editor item.
        event.isCancelled = true
        if (request.theatre && heldAction == "THEATRE" && !player.isSneaking && lamp?.type?.name != "LIGHT") {
            event.isCancelled = true
            val target = lamp?.getRelative(event.blockFace)
                ?: player.eyeLocation.let { it.add(it.direction.multiply(4.0)).block }
            if (count(request.jukebox) >= 1024) {
                player.sendMessage(Component.text("This jukebox already has 1,024 linked lights.")); return
            }
            val minHeight = runCatching { target.world.javaClass.getMethod("getMinHeight").invoke(target.world) as Int }.getOrDefault(0)
            if (target.y !in minHeight until target.world.maxHeight || !target.type.isAir || target.world != request.jukebox.world) return
            if (!canConfigure(player)) { cancelLink(player); return }
            val replaced = target.state
            target.setBlockData(Bukkit.createBlockData("minecraft:light[level=15]"), false)
            val placement = BlockPlaceEvent(target, replaced, lamp ?: target.getRelative(org.bukkit.block.BlockFace.DOWN), player.inventory.itemInMainHand, player, true, EquipmentSlot.HAND)
            Bukkit.getPluginManager().callEvent(placement)
            if (placement.isCancelled || !placement.canBuild()) {
                replaced.update(true, false)
                return
            }
            lamp = target
        }
        if (player.isSneaking && (lamp == null || (!links.containsKey(Position.of(lamp)) && !(if (request.theatre) lamp.type.name == "LIGHT" else LightBlock.supports(lamp.blockData))))) {
            event.isCancelled = true
            cancelLink(player, notify = true)
            return
        }
        if (lamp == null) return
        if (!links.containsKey(Position.of(lamp)) && !(if (request.theatre) lamp.type.name == "LIGHT" else LightBlock.supports(lamp.blockData))) {
            return
        }
        if (!canConfigure(player)) {
            cancelLink(player)
            return
        }
        if (lamp.world != request.jukebox.world || (!request.theatre && lamp.location.distanceSquared(request.jukebox.location) > 32 * 32) ||
            (!request.theatre && request.jukebox.type != Material.JUKEBOX)) {
            event.isCancelled = true
            player.sendMessage(Component.text(if (request.theatre) "Choose a light in the same world as the jukebox." else "Choose a supported light block within 32 blocks of the jukebox."))
            return
        }
        if (!request.theatre && lamp.type.name == "LIGHT") return
        val unlink = heldAction == "UNLINK"
        val band = heldAction.let { act -> LightBand.entries.firstOrNull { it.name == act } } ?: request.band
        event.isCancelled = true
        val key = Position.of(lamp)
        val source = Position.of(request.jukebox)
        val previous = links[key]
        if (unlink) {
            if (previous?.jukebox != source) {
                player.sendMessage(Component.text("That lamp is not linked to this jukebox."))
                return
            }
            unlink(listOf(previous))
        } else {
            if (previous != null && previous.jukebox != source) {
                player.sendMessage(Component.text("That light is already linked to another jukebox."))
                return
            }
            if (previous == null && count(request.jukebox) >= 1024) {
                player.sendMessage(Component.text("This jukebox already has 1,024 linked lights."))
                return
            }
            val original = previous?.originalData ?: lamp.blockData.asString
            val shutter = previous?.shutterData ?: if (lamp.type == Material.BEACON) {
                BeaconShutter.capture(lamp)?.asString ?: run {
                    player.sendMessage(Component.text("Leave the block directly above the beacon empty for its beam shutter."))
                    return
                }
            } else null
            val updated = Link(key, source, band, original, shutter, request.theatre)
            if (updated != previous) {
                theatreFades.remove(key)
                links[key] = updated
                litLamps.remove(key)
                save()
                removeHighlight(updated)
            }
            if (!player.isSneaking && highlights[source]?.lamps?.containsKey(key) != true) {
                showHighlight(updated, lamp)
            }
        }
        val remaining = count(request.jukebox)
        if (player.isSneaking) {
            cancelLink(player, notify = false)
            player.sendMessage(Component.text(if (unlink) "Light unlinked (finished)." else "Light set to ${if (request.theatre) "theatre" else band.label.lowercase()} (finished).", NamedTextColor.GREEN))
        } else {
            renewTimeout(player, request)
            player.sendMessage(Component.text(if (unlink) "Light unlinked ($remaining linked). Sneak-click or click jukebox when done." else "Light set to ${if (request.theatre) "theatre" else band.label} ($remaining linked).", bandTextColor(band)))
        }
    }

    // Item frames and armor stands can take an item without an inventory click or drop.
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onUseToolOnEntity(event: PlayerInteractEntityEvent) {
        val player = event.player
        if (!pending.containsKey(player.uniqueId)) return
        val item = player.inventory.getItem(event.hand) ?: return
        if (isToolItem(item)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onUseToolAtEntity(event: PlayerInteractAtEntityEvent) = onUseToolOnEntity(event)

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDropTool(event: PlayerDropItemEvent) {
        if (pending.containsKey(event.player.uniqueId)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onSwapTool(event: PlayerSwapHandItemsEvent) {
        if (pending.containsKey(event.player.uniqueId)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onInventoryClickTool(event: InventoryClickEvent) {
        val player = event.whoClicked as? Player ?: return
        if (pending.containsKey(player.uniqueId)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onInventoryDragTool(event: InventoryDragEvent) {
        val player = event.whoClicked as? Player ?: return
        if (pending.containsKey(player.uniqueId)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDeathTool(event: PlayerDeathEvent) {
        val req = pending.remove(event.entity.uniqueId) ?: return
        event.itemsToKeep.removeIf(::isToolItem)
        if (event.keepInventory) event.drops.removeIf(::isToolItem)
        finishTools(event.entity, req, if (event.keepInventory) null else event.drops)
        hideHighlights(req.jukebox)
    }

    fun start() {
        if (file.exists()) runCatching {
            gson.fromJson(file.readText(), Array<Link>::class.java)?.forEach { links[it.lamp] = it }
        }.onFailure { plugin.slF4JLogger.error("Could not load light links", it) }
        linksVersion.incrementAndGet()
        playerEffects.setLinks(links.values.toList())
        playerEffects.start()
        updater = scope.launch {
            var previousLightAudience: Map<UUID, Player> = emptyMap()
            var nextMaintenance = 0L
            var validSources: Map<Position, Boolean> = emptyMap()
            var previousTheatre = emptySet<Position>()
            var loopTicks = 0
            while (isActive) {
                loopTicks++
                val updateStarted = System.nanoTime()
                val snapshot = linkedIndex()
                if (snapshot.sources.isEmpty()) {
                    releaseAnalysis()
                    previousLightAudience = emptyMap()
                    previousTheatre = emptySet()
                    validSources = emptyMap()
                    nextMaintenance = 0L
                    // The final deferred lighting packets can outlive the last link.
                    playerEffects.publishFrame(emptyMap())
                    delay(100)
                    continue
                }
                val maintenance = System.nanoTime() >= nextMaintenance
                if (maintenance) {
                    val nearby = snapshot.sources.values.asSequence().flatten().flatMap { link ->
                        PlayerAudience.nearby(link.lamp.world, link.lamp.x.toDouble(), link.lamp.y.toDouble(), link.lamp.z.toDouble(), 64.0)
                    }.distinctBy { it.uniqueId }.filter { PlayerAudience.canReceiveScreen(it) }.toList()
                    val before = previousLightAudience
                    launch {
                        nearby.inBatches { player ->
                            val entering = before[player.uniqueId] !== player
                            val warn = playerEffects.needsWarning(player)
                            if (!entering && !warn) return@inBatches
                            suspendSyncFor(player, voiceServer, plugin) {
                                if (!player.isOnline) return@suspendSyncFor
                                if (warn) playerEffects.showWarning(player)
                                if (entering && !playerEffects.enabled(player)) {
                                    player.sendActionBar(Component.text("Light effects are disabled. Use /disc lights show to enable them.", NamedTextColor.YELLOW))
                                }
                            }
                        }
                    }
                    previousLightAudience = nearby.associateBy { it.uniqueId }
                    val valid = ConcurrentHashMap<Position, Boolean>()
                    // Validate each source once on its owning region, never from a lamp region.
                    snapshot.sources.keys.groupBy { ChunkKey(it.world, it.x shr 4, it.z shr 4) }.entries.inBatches { (chunk, sources) ->
                        val world = Bukkit.getWorld(UUID.fromString(chunk.world)) ?: return@inBatches
                        if (!world.isChunkLoaded(chunk.x, chunk.z)) return@inBatches
                        val first = sources.first()
                        suspendSyncAt(Location(world, first.x.toDouble(), first.y.toDouble(), first.z.toDouble()), voiceServer, plugin) {
                            for (source in sources) source.loadedBlock()?.let { valid[source] = it.type == Material.JUKEBOX }
                        }
                    }
                    validSources = valid
                    nextMaintenance = System.nanoTime() + 3_000_000_000L
                }
                val sourceControls = jukeboxes.controlsByBlock.entries.mapNotNull { (block, controls) ->
                    val position = Position.of(block)
                    if (position in snapshot.sources) position to controls else null
                }.toMap()
                val lampParities = snapshot.parities
                // A single listener anywhere on the rig keeps all its bands in sync.
                val playingSources = sourceControls.filter { (source, controls) ->
                    if (controls.paused || snapshot.sources[source].orEmpty().none { !it.theatre }) return@filter false
                    val listeners = PlayerAudience.positions(source.world, source.x.toDouble(), source.y.toDouble(), source.z.toDouble(), 64.0)
                    snapshot.sources[source].orEmpty().any { link -> !link.theatre && listeners.any {
                        it.within(link.lamp.x.toDouble(), link.lamp.y.toDouble(), link.lamp.z.toDouble(), 32.0)
                    } }
                }
                val bandGroupSizes = snapshot.bandSizes.filterKeys { it.jukebox in playingSources }
                envelopes.keys.retainAll(bandGroupSizes.keys)
                bandHistories.keys.retainAll(bandGroupSizes.keys)
                for (key in bandGroupSizes.keys) {
                    val controls = playingSources.getValue(key.jukebox)
                    val levels = controls.spectrum.levels
                    val env = envelopes.computeIfAbsent(key) { BassLampEnvelope() }
                    val lit = env.update(key.band.level(levels), effectiveFalloff(key.jukebox, controls))
                    val colorBand = if (key.band != LightBand.FULL) key.band else
                        LightBand.entries.filterNot { it == LightBand.FULL }.maxByOrNull { it.level(levels) } ?: LightBand.BASS
                    val pulse = LightPulse(lit = lit, beatCount = env.beatCount, isBuzzing = env.isBuzzing, colorStep = LightBlock.bandColorOffset(colorBand) + env.beatCount)
                    val history = bandHistories.computeIfAbsent(key) { ArrayDeque(16) }
                    synchronized(history) {
                        history.addFirst(pulse)
                        while (history.size > 16) history.removeLast()
                    }
                }

                val frames = bandGroupSizes.mapValues { (key, size) ->
                    val history = bandHistories[key]
                    val motion = motions[key.jukebox] ?: LightMotion.DEFAULT
                    LightBandFrame(
                        history = history?.let { synchronized(it) { it.toList() } }.orEmpty(),
                        playing = true,
                        ripple = motion.ripple,
                        chase = motion.chase && size >= 2,
                        rippleSpeed = motion.rippleSpeed,
                        chaseSpeed = motion.chaseSpeed,
                        tickCount = loopTicks,
                    )
                }
                val active = playingSources.values.toSet()
                val dirty = AtomicBoolean(false)
                val renderedBlocks = ConcurrentHashMap<Position, String>()
                val theatre = sourceControls.filterValues { controls ->
                    !controls.paused && (controls.sentAudioMs > 0L ||
                        controls.transitionPartner?.let { !it.paused && it.sentAudioMs > 0L } == true)
                }.keys
                fun needsUpdate(link: Link): Boolean {
                    if (maintenance || litLamps.contains(link.lamp)) return true
                    return if (link.theatre) (link.jukebox in theatre) != (link.jukebox in previousTheatre)
                        else link.jukebox in playingSources
                }
                val chunksToUpdate = snapshot.chunks.filter { (_, chunkLinks) -> chunkLinks.any(::needsUpdate) }

                coroutineScope {
                    for ((chunk, chunkLinks) in chunksToUpdate) {
                        val world = runCatching { Bukkit.getWorld(UUID.fromString(chunk.world)) }.getOrNull() ?: continue
                        if (!world.isChunkLoaded(chunk.x, chunk.z)) continue
                        val first = chunkLinks.first().lamp
                        launch {
                            runCatching {
                                suspendSyncAt(Location(world, first.x.toDouble(), first.y.toDouble(), first.z.toDouble()), voiceServer, plugin) {
                                    if (!world.isChunkLoaded(chunk.x, chunk.z)) return@suspendSyncAt
                                    var marked = false
                                    fun markAnimation() {
                                        if (!marked) playerEffects.animating(chunk.world, chunk.x, chunk.z)
                                        marked = true
                                    }
                                    for (link in chunkLinks) {
                                        try {
                                            if (!needsUpdate(link) || links[link.lamp] != link) continue
                                            val lamp = world.getBlockAt(link.lamp.x, link.lamp.y, link.lamp.z)
                                            if (!matches(lamp, link) || (maintenance && validSources[link.jukebox] == false)) {
                                                if (links.remove(link.lamp, link)) {
                                                    removeHighlight(link)
                                                    litLamps.remove(link.lamp)
                                                    reportedUpdateFailures.remove(link.lamp)
                                                    dirty.set(true)
                                                    playerEffects.release(listOf(link))
                                                    restore(lamp, link)
                                                }
                                                continue
                                            }
                                            if (link.theatre) {
                                                val data = lamp.blockData as? Levelled ?: continue
                                                val brightness = (original(link) as? Levelled)?.level ?: 15
                                                val playing = link.jukebox in theatre
                                                val fade = theatreFades.computeIfAbsent(link.lamp) { TheatreLightFade(data.level, updateStarted) }
                                                val level = fade.update(playing, brightness, updateStarted)
                                                if (data.level != level) {
                                                    markAnimation()
                                                    lamp.setBlockData(data.apply { this.level = level }, false)
                                                }
                                                if (level != (if (playing) 0 else brightness)) litLamps.add(link.lamp)
                                                else litLamps.remove(link.lamp)
                                                continue
                                            }
                                            val key = SourceBandKey(link.jukebox, link.band ?: LightBand.BASS)
                                            val state = frames[key]?.sample(link.distance, lampParities[link.lamp] ?: 0) ?: LightPulse()
                                            if (link.jukebox in playingSources || link.lamp in litLamps) markAnimation()
                                            if (state.lit) litLamps.add(link.lamp) else litLamps.remove(link.lamp)
                                            setLit(lamp, link, state.lit, state.colorStep, dirty)
                                            renderedBlocks[link.lamp] = lamp.blockData.asString
                                            if (link.shutterData != null) {
                                                BeaconShutter.space(lamp)?.let { renderedBlocks[Position.of(it)] = it.blockData.asString }
                                            }
                                        } catch (error: CancellationException) {
                                            throw error
                                        } catch (error: Throwable) {
                                            if (reportedUpdateFailures.add(link.lamp)) plugin.slF4JLogger.error("Could not update linked light at ${link.lamp}", error)
                                        }
                                    }
                                }
                            }.onFailure { error ->
                                if (error is CancellationException) throw error
                                if (reportedUpdateFailures.add(first)) plugin.slF4JLogger.error("Could not update light chunk at $first", error)
                            }
                        }
                    }
                }
                previousTheatre = theatre
                if (dirty.get()) save()
                playerEffects.publishFrame(renderedBlocks)
                val nextTempoConsumers = playingSources.filterKeys { it !in falloffs.keys }.values.toSet()
                (tempoConsumers - nextTempoConsumers).forEach { it.tempoAnalysis = false }
                tempoConsumers.clear(); tempoConsumers.addAll(nextTempoConsumers)
                nextTempoConsumers.forEach { it.tempoAnalysis = true }
                active.filterNot { it in consumers }.forEach { it.setVisualizing(true, "bass_lamps") }
                consumers.filterNot { it in active }.forEach {
                    it.setVisualizing(false, "bass_lamps")
                }
                consumers.clear(); consumers.addAll(active)
                val elapsedMs = (System.nanoTime() - updateStarted) / 1_000_000L
                delay((50L - elapsedMs).coerceAtLeast(1L))
            }
        }
    }

    private fun original(link: Link): BlockData = link.template ?:
        (LightBlock.original(link.originalData) ?: Bukkit.createBlockData(Material.REDSTONE_LAMP))
            .also { link.template = it }
    private fun matches(block: Block, link: Link) =
        if (link.theatre) block.type.name == "LIGHT" else LightBlock.matches(block, original(link))
    // BeaconShutter clones these templates only when the shutter actually changes.
    private val shutterTemplates = ConcurrentHashMap<Material, BlockData>()
    private fun shutterTemplate(material: Material) = shutterTemplates.computeIfAbsent(material) { Bukkit.createBlockData(it) }

    private fun setLit(block: Block, link: Link, lit: Boolean, colorStep: Int, dirty: AtomicBoolean) {
        val original = original(link)
        if (original.material != Material.BEACON) {
            LightBlock.update(block, original, lit, colorStep)
            return
        }
        // Recover beacons darkened by older versions once, then leave the beacon untouched.
        if (block.type == Material.BLACK_CONCRETE) LightBlock.restore(block, original)
        if (block.type != Material.BEACON) return
        var shutter = link.shutterData
        if (shutter == null) {
            shutter = BeaconShutter.capture(block)?.asString ?: return
            if (!links.replace(link.lamp, link, link.copy(shutterData = shutter))) return
            dirty.set(true)
        }
        val empty = link.shutterTemplate ?: LightBlock.original(shutter)?.also { link.shutterTemplate = it } ?: return
        val litData = if (lit) shutterTemplate(BeaconShutter.glassForStep(colorStep)) else empty
        BeaconShutter.update(block, empty, shutterTemplate(Material.BLACK_CONCRETE), lit, litData)
    }
    private fun restore(block: Block, link: Link) {
        theatreFades.remove(link.lamp)
        if (link.theatre && !matches(block, link)) return
        val original = original(link)
        if (original.material == Material.BEACON) {
            link.shutterData?.let(LightBlock::original)?.let {
                BeaconShutter.update(block, it, shutterTemplate(Material.BLACK_CONCRETE), true, it)
            }
        }
        LightBlock.restore(block, original)
    }
    private fun save() {
        linksVersion.incrementAndGet()
        val snapshot = links.values.toList()
        playerEffects.setLinks(snapshot)
        ca.saboor.discs.utils.SettingsFileWriter.shared.submit(file, { gson.toJson(snapshot) }) {
            plugin.slF4JLogger.error("Could not save light links", it)
        }
    }
    internal fun unlinkBroken(blocks: Collection<Block>) {
        if (blocks.isEmpty()) return
        val sources = linkedIndex().sources
        val affected = mutableListOf<Link>()
        val brokenSources = mutableSetOf<Position>()
        for (block in blocks) {
            val pos = Position.of(block)
            links[pos]?.let(affected::add)
            links[pos.copy(y = pos.y - 1)]?.takeIf { it.shutterData != null }?.let(affected::add)
            if (block.type != Material.JUKEBOX && pos !in sources) continue
            brokenSources.add(pos)
            sources[pos]?.let(affected::addAll)
            falloffs.remove(pos)
            motions.remove(pos)
            clearAnalysis(pos)
            hideHighlights(block)
        }
        if (brokenSources.isNotEmpty()) finishEditors(brokenSources)
        if (affected.isNotEmpty()) unlink(affected)
    }
    private fun isShutter(block: Block): Boolean {
        val position = Position.of(block)
        return (block.type == Material.BLACK_CONCRETE || BeaconShutter.isShutterGlass(block.type)) &&
            links[position.copy(y = position.y - 1)]?.shutterData != null
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onShutterPistonExtend(event: BlockPistonExtendEvent) {
        if (event.blocks.any(::isShutter)) event.isCancelled = true
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onShutterPistonRetract(event: BlockPistonRetractEvent) {
        if (event.blocks.any(::isShutter)) event.isCancelled = true
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onShutterBreak(event: BlockBreakEvent) {
        if (isShutter(event.block)) event.isDropItems = false
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBreak(event: BlockBreakEvent) {
        val position = Position.of(event.block)
        if (event.block.type == Material.JUKEBOX || links.containsKey(position) ||
            links[position.copy(y = position.y - 1)]?.shutterData != null)
            unlinkBroken(listOf(event.block))
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPistonExtend(event: BlockPistonExtendEvent) { unlinkBroken(event.blocks) }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPistonRetract(event: BlockPistonRetractEvent) { unlinkBroken(event.blocks) }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onExplode(event: EntityExplodeEvent) {
        if (event.entityType.name != "WIND_CHARGE" && event.entityType.name != "BREEZE_WIND_CHARGE")
            unlinkBroken(event.blockList())
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockExplode(event: BlockExplodeEvent) { unlinkBroken(event.blockList()) }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onUnload(event: ChunkUnloadEvent) {
        val affected = linkedIndex().chunks[ChunkKey(event.world.uid.toString(), event.chunk.x, event.chunk.z)].orEmpty()
        if (affected.isNotEmpty()) {
            playerEffects.release(affected)
            for (link in affected) {
                removeHighlight(link)
                link.lamp.loadedBlock()?.let { restore(it, link) }
                litLamps.remove(link.lamp)
            }
        }
    }
    @EventHandler fun onQuit(event: PlayerQuitEvent) { cancelLink(event.player) }
    private fun releaseAnalysis() {
        if (consumers.isEmpty() && tempoConsumers.isEmpty() && envelopes.isEmpty() && bandHistories.isEmpty()) return
        consumers.forEach { it.setVisualizing(false, "bass_lamps") }
        tempoConsumers.forEach { it.tempoAnalysis = false }
        consumers.clear()
        tempoConsumers.clear()
        envelopes.clear()
        bandHistories.clear()
    }

    fun shutdown() {
        updater?.cancel()
        playerEffects.shutdown()
        save()
        releaseAnalysis()
        links.values.forEach { link -> link.lamp.loadedBlock()?.let { block -> restore(block, link) } }
        highlights.values.forEach(::clearHighlights)
        highlights.clear()
        pending.forEach { (uuid, req) -> Bukkit.getPlayer(uuid)?.let { finishTools(it, req) } }
        pending.clear(); litLamps.clear(); theatreFades.clear()
    }
}
