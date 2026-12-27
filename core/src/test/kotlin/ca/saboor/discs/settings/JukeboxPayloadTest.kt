package ca.saboor.discs.settings

import ca.saboor.discs.HandheldJukeboxes
import ca.saboor.discs.event.JukeboxBassLamps
import com.google.gson.Gson
import java.io.DataOutputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import su.plo.voice.discs.AddonKeys

class JukeboxPayloadTest {
    private val key = AddonKeys.jukeboxSettingsKey
    private val payload = JukeboxPayload(key)
    private var type: Any? = null
    private var value: Any? = null
    private var writes = 0

    // Enforce the same string limit as NBT, including modified UTF-8 for non-ASCII text.
    private val data = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PersistentDataContainer::class.java)) { _, method, args ->
        check(args[0] == key)
        when (method.name) {
            "has" -> type === args[1]
            "get" -> { check(type == null || type === args[1]); value }
            "set" -> {
                writes++
                type = args[1]
                value = args[2]
                if (type === PersistentDataType.STRING)
                    DataOutputStream(OutputStream.nullOutputStream()).writeUTF(value as String)
                null
            }
            else -> error(method.name)
        }
    } as PersistentDataContainer

    @Test fun `full theatre rig survives storage on a jukebox or its drop`() {
        val lamps = List(1024) { JukeboxBassLamps.Position("00000000-0000-0000-0000-000000000001", it, 64, 0) }
        val settings = SavedJukeboxSettings(lamps = lamps, theatreLamps = lamps, volume = 75, screenName = "Screen",
            lampBands = List(lamps.size) { ca.saboor.discs.visualizer.LightBand.BASS },
            lightMotion = LightMotion(true, true, 0.5, 2.0))
        settings.writeTo(data)
        assertTrue(payload.contains(data))
        assertSame(PersistentDataType.BYTE_ARRAY, type)
        assertEquals(settings, SavedJukeboxSettings.readFrom(data))

        val placed = settings.forBlock()
        assertEquals(SavedJukeboxSettings(volume = 75, lightMotion = settings.lightMotion), placed)
        placed.writeTo(data)
        placed.writeTo(data)
        assertEquals(2, writes)
        assertSame(PersistentDataType.STRING, type)
        assertEquals(placed, SavedJukeboxSettings.readFrom(data))
    }

    @Test fun `handheld queue preserves item metadata and selection when it outgrows one NBT string`() {
        val device = HandheldJukeboxes.Device(selected = 12)
        repeat(HandheldJukeboxes.MAX_DISCS) { slot ->
            device.enqueue(HandheldJukeboxes.Song("track-$slot", "🎵 $slot", "abcd".repeat(1024), slot))
        }
        val gson = Gson()
        payload.write(data, gson.toJson(device))
        assertTrue(payload.contains(data))
        assertEquals(device, gson.fromJson(payload.read(data), HandheldJukeboxes.Device::class.java))
    }

    @Test fun `use the original string format up to the exact modified UTF limit and after shrinking`() {
        assertFalse(payload.contains(data))
        assertNull(payload.read(data))
        data.set(key, PersistentDataType.STRING, "new")
        assertEquals("new", payload.read(data))

        for (text in listOf("a".repeat(65535), "界".repeat(21845), "🎵".repeat(10922) + "abc")) {
            payload.write(data, text)
            assertSame(PersistentDataType.STRING, type)
            assertEquals(text, payload.read(data))
            payload.write(data, text + "x")
            assertSame(PersistentDataType.BYTE_ARRAY, type)
            assertEquals(text + "x", payload.read(data))
        }
        payload.write(data, "{}")
        assertSame(PersistentDataType.STRING, type)
        assertEquals("{}", payload.read(data))
    }
}
