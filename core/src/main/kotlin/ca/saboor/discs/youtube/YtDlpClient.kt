package ca.saboor.discs.youtube

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One extraction service for audio and screen video. Never invokes a command shell. */
internal class YtDlpClient(
    private val executable: String,
    private val configFile: String = "",
    private val timeoutSeconds: Long = 25,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    data class Media(val id: String, val title: String, val author: String, val durationMs: Long,
        val live: Boolean, val url: String?, val headers: Map<String, String>, val format: String) {
        val watchUrl get() = "https://www.youtube.com/watch?v=$id"
    }
    private data class Cached(val media: Media, val until: Long)
    private val cache = ConcurrentHashMap<String, Cached>()
    private val pending = ConcurrentHashMap<String, CompletableFuture<Media>>()
    private val processes = ConcurrentHashMap.newKeySet<Process>()
    private val slots = Semaphore(2)
    private val closed = AtomicBoolean()

    fun audio(id: String): Media = resolve(id, "bestaudio/best")
    fun video(id: String, height: Int): Media {
        val limit = height.coerceIn(144, 2160)
        return resolve(id, "bestvideo[height<=$limit]/best[height<=$limit]")
    }

    private fun resolve(id: String, format: String): Media {
        require(id.matches(Regex("[A-Za-z0-9_-]{11}"))) { "Invalid YouTube video ID" }
        val key = "$id:$format"
        cache[key]?.takeIf { clock() < it.until }?.let { return it.media }
        val result = CompletableFuture<Media>()
        while (true) {
            val existing = pending.putIfAbsent(key, result) ?: break
            try {
                return existing.get(timeoutSeconds + 5, TimeUnit.SECONDS)
            } catch (failure: java.util.concurrent.ExecutionException) {
                // Another wall abandoned its request. A remaining viewer can take ownership.
                if (failure.cause !is InterruptedException) throw failure
                pending.remove(key, existing)
            }
        }
        try {
            val json = run(listOf("--no-playlist", "-f", format, "--", "https://www.youtube.com/watch?v=$id"))
            val media = parseMedia(json)
            require(media.id == id && media.url != null) { "yt-dlp did not return a playable YouTube stream" }
            val expires = URI(media.url).rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("expire=") }
                ?.substringAfter('=')?.toLongOrNull()?.let { it * 1000 - 60_000 } ?: Long.MAX_VALUE
            if (cache.size >= 128) cache.clear()
            cache[key] = Cached(media, minOf(clock() + 5 * 60_000, expires))
            result.complete(media)
            return media
        } catch (e: Exception) {
            result.completeExceptionally(e)
            throw e
        } finally { pending.remove(key, result) }
    }

    fun playlist(identifier: String): Pair<String, List<Media>> {
        val target = if (identifier.startsWith("ytsearch:") || identifier.startsWith("ytmsearch:"))
            "ytsearch10:${identifier.substringAfter(':')}" else identifier
        val json = run(listOf("--yes-playlist", "--flat-playlist", "--playlist-end", "500", "--", target))
        val entries = json.getAsJsonArray("entries")?.mapNotNull { entry ->
            runCatching { parseMedia(entry.asJsonObject, flat = true) }.getOrNull()
        }.orEmpty()
        return text(json, "title", "YouTube") to entries
    }

    private fun run(arguments: List<String>): JsonObject {
        check(!closed.get()) { "YouTube extractor is stopped" }
        check(slots.tryAcquire(2, TimeUnit.SECONDS)) { "YouTube extractor is busy; retry shortly" }
        try {
            check(!closed.get()) { "YouTube extractor is stopped" }
            val command = mutableListOf(executable, "--ignore-config")
            if (configFile.isNotBlank()) command.addAll(listOf("--config-locations", configFile))
            command.addAll(listOf("--dump-single-json", "--skip-download", "--no-progress", "--no-warnings",
                "--socket-timeout", "10", "--retries", "1", "--extractor-retries", "1"))
            command.addAll(arguments)
            val result = runYtDlp(command, timeoutSeconds, processes, closed)
            if (result.exitCode != 0) {
                // Do not expose cookies, signed URLs or config-file diagnostics to players/logs.
                val issue = ca.saboor.discs.audio.PlaybackFailure.youtubeIssue(result.stderr)
                val reason = when (issue) {
                    ca.saboor.discs.audio.PlaybackFailure.YoutubeIssue.RATE_LIMIT -> "YouTube rate limit exceeded; retry later"
                    ca.saboor.discs.audio.PlaybackFailure.YoutubeIssue.BOT_CHECK -> "YouTube bot verification required; check the yt-dlp PO-token provider"
                    else -> "YouTube extraction failed; check yt-dlp, its configured PO-token provider and content availability"
                }
                throw IllegalStateException(reason)
            }
            return JsonParser.parseString(result.stdout).asJsonObject
        } catch (e: java.io.IOException) {
            throw IllegalStateException("Could not run yt-dlp; check youtube_source.ytdlp_path and executable permissions")
        } finally {
            slots.release()
        }
    }

    override fun close() {
        closed.set(true)
        processes.forEach { proc -> proc.descendants().forEach { it.destroyForcibly() }; proc.destroyForcibly() }
        cache.clear()
    }

    companion object {
        private fun text(json: JsonObject, key: String, fallback: String = "") =
            json.get(key)?.takeUnless { it.isJsonNull }?.asString ?: fallback
        internal fun parseMedia(json: JsonObject, flat: Boolean = false): Media {
            val id = text(json, "id")
            require(id.matches(Regex("[A-Za-z0-9_-]{11}")))
            val url = if (flat) null else text(json, "url").takeIf { it.isNotBlank() }
            url?.let { require(URI(it).scheme in listOf("http", "https") && URI(it).host != null) }
            val headers = if (flat) emptyMap() else json.getAsJsonObject("http_headers")?.entrySet()?.associate { it.key to it.value.asString }.orEmpty()
            return Media(id, text(json, "title", id), text(json, "uploader", text(json, "channel", "YouTube")),
                ((json.get("duration")?.takeUnless { it.isJsonNull }?.asDouble ?: 0.0) * 1000).toLong(),
                json.get("is_live")?.takeUnless { it.isJsonNull }?.asBoolean ?: (text(json, "live_status") == "is_live"),
                url, headers, text(json, "format", "yt-dlp audio"))
        }
    }
}
