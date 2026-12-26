package ca.saboor.discs.command.subcommand

import ca.saboor.discs.event.JukeboxVisualizer
import java.lang.reflect.Proxy
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koin.dsl.koinApplication
import su.plo.voice.discs.event.JukeboxEventListener
import su.plo.voice.discs.utils.KOIN_INSTANCE

class EffectCommandTest {
    private fun <T> proxy(type: Class<T>, answer: (String, Array<out Any?>) -> Any?): T =
        type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.firstOrNull()
                "toString" -> type.simpleName
                else -> answer(method.name, args.orEmpty())
            }
        })

    @Test fun `commands resolve and update the live jukebox listener`() {
        val previous = runCatching { KOIN_INSTANCE }.getOrNull()
        val app = koinApplication {}
        KOIN_INSTANCE = app.koin
        try {
            val jukeboxes = JukeboxEventListener()
            val controls = ControlCommand(jukeboxes, PlaylistCommand(jukeboxes), VisualizerCommand(JukeboxVisualizer(jukeboxes)))
            app.koin.loadModules(listOf(EffectCommand.bindings(jukeboxes, controls)))
            assertSame(controls, app.koin.get<ControlCommand>())
            val block = proxy(Block::class.java) { name, _ ->
                if (name == "getType") Material.JUKEBOX else error(name)
            }
            val permissions = mutableSetOf("vc.addon.discs.control", "vc.addon.discs.play", "vc.addon.discs.effect")
            var gameMode = GameMode.SURVIVAL
            val player = proxy(Player::class.java) { name, args ->
                when (name) {
                    "hasPermission" -> args.first() as String in permissions
                    "getGameMode" -> gameMode
                    "getTargetBlockExact" -> block
                    "sendMessage" -> null
                    else -> error(name)
                }
            }
            val command = EffectCommand()
            command.execute(player, arrayOf("effect", "echo"))
            assertTrue(jukeboxes.filterConfig(block).echo)
            command.execute(player, arrayOf("effect", "clear"))
            assertFalse(jukeboxes.filterConfig(block).echo)
            for (permission in permissions.toList()) {
                permissions.remove(permission)
                assertFalse(command.checkCanExecute(player))
                assertTrue(command.suggest(player, arrayOf("effect", "e")).isEmpty())
                assertTrue(command.suggest(player, arrayOf("effect", "tempo", "")).isEmpty())
                command.execute(player, arrayOf("effect", "echo"))
                assertFalse(jukeboxes.filterConfig(block).echo)
                permissions.add(permission)
            }
            permissions.clear()
            permissions.addAll(listOf("pv.addon.discs.control", "pv.addon.discs.play", "pv.addon.discs.effect"))
            assertTrue(command.checkCanExecute(player))
            assertTrue("echo" in command.suggest(player, arrayOf("effect", "e")))
            gameMode = GameMode.SPECTATOR
            assertFalse(command.checkCanExecute(player))
            assertTrue(command.suggest(player, arrayOf("effect", "")).isEmpty())
            command.execute(player, arrayOf("effect", "echo"))
            assertFalse(jukeboxes.filterConfig(block).echo)
        } finally {
            app.close()
            if (previous != null) KOIN_INSTANCE = previous
        }
    }
}
