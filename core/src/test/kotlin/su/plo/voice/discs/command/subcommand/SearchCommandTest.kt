package su.plo.voice.discs.command.subcommand

import ca.saboor.discs.command.subcommand.JellyfinCommand
import ca.saboor.discs.jellyfin.JellyfinLibrary
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import net.kyori.adventure.text.TextComponent
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import su.plo.voice.discs.utils.KOIN_INSTANCE

class SearchCommandTest {
    @Test
    fun `Jellyfin aliases use the registered browser and its permission checks`(@TempDir folder: Path) {
        val file = folder.resolve("library.json")
        val command = JellyfinCommand(JellyfinLibrary(file))
        val previous = runCatching { KOIN_INSTANCE }.getOrNull()
        val app = koinApplication { modules(module { single { command } }) }
        val owner = UUID.randomUUID()
        val permissions = mutableSetOf("vc.addon.discs.search")
        val messages = mutableListOf<String>()
        val player = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "hasPermission" -> args[0] in permissions
                "getUniqueId" -> owner
                "sendMessage" -> { messages.add((args[0] as TextComponent).content()); null }
                else -> error(method.name)
            }
        } as Player
        KOIN_INSTANCE = app.koin
        try {
            val search = SearchCommand()
            assertTrue(search.suggest(player, arrayOf("search", "j")).isEmpty())
            search.execute(player, arrayOf("search", "jf", "demo"))
            assertTrue(messages.single().contains("No permission"))
            permissions.add("vc.addon.discs.jellyfin")
            assertTrue(search.suggest(player, arrayOf("search", "j")).isEmpty())
            permissions.add("pv.addon.discs.burn")
            assertEquals(listOf("jellyfin"), search.suggest(player, arrayOf("search", "j")))
            search.execute(player, arrayOf("search", "jellyfin", "demo"))
            assertTrue(messages.last().contains("/disc jellyfin connect"))
            assertFalse(Files.exists(file))
        } finally {
            if (previous != null) KOIN_INSTANCE = previous
            app.close()
        }
    }


    @Test
    fun `parses explicit youtube soundcloud and jellyfin search targets`() {
        assertEquals(
            SearchCommand.SearchTarget.Youtube("britney spears circus"),
            SearchCommand.parseSearchArgs(arrayOf("search", "youtube", "britney", "spears", "circus")),
        )
        assertEquals(
            SearchCommand.SearchTarget.Youtube("circus"),
            SearchCommand.parseSearchArgs(arrayOf("search", "yt", "circus")),
        )
        assertEquals(
            SearchCommand.SearchTarget.SoundCloud("tinyteaze circus"),
            SearchCommand.parseSearchArgs(arrayOf("search", "soundcloud", "tinyteaze", "circus")),
        )
        assertEquals(
            SearchCommand.SearchTarget.SoundCloud("tinyteaze"),
            SearchCommand.parseSearchArgs(arrayOf("search", "sc", "tinyteaze")),
        )
        assertEquals(
            SearchCommand.SearchTarget.Jellyfin("daft punk"),
            SearchCommand.parseSearchArgs(arrayOf("search", "jellyfin", "daft", "punk")),
        )
        assertEquals(
            SearchCommand.SearchTarget.Jellyfin("daft punk"),
            SearchCommand.parseSearchArgs(arrayOf("search", "jf", "daft", "punk")),
        )

        assertEquals(
            "ytsearch:britney spears",
            SearchCommand.searchIdentifier(SearchCommand.SearchTarget.Youtube("britney spears")),
        )
        assertEquals(
            "scsearch:britney spears",
            SearchCommand.searchIdentifier(SearchCommand.SearchTarget.SoundCloud("britney spears")),
        )
    }

    @Test
    fun `rejects missing or unknown search source or empty query`() {
        assertNull(SearchCommand.parseSearchArgs(arrayOf("search")))
        assertNull(SearchCommand.parseSearchArgs(arrayOf("search", "youtube")))
        assertNull(SearchCommand.parseSearchArgs(arrayOf("search", "youtube", "   ")))
        assertNull(SearchCommand.parseSearchArgs(arrayOf("search", "britney", "spears")))
    }
}
