package ca.saboor.discs.command.subcommand

import ca.saboor.discs.PlaybackDialogView
import ca.saboor.discs.utils.playlistContainer
import ca.saboor.discs.utils.queueJukebox
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import su.plo.voice.discs.command.SubCommand
import su.plo.voice.discs.event.JukeboxEventListener

class SeekCommand(
    private val jukeboxes: JukeboxEventListener,
    private val controlCommand: ControlCommand,
) : SubCommand() {
    override val name = "seek"

    override fun checkCanExecute(sender: CommandSender) =
        sender is Player && sender.gameMode != GameMode.SPECTATOR && controlCommand.checkCanExecute(sender)

    override fun suggest(source: CommandSender, arguments: Array<out String>): List<String> =
        if (arguments.size == 2 && checkCanExecute(source)) listOf("0", "1:30", "1:02:03", "+15", "-15")
            .filter { it.startsWith(arguments[1]) } else emptyList()

    override fun execute(sender: CommandSender, arguments: Array<out String>) {
        if (sender !is Player) {
            sender.sendMessage(Component.text("Run this command in-game.", NamedTextColor.RED))
            return
        }
        if (!checkCanExecute(sender)) {
            sender.sendMessage(Component.text("You cannot control this jukebox.", NamedTextColor.RED))
            return
        }
        val request = arguments.getOrNull(1)?.let(SeekTime::parse)
        if (arguments.size > 2 || (arguments.size == 2 && request == null)) {
            sender.sendMessage(Component.text("Usage: /disc seek [seconds|m:ss|h:mm:ss] (use + or - for a relative jump)", NamedTextColor.RED))
            return
        }

        val target = sender.getTargetBlockExact(8)
        val block = if (target?.type == Material.JUKEBOX) target else target?.state?.playlistContainer()?.queueJukebox()
        if (block == null || sender.location.distanceSquared(block.location.add(0.5, 0.5, 0.5)) > 64) {
            sender.sendMessage(Component.text("Look at a jukebox or its queue container within 8 blocks.", NamedTextColor.RED))
            return
        }
        val controls = jukeboxes.controlsByBlock[block]
        if (controls == null || !controls.seekable || controls.isStream || controls.duration <= 0) {
            sender.sendMessage(Component.text("This jukebox has no seekable track playing.", NamedTextColor.YELLOW))
            return
        }
        if (request == null) {
            controlCommand.show(sender, block, seek = true)
            return
        }
        controls.seekTo(request.resolve(controls.position))
        sender.sendMessage(PlaybackDialogView.progress(controls.initialPositionMs, controls.duration, false))
    }
}

internal class SeekTime private constructor(private val milliseconds: Long, private val relative: Boolean) {
    fun resolve(position: Long): Long {
        if (!relative) return milliseconds
        val start = position.coerceAtLeast(0)
        if (milliseconds > 0 && start > Long.MAX_VALUE - milliseconds) return Long.MAX_VALUE
        return (start + milliseconds).coerceAtLeast(0)
    }

    companion object {
        fun parse(text: String): SeekTime? {
            val sign = text.firstOrNull()
            val relative = sign == '+' || sign == '-'
            val fields = (if (relative) text.drop(1) else text).split(':', limit = 4)
            if (fields.size > 3) return null
            var seconds = 0L
            for ((index, field) in fields.withIndex()) {
                if (field.isEmpty() || field.any { it !in '0'..'9' }) return null
                val value = field.toLongOrNull() ?: return null
                if (index > 0 && (field.length != 2 || value >= 60)) return null
                val limit = Long.MAX_VALUE / 1000
                if (value > limit || seconds > (limit - value) / 60) return null
                seconds = seconds * 60 + value
            }
            return SeekTime(seconds * (if (sign == '-') -1000L else 1000L), relative)
        }
    }
}
