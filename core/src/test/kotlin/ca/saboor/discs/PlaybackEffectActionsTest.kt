package ca.saboor.discs

import ca.saboor.discs.audio.AudioFilterConfig
import ca.saboor.discs.audio.EqPreset
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlaybackEffectActionsTest {
    private fun AudioFilterConfig.change(action: String) = requireNotNull(PlaybackEffectActions.apply(this, action))

    @Test fun `every effects button is handled and navigation never changes the filter`() {
        val config = AudioFilterConfig()
        val buttons = PlaybackMenus.effects("", config).buttons + PlaybackMenus.equalizer("", config).buttons
        for ((_, action) in buttons) {
            val updated = PlaybackEffectActions.apply(config, action)
            if (action in setOf("refresh", "effects_menu", "fx_eq_menu")) assertNull(updated, action)
            else assertNotNull(updated, action)
            if (action.startsWith("fx_toggle_")) {
                assertNotEquals(config, updated, action)
                assertEquals(config, updated!!.change(action), action)
            }
        }
    }

    @Test fun `equalizer choices replace custom bands and reject unknown presets`() {
        val config = AudioFilterConfig(echo = true, bands = FloatArray(15) { 0.2f })
        for (preset in EqPreset.entries) {
            val updated = config.change("fx_set_eq_${preset.id}")
            assertEquals(if (preset == EqPreset.FLAT) null else preset.id, updated.eqPreset)
            assertNull(updated.bands)
            assertTrue(updated.echo)
        }
        assertNull(PlaybackEffectActions.apply(config, "fx_set_eq_unknown"))
        assertNull(PlaybackEffectActions.apply(config, "fx_toggle_unknown"))
        assertEquals(AudioFilterConfig(), config.change("fx_clear"))
    }

    @Test fun `cutoff cycles wrap through off and reset manual frequencies`() {
        var config = AudioFilterConfig(highPassHz = 123.0)
        for (expected in listOf(12000, 6000, 3000, 1500, 750, 0)) {
            config = config.change("fx_lowpass")
            assertEquals(expected.toDouble(), config.lowPassHz)
            assertEquals(123.0, config.highPassHz)
        }
        for (expected in listOf(0, 80, 150, 300, 600, 1200, 0)) {
            config = config.change("fx_highpass")
            assertEquals(expected.toDouble(), config.highPassHz)
        }
    }

    @Test fun `tempo and pitch stay bounded and reset independently of other effects`() {
        val config = AudioFilterConfig(echo = true, speed = 0.8)
        var updated = config
        repeat(31) { updated = updated.change("fx_tempo_up").change("fx_pitch_down") }
        assertEquals(config.copy(tempo = 2.0, pitchSemitones = -12.0), updated)
        repeat(31) { updated = updated.change("fx_tempo_down").change("fx_pitch_up") }
        assertEquals(config.copy(tempo = 0.5, pitchSemitones = 12.0), updated)
        assertEquals(config, updated.change("fx_timescale_reset"))
    }
}
