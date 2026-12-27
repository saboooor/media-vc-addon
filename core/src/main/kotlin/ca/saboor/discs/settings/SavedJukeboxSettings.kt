package ca.saboor.discs.settings

import ca.saboor.discs.event.HologramOffset
import ca.saboor.discs.event.JukeboxBassLamps
import ca.saboor.discs.visualizer.VisualizerInstance
import com.google.gson.Gson
import org.bukkit.persistence.PersistentDataContainer
import su.plo.voice.discs.AddonKeys

/** Item/block payload; playback jobs and queued disc contents are deliberately excluded. */
data class SavedJukeboxSettings(
    val version: Int = 1,
    val volume: Int = 100,
    val loop: Boolean = false,
    val shuffle: Boolean = false,
    val stereo: Int = 0,
    val crossfade: Int = 3,
    val autoMix: Boolean = false,
    val lastCrossfade: Int = 3,
    val hologram: HologramOffset = HologramOffset(),
    val queueHologram: HologramOffset = HologramOffset(),
    val hologramVisibility: ca.saboor.discs.event.HologramVisibility = ca.saboor.discs.event.HologramVisibility(),
    val visualizers: List<VisualizerInstance> = emptyList(),
    val lamps: List<JukeboxBassLamps.Position> = emptyList(),
    val theatreLamps: List<JukeboxBassLamps.Position> = emptyList(),
    val lightFalloff: Double? = null,
    val lampBands: List<ca.saboor.discs.visualizer.LightBand> = emptyList(),
    val screenName: String? = null,
    val leftNoteBlock: JukeboxBassLamps.Position? = null,
    val rightNoteBlock: JukeboxBassLamps.Position? = null,
    val noteBlock: JukeboxBassLamps.Position? = null,
    val filterConfig: ca.saboor.discs.audio.AudioFilterConfig = ca.saboor.discs.audio.AudioFilterConfig(),
    val lightMotion: LightMotion = LightMotion.DEFAULT,
) {
    fun validate(): SavedJukeboxSettings {
        requireNotNull(hologramVisibility)
        require(stereo in 0..3)
        require(version == 1 && volume in 0..100 && crossfade in 0..30 && lastCrossfade in 1..30)
        require(filterConfig.lowPassHz == 0.0 || filterConfig.lowPassHz in 20.0..20000.0)
        require(filterConfig.highPassHz == 0.0 || filterConfig.highPassHz in 20.0..20000.0)
        require(filterConfig.speed in 0.25..4.0)
        require(filterConfig.tempo in 0.5..2.0 && filterConfig.pitchSemitones in -12.0..12.0)
        require(queueHologram.x.isFinite() && queueHologram.y.isFinite() && queueHologram.z.isFinite())
        require(hologram.x.isFinite() && hologram.y.isFinite() && hologram.z.isFinite())
        require(visualizers.size <= 8 && visualizers.map { it.id }.distinct().size == visualizers.size)
        for (instance in visualizers) {
            require(instance.id in 1..1_000_000)
            requireNotNull(instance.kind); requireNotNull(instance.facing)
            val layout = instance.layout
            require(listOf(layout.x, layout.y, layout.z).all { it.isFinite() && it in -16f..16f })
            require(layout.width in 0.25f..4f && layout.height in 0.25f..4f)
        }
        require(lightFalloff == null || (lightFalloff.isFinite() && lightFalloff in 0.0..1.0))
        require(lamps.size <= 1024)
        lightMotion.validate()
        require(theatreLamps.size <= lamps.size)
        if (theatreLamps.isNotEmpty()) require(lamps.toHashSet().containsAll(theatreLamps))
        require(lampBands.isEmpty() || lampBands.size == lamps.size)
        lampBands.forEach { requireNotNull(it) }
        for (lamp in lamps + listOfNotNull(noteBlock, leftNoteBlock, rightNoteBlock)) {
            java.util.UUID.fromString(lamp.world)
            require(lamp.x in -30_000_000..30_000_000 && lamp.z in -30_000_000..30_000_000 && lamp.y in -4096..4096)
        }
        require(screenName == null || screenName.length <= 128)
        return this
    }
    fun encode(): String = gson.toJson(validate())

    // Placed links are managed by the light and screen registries. Only drops carry links.
    internal fun forBlock() = if (lamps.isEmpty() && screenName == null) this else
        copy(lamps = emptyList(), theatreLamps = emptyList(), lampBands = emptyList(), screenName = null)

    internal fun writeTo(data: PersistentDataContainer) = payload.write(data, encode())

    companion object {
        private val gson = Gson()
        private val payload by lazy { JukeboxPayload(AddonKeys.jukeboxSettingsKey) }
        private const val MAX_CHARS = 262144

        internal fun readFrom(data: PersistentDataContainer) = payload.read(data)?.let(::decode)

        fun decode(json: String): SavedJukeboxSettings? = runCatching {
            require(json.length <= MAX_CHARS)
            gson.fromJson(json, SavedJukeboxSettings::class.java).validate()
        }.getOrNull()
    }
}

