package ca.saboor.discs.settings

import org.bukkit.NamespacedKey
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType

/** Keep existing string saves readable by older servers whenever the payload fits. */
internal class JukeboxPayload(private val key: NamespacedKey) {
    fun contains(data: PersistentDataContainer) =
        data.has(key, PersistentDataType.STRING) || data.has(key, PersistentDataType.BYTE_ARRAY)

    fun read(data: PersistentDataContainer): String? = when {
        data.has(key, PersistentDataType.STRING) -> data.get(key, PersistentDataType.STRING)
        data.has(key, PersistentDataType.BYTE_ARRAY) -> data.get(key, PersistentDataType.BYTE_ARRAY)?.decodeToString()
        else -> null
    }

    fun write(data: PersistentDataContainer, text: String) {
        if (fitsString(text)) {
            if (!data.has(key, PersistentDataType.STRING) || data.get(key, PersistentDataType.STRING) != text)
                data.set(key, PersistentDataType.STRING, text)
        } else data.set(key, PersistentDataType.BYTE_ARRAY, text.encodeToByteArray())
    }

    private fun fitsString(text: String): Boolean {
        // NBT uses writeUTF: an unsigned short byte count and 1–3 bytes per UTF-16 unit.
        val limit = 65535
        if (text.length <= limit / 3) return true
        if (text.length > limit) return false
        var bytes = 0
        for (char in text) {
            bytes += when (char.code) {
                in 1..127 -> 1
                in 0..2047 -> 2
                else -> 3
            }
            if (bytes > limit) return false
        }
        return true
    }
}
