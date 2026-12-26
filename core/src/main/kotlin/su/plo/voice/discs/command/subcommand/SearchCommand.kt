package su.plo.voice.discs.command.subcommand

import ca.saboor.discs.command.subcommand.JellyfinCommand
import ca.saboor.discs.dialog.PaperPlaybackDialog
import ca.saboor.discs.utils.extend.cleanArtistName
import ca.saboor.discs.utils.extend.cleanTrackName
import ca.saboor.discs.utils.extend.containsArtist
import ca.saboor.discs.utils.extend.suspendSyncFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.koin.core.component.inject
import su.plo.slib.api.chat.component.McTextComponent
import su.plo.slib.api.chat.style.McTextClickEvent
import su.plo.slib.api.chat.style.McTextHoverEvent
import su.plo.slib.api.permission.PermissionDefault
import su.plo.voice.api.server.player.VoiceServerPlayer
import su.plo.voice.discs.api.PlayerSearchEvent
import su.plo.voice.discs.command.SubCommand
import su.plo.voice.discs.utils.extend.*

class SearchCommand : SubCommand() {

    private val jellyfin: JellyfinCommand by inject()

    override val name = "search"

    override val permissions = listOf(
        "search" to PermissionDefault.OP
    )

    override fun suggest(source: CommandSender, arguments: Array<out String>): List<String> {

        val player = source.asPlayer() ?: return listOf()
        val voicePlayer = voiceServer?.let { player.asVoicePlayer(it) }

        if (!checkCanExecute(player)) return listOf()
        if (arguments.size <= 1) return listOf()
        if (arguments.size == 2) {
            val prefix = arguments[1].lowercase()
            return SEARCH_SOURCES.filter { it.startsWith(prefix) && (it != "jellyfin" || jellyfin.checkCanExecute(player)) }
        }

        return if (voicePlayer != null && voiceServer != null) {
            listOf(
                McTextComponent.translatable("pv.addon.discs.arg.search")
                    .render(voicePlayer, voiceServer!!)
                    .toPlainText()
            )
        } else {
            listOf("<search>")
        }
    }

    override fun execute(sender: CommandSender, arguments: Array<out String>) {
        val player = sender.asPlayer() ?: return
        val voicePlayer = voiceServer?.let { player.asVoicePlayer(it) }

        if (!checkCanExecute(player)) {
            if (voicePlayer != null) {
                voicePlayer.instance.sendTranslatable("pv.addon.discs.error.no_permission")
            } else {
                player.sendMessage(Component.text("No permission", NamedTextColor.RED))
            }
            return
        }

        val target = parseSearchArgs(arguments)
        if (target == null) {
            player.sendMessage(Component.text("Usage: /disc search <youtube|soundcloud|jellyfin> <query>", NamedTextColor.RED))
            return
        }

        if (voicePlayer != null && !PlayerSearchEvent(voicePlayer, target.query).callEvent()) return
        if (target is SearchTarget.Jellyfin) {
            // Browser actions check the session and grant playback only for the chosen item.
            jellyfin.execute(player, arrayOf("jellyfin", "search", target.query))
            return
        }
        scope.launch {
            val entries = try {
                audioPlayerManager.getPlaylist(searchIdentifier(target)).await().tracks.take(6).map { track ->
                    val identifier = if (target is SearchTarget.SoundCloud)
                        track.info.uri?.takeIf { it.isNotBlank() } ?: track.identifier else track.identifier
                    SearchEntry(identifier, track.info.title, track.info.author)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                debugLogger.log("Search failed", e)
                val errorMsg = e.message ?: "Unexpected error"
                suspendSyncFor(player, voiceServer, plugin) {
                    if (!player.isOnline) return@suspendSyncFor
                    if (voicePlayer != null) voicePlayer.instance.sendTranslatable("pv.addon.discs.error.search_fail", errorMsg)
                    else player.sendMessage(Component.text("Failed to get search result: $errorMsg", NamedTextColor.RED))
                }
                return@launch
            }
            suspendSyncFor(player, voiceServer, plugin) {
                if (player.isOnline && checkCanExecute(player)) showResults(player, voicePlayer, target, entries)
            }
        }
    }

    private fun showResults(player: Player, voicePlayer: VoiceServerPlayer?, target: SearchTarget, entries: List<SearchEntry>) {
        if (entries.isEmpty()) {
            if (voicePlayer != null) {
                voicePlayer.instance.sendTranslatable("pv.addon.discs.error.search_fail", "No results")
            } else {
                player.sendMessage(Component.text("No results found", NamedTextColor.RED))
            }
            return
        }

        if (PaperPlaybackDialog.isAvailable()) {
            val body = listOf(
                Component.text("Search: \"${target.query}\"", NamedTextColor.GOLD),
                Component.text("Hold a blank disc in hand and click a track to burn:", NamedTextColor.GRAY)
            )
            val buttons = mutableListOf<Pair<String, String>>()
            val labels = mutableMapOf<String, Component>()
            for (entry in entries) {
                val command = "/disc burn ${entry.identifier}"
                val cleanAuthor = entry.author.cleanArtistName()
                val cleanTitle = entry.title.cleanTrackName()
                val titleHasArtist = cleanAuthor.isNotBlank() && cleanTitle.containsArtist(cleanAuthor)
                val displayTitle = if (titleHasArtist) cleanTitle else "$cleanTitle - $cleanAuthor"
                val shortTitle = displayTitle.take(36)
                buttons += shortTitle to command
                labels[command] = PaperPlaybackDialog.icon("item/music_disc_cat", Component.text(shortTitle, NamedTextColor.YELLOW))
            }

            try {
                PaperPlaybackDialog.show(player, body, buttons, labels, "Search: ${target.query.take(20)}", columns = 1, buttonWidth = 320)
                return
            } catch (_: Throwable) {
                // Fall back to chat format below
            }
        }

        entries.take(5).forEach {
            val command = "/disc burn ${it.identifier}"
            val cleanAuthor = it.author.cleanArtistName()
            val cleanTitle = it.title.cleanTrackName()
            val titleHasArtist = cleanAuthor.isNotBlank() && cleanTitle.containsArtist(cleanAuthor)
            if (voicePlayer != null) {
                val component = if (titleHasArtist) {
                    McTextComponent.literal(cleanTitle)
                } else {
                    McTextComponent.translatable("pv.addon.discs.format.search_entry", cleanTitle, cleanAuthor)
                }
                    .hoverEvent(McTextHoverEvent.showText(McTextComponent.literal(command)))
                    .clickEvent(McTextClickEvent.suggestCommand(command))
                voicePlayer.instance.sendMessage(component)
            } else {
                val text = if (titleHasArtist) cleanTitle else "$cleanTitle by $cleanAuthor"
                val component = Component.text(text, NamedTextColor.YELLOW)
                    .hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(Component.text(command)))
                    .clickEvent(net.kyori.adventure.text.event.ClickEvent.suggestCommand(command))
                player.sendMessage(component)
            }
        }
    }

