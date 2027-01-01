package ca.saboor.discs.jellyfin

import com.google.gson.Gson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Server-private token store. A disc grants playback of one selected item, not library access. */
class JellyfinLibrary(private val file: Path,
    private val persist: (Path, String) -> Unit = ::writePrivateFile) {
    class Connection(val id: UUID, val owner: UUID, val session: JellyfinClient.Session,
        private val directPlay: Boolean = false,
        val videoMaxHeight: Int? = null) {
        // Missing fields in existing Gson stores default to false, retaining transcoding.
        val transcodingEnabled: Boolean get() = !directPlay
        override fun toString() = "Jellyfin connection $id"
    }
    data class Grant(val id: UUID, val connection: UUID, val mediaId: String, val label: String, val type: String? = "Audio", val durationMs: Long = 0) {
        internal val isVideo get() = when (type) {
            "Movie", "Episode", "MusicVideo", "Video" -> true
            else -> false
        }
    }
    private class State(val connections: List<Connection> = emptyList(), val grants: List<Grant> = emptyList())
    private class Snapshot(val connections: Map<UUID, Connection>, val grants: Map<UUID, Grant>) {
        val byId = connections.values.associateBy { it.id }
        val byMedia = grants.values.associateBy { it.connection to it.mediaId }
    }
    private val pendingBurns = mutableMapOf<String, Int>()
    private val retireListeners = java.util.concurrent.CopyOnWriteArraySet<(Connection) -> Unit>()
    internal fun onRetire(listener: (Connection) -> Unit): AutoCloseable {
        retireListeners.add(listener)
        return AutoCloseable { retireListeners.remove(listener) }
    }
    private val gson = Gson()
    @Volatile private var snapshot: Snapshot
    init {
        val state = if (Files.exists(file)) gson.fromJson(Files.readString(file), State::class.java) else State()
        state.connections.forEach { connection ->
            require(JellyfinClient.normalizeUrl(connection.session.baseUrl) == connection.session.baseUrl)
            JellyfinClient.mediaId(connection.session.userId)
            JellyfinClient.authorization(connection.session.deviceId, connection.session.token)
        }
        state.grants.forEach { JellyfinClient.mediaId(it.mediaId) }
        snapshot = Snapshot(state.connections.associateBy { it.owner }, state.grants.associateBy { it.id })
    }
    fun connection(owner: UUID): Connection? = snapshot.connections[owner]

    // Writers serialize with each other; readers keep using the last durable immutable snapshot.
    @Synchronized fun connect(owner: UUID, session: JellyfinClient.Session): Connection {
        val id = UUID.nameUUIDFromBytes("$owner|${session.baseUrl}|${session.userId}".toByteArray(Charsets.UTF_8))
        val old = snapshot.connections[owner]?.takeIf { it.id == id }
        val connection = Connection(id, owner, session, old?.transcodingEnabled == false, old?.videoMaxHeight)
        commit(Snapshot(snapshot.connections + (owner to connection), snapshot.grants))
        return connection
    }
    @Synchronized fun setTranscoding(owner: UUID, enabled: Boolean? = null): Connection {
        val old = snapshot.connections[owner] ?: throw JellyfinException("Connect to Jellyfin first with /disc jellyfin connect.")
        val next = Connection(old.id, old.owner, old.session, !(enabled ?: !old.transcodingEnabled), old.videoMaxHeight)
        commit(Snapshot(snapshot.connections + (owner to next), snapshot.grants))
        return next
    }
    @Synchronized fun setVideoMaxHeight(owner: UUID, maxHeight: Int?): Connection {
        val old = snapshot.connections[owner] ?: throw JellyfinException("Connect to Jellyfin first with /disc jellyfin connect.")
        val next = Connection(old.id, old.owner, old.session, !old.transcodingEnabled, maxHeight)
        commit(Snapshot(snapshot.connections + (owner to next), snapshot.grants))
        return next
    }
    @Synchronized fun disconnect(owner: UUID): Connection? {
        val old = snapshot.connections[owner] ?: return null
        commit(Snapshot(snapshot.connections - owner, snapshot.grants))
        return old
    }
    @Synchronized fun grant(connection: Connection, media: JellyfinClient.Media): String {
        return reserve(connection, media).also { finishBurn(it, true) }
    }

    // Only a newly written grant can be rolled back. Concurrent burns share it,
    // and the first successful burn makes the reference permanent for every copy.
    @Synchronized internal fun reserve(connection: Connection, media: JellyfinClient.Media): String {
        check(snapshot.connections[connection.owner] === connection) { "Jellyfin connection changed. Open the menu again." }
        val prior = snapshot.byMedia[connection.id to media.id]
        if (prior != null && prior.label == media.label && prior.type == media.type && prior.durationMs == media.durationMs) {
            val reference = "jellyfin:${prior.id}"
            pendingBurns.computeIfPresent(reference) { _, count -> count + 1 }
            return reference
        }
        val grant = Grant(UUID.randomUUID(), connection.id, media.id, media.label, media.type, media.durationMs)
        commit(Snapshot(snapshot.connections, snapshot.grants + (grant.id to grant)))
        return "jellyfin:${grant.id}".also { pendingBurns[it] = 1 }
    }

    @Synchronized internal fun finishBurn(identifier: String, burned: Boolean) {
        val count = pendingBurns[identifier] ?: return
        if (burned) pendingBurns.remove(identifier)
        else if (count > 1) pendingBurns[identifier] = count - 1
        else {
            pendingBurns.remove(identifier)
            revoke(identifier)
        }
    }
    @Synchronized fun revoke(identifier: String) {
        val id = parseReference(identifier) ?: return
        if (id !in snapshot.grants) return
        commit(Snapshot(snapshot.connections, snapshot.grants - id))
    }
    fun resolve(identifier: String): Pair<Connection, Grant> {
        val current = snapshot
        val grant = parseReference(identifier)?.let { current.grants[it] }
            ?: throw JellyfinException("This Jellyfin disc is not registered on this server.")
        val connection = current.byId[grant.connection]
            ?: throw JellyfinException("The owner of this disc needs to reconnect Jellyfin.")
        return connection to grant
    }
    private fun commit(next: Snapshot) {
        persist(file, gson.toJson(State(next.connections.values.toList(), next.grants.values.toList())))
        val previous = snapshot
        snapshot = next
        if (previous.connections !== next.connections) {
            for ((owner, old) in previous.connections) {
                if (next.connections[owner]?.session !== old.session) retireListeners.forEach { it(old) }
            }
        }
    }
    companion object {
        private fun writePrivateFile(file: Path, json: String) {
            Files.createDirectories(file.parent)
            val temp = Files.createTempFile(file.parent, "jellyfin-", ".tmp")
            try {
                try { Files.setPosixFilePermissions(temp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
                catch (_: UnsupportedOperationException) {}
                Files.writeString(temp, json)
                try { Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING) }
            } finally { Files.deleteIfExists(temp) }
        }
        fun parseReference(value: String): UUID? = if (!value.startsWith("jellyfin:")) null
            else runCatching { UUID.fromString(value.removePrefix("jellyfin:")) }.getOrNull()
    }
}
