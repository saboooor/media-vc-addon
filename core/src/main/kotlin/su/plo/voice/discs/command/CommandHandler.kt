package su.plo.voice.discs.command

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import su.plo.slib.api.chat.component.McTextComponent
import su.plo.slib.api.command.McCommandSource
import su.plo.slib.api.permission.PermissionDefault
import su.plo.voice.api.server.PlasmoVoiceServer
import su.plo.voice.discs.utils.PluginKoinComponent
import su.plo.voice.discs.utils.extend.*
import java.util.concurrent.ConcurrentHashMap

class CommandHandler: CommandExecutor, TabCompleter, PluginKoinComponent {

    private val voiceServer: PlasmoVoiceServer? by getterOrNull()

    private val subCommands: MutableMap<String, SubCommand> = ConcurrentHashMap()

    fun <T : SubCommand> addSubCommand(subCommand: () -> T): CommandHandler {
        subCommand()
            .also { subCommands[it.name] = it }
            .also { registerPermissions(it.permissions) }
        return this
    }

    private fun registerPermissions(permissions: List<Pair<String, PermissionDefault>>) {
        val manager = voiceServer?.minecraftServer?.permissionManager
        val pluginManager = Bukkit.getPluginManager()
        permissions.forEach { (permission, default) ->
            val name = "pv.addon.discs.$permission"
            manager?.registerBukkit(name, default)

            // Simple Voice Chat also works without the Plasmo Voice permission manager.
            val bukkitDefault = org.bukkit.permissions.PermissionDefault.valueOf(default.name)
            for (node in listOf(name, "vc.addon.discs.$permission")) {
                if (pluginManager.getPermission(node) == null) {
                    pluginManager.addPermission(org.bukkit.permissions.Permission(node, bukkitDefault))
                }
            }
        }
    }

    private val unknownCommandComponent: McTextComponent
        get() = McTextComponent.translatable(
            "pv.addon.discs.error.unknown_subcommand",
            subCommands.keys.joinToString(", ")
        )

    override fun onCommand(sender: CommandSender, command: Command, label: String, arguments: Array<out String>): Boolean {
        val subCommand = arguments.getOrNull(0)?.let { subCommands[it] } ?: run {
            val source = voiceServer?.minecraftServer?.commandManager?.getCommandSource(sender)
            if (source != null) {
                source.sendMessage(unknownCommandComponent)
            } else {
                sender.sendMessage(Component.text("Unknown subcommand. Available: ${subCommands.keys.joinToString(", ")}", NamedTextColor.RED))
            }
            return false
        }

        subCommand.execute(sender, arguments)
        return true
    }

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        label: String,
        arguments: Array<out String>,
    ): List<String> {

        if (arguments.isEmpty()) return subCommands
            .filter { it.value.checkCanExecute(sender) }
            .keys
            .toList()

        val subCommand = arguments.getOrNull(0) ?: return listOf()

        if (arguments.size == 1) return subCommands
            .filter { it.key.startsWith(subCommand) && it.value.checkCanExecute(sender) }
            .keys
            .toList()

        subCommands[subCommand]?.let { return it.suggest(sender, arguments) }

        return listOf()
    }

    fun getTranslationStringByKey(key: String, source: McCommandSource): String {
        return voiceServer?.languages?.getServerLanguage(source)?.get(key) ?: key
    }
}