    override fun checkCanExecute(sender: CommandSender): Boolean =
        sender.hasPermission("pv.addon.discs.search") || sender.hasPermission("vc.addon.discs.search")

    internal data class SearchEntry(
        val identifier: String,
        val title: String,
        val author: String,
    )

    internal sealed class SearchTarget {
        abstract val query: String

        data class Youtube(override val query: String) : SearchTarget()
        data class SoundCloud(override val query: String) : SearchTarget()
        data class Jellyfin(override val query: String) : SearchTarget()
    }

    companion object {
        internal val SEARCH_SOURCES = listOf("youtube", "soundcloud", "jellyfin")

        /**
         * Parses `/disc search <youtube|soundcloud|jellyfin> <query>` arguments into a typed target,
         * or returns `null` when the source or query is missing or unrecognized.
         */
        internal fun parseSearchArgs(arguments: Array<out String>): SearchTarget? {
            if (arguments.size < 3) return null
            val query = arguments.drop(2).joinToString(" ").trim()
            if (query.isBlank()) return null
            return when (arguments[1].trim().lowercase()) {
                "youtube", "yt" -> SearchTarget.Youtube(query)
                "soundcloud", "sc" -> SearchTarget.SoundCloud(query)
                "jellyfin", "jf" -> SearchTarget.Jellyfin(query)
                else -> null
            }
        }

        internal fun searchIdentifier(target: SearchTarget): String = when (target) {
            is SearchTarget.Youtube -> "ytsearch:${target.query}"
            is SearchTarget.SoundCloud -> "scsearch:${target.query}"
            is SearchTarget.Jellyfin -> error("Jellyfin search uses JellyfinClient.browse directly")
        }

        internal fun searchIdentifier(query: String): String {
            val trimmed = query.trim()
            val lower = trimmed.lowercase()
            return when {
                lower.startsWith("ytsearch:") || lower.startsWith("ytmsearch:") || lower.startsWith("scsearch:") -> trimmed
                lower.startsWith("soundcloud:") -> "scsearch:${trimmed.substringAfter(':').trimStart()}"
                lower.startsWith("sc:") -> "scsearch:${trimmed.substringAfter(':').trimStart()}"
                else -> "ytsearch:$trimmed"
            }
        }
    }
}
