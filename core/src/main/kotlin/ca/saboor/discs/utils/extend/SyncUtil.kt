package ca.saboor.discs.utils.extend

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.bukkit.block.Block
import kotlinx.coroutines.suspendCancellableCoroutine
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Server
import org.bukkit.entity.Entity
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.java.JavaPlugin
import su.plo.voice.api.server.PlasmoVoiceServer
import su.plo.voice.discs.utils.extend.suspendSync

private val isFolia by lazy {
    try {
        Class.forName("io.papermc.paper.threadedregions.RegionizedServer")
        true
    } catch (_: ClassNotFoundException) {
        false
    }
}

// Only resolve these newer API methods when running on Folia.
private object FoliaSchedulers {
    val region = Server::class.java.getMethod("getRegionScheduler")
    val executeAt = region.returnType.getMethod("execute", Plugin::class.java, Location::class.java, Runnable::class.java)
    val entity = Entity::class.java.getMethod("getScheduler")
    val executeFor = entity.returnType.getMethod(
        "execute", Plugin::class.java, Runnable::class.java, Runnable::class.java, Long::class.javaPrimitiveType
    )
}

/** An accepted task can still be retired if its entity goes away before the next tick. */
internal suspend fun <T> awaitScheduled(task: () -> T, schedule: (Runnable, Runnable) -> Boolean): T =
    suspendCancellableCoroutine { result ->
        val run = Runnable {
            if (result.isActive) result.resumeWith(runCatching(task))
        }
        val retired = Runnable { result.cancel(CancellationException("Entity scheduler retired")) }
        if (!schedule(run, retired)) retired.run()
    }

suspend fun <T> suspendSyncAt(
    location: Location,
    voiceServer: PlasmoVoiceServer?,
    plugin: JavaPlugin,
    task: () -> T
): T {
    if (voiceServer != null) return voiceServer.minecraftServer.suspendSync(location, task)
    return awaitScheduled(task) { run, _ ->
        if (isFolia) {
            val scheduler = FoliaSchedulers.region.invoke(Bukkit.getServer())
            FoliaSchedulers.executeAt.invoke(scheduler, plugin, location, run)
        } else {
            Bukkit.getScheduler().runTask(plugin, run)
        }
        true
    }
}

suspend fun <T> suspendSyncFor(
    entity: Entity,
    voiceServer: PlasmoVoiceServer?,
    plugin: JavaPlugin,
    task: () -> T
): T {
    if (voiceServer != null) return voiceServer.minecraftServer.suspendSync(entity, task)
    return awaitScheduled(task) { run, retired ->
        if (isFolia) {
            val scheduler = FoliaSchedulers.entity.invoke(entity)
            FoliaSchedulers.executeFor.invoke(scheduler, plugin, run, retired, 1L) as Boolean
        } else {
            Bukkit.getScheduler().runTask(plugin, run)
            true
        }
    }
}

private val nextFailureLog = java.util.concurrent.atomic.AtomicLong()
private val updateLogger = org.slf4j.LoggerFactory.getLogger("DiscsUpdates")

internal inline fun <T> updateSafely(item: T, update: (T) -> Unit) {
    try {
        update(item)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        val now = System.currentTimeMillis()
        val next = nextFailureLog.get()
        if (now >= next && nextFailureLog.compareAndSet(next, now + 10_000)) {
            val label = when (item) {
                is Block -> "${item.world.name} ${item.x} ${item.y} ${item.z}"
                is Entity -> item.uniqueId.toString()
                is Map.Entry<*, *> -> item.key.toString()
                else -> "region batch"
            }
            updateLogger.warn("Failed to update $label", failure)
        }
    }
}

/** Keep the number of outstanding region tasks bounded even on a busy server. */
internal suspend fun <T> Iterable<T>.inBatches(action: suspend (T) -> Unit) {
    for (batch in asSequence().chunked(32)) coroutineScope {
        for (item in batch) launch { updateSafely(item) { action(it) } }
    }
}

internal suspend fun Collection<Block>.updateByChunk(
    voiceServer: PlasmoVoiceServer?, plugin: JavaPlugin, update: (Block) -> Unit
) {
    groupBy { Triple(it.world, it.x shr 4, it.z shr 4) }.values.inBatches { blocks ->
        suspendSyncAt(blocks.first().location, voiceServer, plugin) {
            blocks.forEach { updateSafely(it, update) }
        }
    }
}
