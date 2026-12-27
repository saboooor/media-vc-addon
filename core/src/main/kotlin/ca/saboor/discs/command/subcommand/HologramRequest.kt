package ca.saboor.discs.command.subcommand

import ca.saboor.discs.event.HologramOffset
import ca.saboor.discs.event.HologramVisibility

internal data class HologramRequest(
    val queue: Boolean,
    val action: Action,
    val offset: HologramOffset = HologramOffset()
) {
    enum class Action { EDIT, DONE, GUI, MOVE, OFFSET, RESET, SHOW, HIDE, STATUS }

    fun visibility(current: HologramVisibility): HologramVisibility {
        val visible = action == Action.SHOW
        return if (queue) current.copy(queue = visible) else current.copy(main = visible)
    }

    fun destination(current: HologramOffset): HologramOffset? {
        val next = if (action == Action.MOVE)
            HologramOffset(current.x + offset.x, current.y + offset.y, current.z + offset.z)
        else offset
        return next.takeIf { it.x in -LIMIT..LIMIT && it.y in -LIMIT..LIMIT && it.z in -LIMIT..LIMIT }
    }

    companion object {
        const val LIMIT = 24.0
        private val displays = listOf("main", "queue")
        private val directions = listOf("up", "down", "north", "south", "east", "west")
        private val actions = Action.entries.map { it.name.lowercase() }

        private fun actionIndex(args: Array<out String>) = if (args.getOrNull(1)?.lowercase() in displays) 2 else 1

        fun suggestions(args: Array<out String>): List<String> {
            if (args.size < 2) return emptyList()
            val index = actionIndex(args)
            val choices = when {
                args.size == 2 -> displays + actions
                args.lastIndex == index -> actions
                args.lastIndex == index + 1 && args[index].equals("move", true) -> directions
                else -> emptyList()
            }
            return choices.filter { it.startsWith(args.last(), ignoreCase = true) }
        }

        fun parse(args: Array<out String>): HologramRequest? {
            val index = actionIndex(args)
            val queue = args.getOrNull(1).equals("queue", true)
            val name = args.getOrNull(index) ?: return HologramRequest(queue, Action.EDIT)
            val action = Action.entries.firstOrNull { it.name.equals(name, true) } ?: return null
            val count = args.size - index - 1
            fun number(i: Int) = args[index + i].toDoubleOrNull()?.takeIf { it.isFinite() }
            val offset = when (action) {
                Action.MOVE -> {
                    if (count !in 1..2) return null
                    val amount = if (count == 1) 0.25 else number(2) ?: return null
                    when (args[index + 1].lowercase()) {
                        "up" -> HologramOffset(y = amount)
                        "down" -> HologramOffset(y = -amount)
                        "north" -> HologramOffset(z = -amount)
                        "south" -> HologramOffset(z = amount)
                        "east" -> HologramOffset(x = amount)
                        "west" -> HologramOffset(x = -amount)
                        else -> return null
                    }
                }
                Action.OFFSET -> {
                    if (count != 3) return null
                    HologramOffset(number(1) ?: return null, number(2) ?: return null, number(3) ?: return null)
                }
                else -> {
                    if (count != 0) return null
                    HologramOffset()
                }
            }
            return HologramRequest(queue, action, offset)
        }
    }
}
