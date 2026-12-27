package ca.saboor.discs

import ca.saboor.discs.audio.AudioFilterConfig
import ca.saboor.discs.audio.EqPreset

/** The placed and handheld menus send the same actions with different session prefixes. */
internal object PlaybackEffectActions {
    private val LOW_PASS_VALUES = listOf(0.0, 12000.0, 6000.0, 3000.0, 1500.0, 750.0)
    private val HIGH_PASS_VALUES = listOf(0.0, 80.0, 150.0, 300.0, 600.0, 1200.0)

    fun apply(cur: AudioFilterConfig, action: String): AudioFilterConfig? {
        if (action.startsWith("fx_set_eq_")) {
            val preset = EqPreset.fromId(action.removePrefix("fx_set_eq_")) ?: return null
            return cur.copy(eqPreset = preset.takeUnless { it == EqPreset.FLAT }?.id, bands = null)
        }
        return when (action) {
            "fx_clear" -> AudioFilterConfig()
            "fx_toggle_8d" -> cur.copy(rotation = !cur.rotation)
            "fx_toggle_echo" -> cur.copy(echo = !cur.echo)
            "fx_toggle_underwater" -> cur.copy(underwater = !cur.underwater)
            "fx_toggle_tremolo" -> cur.copy(tremolo = !cur.tremolo)
            "fx_toggle_vibrato" -> cur.copy(vibrato = !cur.vibrato)
            "fx_toggle_nightcore" -> cur.copy(speed = if (cur.speed == 1.25) 1.0 else 1.25)
            "fx_toggle_vaporwave" -> cur.copy(speed = if (cur.speed == 0.8) 1.0 else 0.8)
            "fx_tempo_down" -> cur.copy(tempo = (cur.tempo - 0.05).coerceIn(0.5, 2.0))
            "fx_tempo_up" -> cur.copy(tempo = (cur.tempo + 0.05).coerceIn(0.5, 2.0))
            "fx_pitch_down" -> cur.copy(pitchSemitones = (cur.pitchSemitones - 1.0).coerceIn(-12.0, 12.0))
            "fx_pitch_up" -> cur.copy(pitchSemitones = (cur.pitchSemitones + 1.0).coerceIn(-12.0, 12.0))
            "fx_timescale_reset" -> cur.copy(tempo = 1.0, pitchSemitones = 0.0)
            "fx_lowpass", "fx_highpass" -> {
                val low = action == "fx_lowpass"
                val values = if (low) LOW_PASS_VALUES else HIGH_PASS_VALUES
                val current = if (low) cur.lowPassHz else cur.highPassHz
                val next = values[(values.indexOf(current) + 1) % values.size]
                if (low) cur.copy(lowPassHz = next) else cur.copy(highPassHz = next)
            }
            else -> null
        }
    }
}
