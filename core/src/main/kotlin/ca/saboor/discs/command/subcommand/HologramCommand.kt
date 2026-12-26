package ca.saboor.discs.command.subcommand

import ca.saboor.discs.command.subcommand.HologramRequest.Action
import ca.saboor.discs.event.JukeboxProgressDisplay
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.Chest
import org.bukkit.block.DoubleChest
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import su.plo.slib.api.permission.PermissionDefault
import su.plo.voice.discs.command.SubCommand
import su.plo.voice.discs.event.JukeboxEventListener
import su.plo.voice.discs.utils.extend.getValue
import su.plo.voice.discs.utils.extend.getterOrNull

class HologramCommand(
    private val jukeboxes: JukeboxEventListener,
    private val controlCommand: ControlCommand,
    private val editor: VisualizerCommand,
) : SubCommand() {

    private val progressDisplay: JukeboxProgressDisplay? by getterOrNull<JukeboxProgressDisplay>()

    override val name = "hologram"
    override val permissions = listOf("control" to PermissionDefault.TRUE)

    override fun checkCanExecute(sender: CommandSender) = controlCommand.checkCanExecute(sender)

    override fun execute(sender: CommandSender, arguments: Array<out String>) {
        val player = sender as? Player ?: run {
            sender.sendMessage(Component.text("Only players can use this command.", NamedTextColor.RED))
            return
        }
        if (!checkCanExecute(player)) return
        val request = HologramRequest.parse(arguments) ?: run {
            player.sendMessage(Component.text("Usage: /disc hologram [main|queue] [edit|done|gui|show|hide|status|reset]", NamedTextColor.RED))
            player.sendMessage(Component.text("Position with move <up|down|north|south|east|west> [amount] or offset <x> <y> <z>.", NamedTextColor.RED))
            return
        }
        if (request.action == Action.DONE) {
            editor.finishEditing(player)
            return
        }
        if (player.gameMode == GameMode.SPECTATOR) return
        val display = progressDisplay ?: run {
            player.sendMessage(Component.text("Holograms are not available on this server version.", NamedTextColor.RED))
            return
        }
        val block = findTargetJukebox(player) ?: run {
            player.sendMessage(Component.text("Look at a jukebox or its queue container within 6 blocks.", NamedTextColor.RED))
            return
        }
        val queue = request.queue
        when (request.action) {
            Action.EDIT -> return editor.editHologram(player, block, queue)
            Action.GUI -> return controlCommand.showHologramDialog(player, block)
            Action.DONE -> return
            Action.RESET -> display.resetOffset(block, queue)
            Action.MOVE, Action.OFFSET -> {
                val target = request.destination(display.getOffset(block, queue)) ?: run {
                    player.sendMessage(Component.text("Keep each offset within ±${HologramRequest.LIMIT.toInt()} blocks.", NamedTextColor.RED))
                    return
                }
                display.setOffset(block, target.x, target.y, target.z, queue = queue)
            }
            Action.SHOW, Action.HIDE -> {
                val current = display.visibility(block)
                val updated = request.visibility(current)
                if (updated != current) display.setVisibility(block, updated)
            }
            Action.STATUS -> Unit
        }
        val name = if (queue) "Queue" else "Main"
        val visibility = display.visibility(block)
        val enabled = if (queue) visibility.queue else visibility.main
        val offset = display.getOffset(block, queue)
        player.sendMessage(Component.text(
            "$name hologram · ${if (enabled) "enabled" else "hidden"} · offset (${offset.x}, ${offset.y}, ${offset.z})",
            NamedTextColor.GREEN
        ))
    }

    private fun findTargetJukebox(player: Player): Block? {
        val target = player.getTargetBlockExact(6)
        if (target != null) {
            if (target.type == Material.JUKEBOX) return target
            val below = target.getRelative(BlockFace.DOWN)
            if (below.type == Material.JUKEBOX) return below
            val chestState = target.state as? Chest
            val doubleChest = chestState?.inventory?.holder as? DoubleChest
            val leftJukebox = (doubleChest?.leftSide as? Chest)?.block?.getRelative(BlockFace.DOWN)
            if (leftJukebox?.type == Material.JUKEBOX) return leftJukebox
            val rightJukebox = (doubleChest?.rightSide as? Chest)?.block?.getRelative(BlockFace.DOWN)
            if (rightJukebox?.type == Material.JUKEBOX) return rightJukebox
        }

        // Keep the nearby shortcut only when it identifies a single jukebox.
        return jukeboxes.controlsByBlock.keys.singleOrNull {
            it.world == player.world && it.location.distanceSquared(player.location) <= 64
        }
    }

    override fun suggest(sender: CommandSender, arguments: Array<out String>): List<String> =
        if (checkCanExecute(sender)) HologramRequest.suggestions(arguments) else emptyList()
}
