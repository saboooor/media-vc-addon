package ca.saboor.discs

import ca.saboor.discs.audio.AudioFilterConfig
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlaybackMenusTest {
    @Test fun `seek buttons fit short clips and keep each callback on its own jukebox`() {
        for (prefix in listOf("/disc control token ", "/disc portable token ")) {
            assertEquals(listOf(
                "−1s" to prefix + "seek_minus_1",
                "+1s" to prefix + "seek_plus_1",
                "Refresh progress" to prefix + "seek",
                "Back to playback" to prefix + "refresh"
            ), PlaybackMenus.seekButtons(prefix, 3_000))
        }
    }

    @Test fun `long media offers minutes and hours with the matching second counts`() {
        val buttons = PlaybackMenus.seekButtons("box ", 14_400_000)
        assertTrue("−30m" to "box seek_minus_1800" in buttons)
        assertTrue("+1h" to "box seek_plus_3600" in buttons)
        assertEquals(PlaybackDialogView.seekSteps(14_400_000).size * 2 + 2, buttons.size)
    }

    @Test fun `seek menu only accepts the exact steps shown for this track and updates video`() {
        val controls = PlaybackControls()
        val decoder = PlaybackControlsTest.Decoder()
        controls.attach(decoder.player)
        val videoPositions = mutableListOf<Long>()
        controls.onSeek = { videoPositions += it }
        for (action in listOf("seek_jump_15", "seek_plus_x_5", "seek_minus_-5", "seek_plus_05", "seek_plus_300")) {
            assertFalse(PlaybackMenus.applySeek(controls, action))
        }
        assertTrue(videoPositions.isEmpty())
        assertTrue(PlaybackMenus.applySeek(controls, "seek_plus_5"))
        assertTrue(PlaybackMenus.applySeek(controls, "seek_minus_10"))
        assertTrue(PlaybackMenus.applySeek(controls, "seek_minus_30"))
        controls.seekTo(88_000)
        assertTrue(PlaybackMenus.applySeek(controls, "seek_plus_5"))
        assertEquals(listOf(35_000L, 25_000L, 0L, 88_000L, 89_999L), videoPositions)
        assertEquals(videoPositions.last(), decoder.position)
    }

    @Test fun `seek menu ignores missing players and live or unseekable tracks`() {
        assertFalse(PlaybackMenus.applySeek(null, "seek_plus_5"))
        for (decoder in listOf(PlaybackControlsTest.Decoder(seekable = false), PlaybackControlsTest.Decoder(stream = true))) {
            val controls = PlaybackControls()
            controls.attach(decoder.player)
            assertFalse(PlaybackMenus.canSeek(controls))
            assertFalse(PlaybackMenus.applySeek(controls, "seek_plus_5"))
            assertEquals(30_000L, decoder.position)
        }
    }

    @Test fun `repeated paused seeks use the requested position for both playback and linked video`() {
        val controls = PlaybackControls()
        val decoder = PlaybackControlsTest.Decoder()
        controls.attach(decoder.player, null, 90_000L)
        controls.frameSent(decoder.player, 30_000L)
        controls.togglePause()
        val video = mutableListOf<Long>()
        controls.onSeek = { video += it }
        assertTrue(PlaybackMenus.applySeek(controls, "seek_minus_15"))
        decoder.position = 30_000L // A paused decoder has not yet applied the first seek.
        assertTrue(PlaybackMenus.applySeek(controls, "seek_plus_5"))
        assertEquals(listOf(15_000L, 20_000L), video)
        assertEquals(20_000L, decoder.position)
        assertTrue(controls.paused)
        assertNull(controls.transmittedPositionMs)
    }

    @Test fun `portable and placed volume menus differ only in callback routing`() {
        val placed = PlaybackMenus.volume("/disc control token ", 40, true)
        val portable = PlaybackMenus.volume("/disc portable token ", 40, true)
        assertEquals(placed.title, portable.title)
        assertEquals(placed.body, portable.body)
        assertEquals(placed.buttons.map { it.first }, portable.buttons.map { it.first })
        assertTrue(portable.buttons.any { it.second.endsWith("volume_set_100") })
        assertTrue(portable.buttons.last().second.endsWith("refresh"))
    }

    @Test fun `effects and equalizer expose shared controls`() {
        val page = PlaybackMenus.effects("portable ", AudioFilterConfig(echo = true, tempo = 1.2))
        assertTrue(page.buttons.any { it.second == "portable fx_toggle_echo" })
        assertTrue(page.buttons.any { it.second == "portable fx_pitch_up" })
        assertTrue(page.buttons.any { it.second == "portable fx_eq_menu" })
        val eq = PlaybackMenus.equalizer("portable ", AudioFilterConfig())
        assertTrue(eq.buttons.any { it.second.startsWith("portable fx_set_eq_") })
    }

    @Test fun `lamp menu includes unset all lights and show hide lights button when lights are linked`() {
        val buttons = mutableListOf<Pair<String, String>>()
        ca.saboor.discs.command.subcommand.ControlCommand.bodyLampButtons(buttons, "/disc control token ", 0)
        assertTrue(buttons.any { it.first == "Falloff settings" && it.second.endsWith("lamp_falloff_menu") })
        assertFalse(buttons.any { it.first == "Unset all lights" })
        assertFalse(buttons.any { it.second.endsWith("lamp_unset_all") })
        assertFalse(buttons.any { it.first == "Show lights" })
        assertFalse(buttons.any { it.first == "Hide lights" })
        assertFalse(buttons.any { it.second.endsWith("lamp_show") })
        assertFalse(buttons.any { it.first.startsWith("Unlink light") })

        buttons.clear()
        ca.saboor.discs.command.subcommand.ControlCommand.bodyLampButtons(buttons, "/disc control token ", 3, isShowing = false)
        assertTrue(buttons.any { it.first == "Show lights" })
        assertTrue(buttons.any { it.first == "Show light effects for me" && it.second == "/disc lights show" })
        assertTrue(buttons.any { it.second.endsWith("lamp_show") })
        assertTrue(buttons.any { it.first == "Unset all lights" })
        assertTrue(buttons.any { it.second.endsWith("lamp_unset_all") })
        assertFalse(buttons.any { it.first.startsWith("Unlink light") })
        assertFalse(buttons.any { it.second.endsWith("lamp_unlink") })

        buttons.clear()
        ca.saboor.discs.command.subcommand.ControlCommand.bodyLampButtons(buttons, "/disc control token ", 3, isShowing = true, effectsEnabled = true)
        assertTrue(buttons.any { it.first == "Hide lights" })
        assertTrue(buttons.any { it.first == "Hide light effects for me" && it.second == "/disc lights hide" })
        assertTrue(buttons.any { it.second.endsWith("lamp_show") })
    }

    @Test fun `lamp link identifies block type and band type`() {
        val pos = ca.saboor.discs.event.JukeboxBassLamps.Position("00000000-0000-0000-0000-000000000001", 10, 64, 20)
        val jukePos = ca.saboor.discs.event.JukeboxBassLamps.Position("00000000-0000-0000-0000-000000000001", 10, 64, 15)
        val lamp = ca.saboor.discs.event.JukeboxBassLamps.Link(pos, jukePos, ca.saboor.discs.visualizer.LightBand.SPARKLE, "minecraft:sea_lantern")
        assertEquals("Sea Lantern", lamp.blockTypeName)
        assertEquals("Sparkle", lamp.band?.label)

        val beacon = ca.saboor.discs.event.JukeboxBassLamps.Link(pos, jukePos, ca.saboor.discs.visualizer.LightBand.DEEP_BASS, "minecraft:beacon")
        assertEquals("Beacon", beacon.blockTypeName)
        assertEquals("Deep bass", beacon.band?.label)

        val defaultLamp = ca.saboor.discs.event.JukeboxBassLamps.Link(pos, jukePos, null, null)
        assertEquals("Redstone Lamp", defaultLamp.blockTypeName)
        assertEquals("Bass", (defaultLamp.band ?: ca.saboor.discs.visualizer.LightBand.BASS).label)
    }

    @Test fun `lamp menu includes configure lights button wave and chase toggles and distinct dye mappings`() {
        val buttons = mutableListOf<Pair<String, String>>()
        ca.saboor.discs.command.subcommand.ControlCommand.bodyLampButtons(
            buttons, "/disc control token ", 2, isShowing = false, waveMode = true, chaseMode = true
        )
        assertTrue(buttons.any { it.first == "Configure lights" && it.second.endsWith("lamp_link") })
        assertTrue(buttons.any { it.first == "✓ Wave ripple mode" && it.second.endsWith("lamp_wave") })
        assertTrue(buttons.any { it.first == "Ripple speed: 1×" && it.second.endsWith("lamp_wave_speed") })
        assertTrue(buttons.any { it.first == "✓ Beat chase mode" && it.second.endsWith("lamp_chase") })
        assertTrue(buttons.any { it.first == "Chase speed: 1×" && it.second.endsWith("lamp_chase_speed") })

        val dyeMaterials = ca.saboor.discs.visualizer.LightBand.entries.map { band ->
            ca.saboor.discs.event.JukeboxBassLamps.bandDyeMaterial(band)
        }
        assertEquals(ca.saboor.discs.visualizer.LightBand.entries.size, dyeMaterials.distinct().size, "Each light band should have a distinct dye item")
        for (band in ca.saboor.discs.visualizer.LightBand.entries) {
            assertEquals(band, ca.saboor.discs.event.JukeboxBassLamps.bandFromDyeMaterial(ca.saboor.discs.event.JukeboxBassLamps.bandDyeMaterial(band)))
        }
        assertTrue(ca.saboor.discs.visualizer.LightBlock.supportedBlockNames.contains("Wool (color-changing)"))
    }
}
