package ca.saboor.discs.youtube

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal data class YtDlpResult(val exitCode: Int, val stdout: String, val stderr: String)

internal fun runYtDlp(
    command: List<String>,
    timeoutSeconds: Long,
    processes: MutableSet<Process>? = null,
    closed: AtomicBoolean? = null,
): YtDlpResult {
    val proc = ProcessBuilder(command).start()
    try {
        processes?.add(proc)
        if (closed?.get() == true) error("YouTube extractor is stopped")
        proc.outputStream.close()
        val stdout = Capture(proc.inputStream, 8 * 1024 * 1024, proc, true)
        val stderr = Capture(proc.errorStream, 64 * 1024, proc, false)
        val outThread = thread(isDaemon = true, name = "disc-ytdlp-output") { stdout.read() }
        val errThread = thread(isDaemon = true, name = "disc-ytdlp-error") { stderr.read() }
        check(proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) { "YouTube extraction timed out after ${timeoutSeconds}s" }
        outThread.join(1000); errThread.join(1000)
        check(!outThread.isAlive && !errThread.isAlive) { "YouTube extractor output did not close" }
        check(!stdout.overflow) { "YouTube extractor response exceeded the size limit" }
        return YtDlpResult(proc.exitValue(), stdout.text(), stderr.text())
    } finally {
        proc.descendants().forEach { it.destroyForcibly() }
        if (proc.isAlive) proc.destroyForcibly()
        processes?.remove(proc)
        runCatching { proc.inputStream.close(); proc.errorStream.close() }
    }
}

private class Capture(val input: InputStream, val limit: Int, val process: Process, val stopOnOverflow: Boolean) {
    private val bytes = ByteArrayOutputStream()
    @Volatile var overflow = false
    fun read() {
        runCatching {
            input.use {
                val buffer = ByteArray(8192)
                while (true) {
                    val count = it.read(buffer)
                    if (count < 0) break
                    val retained = minOf(count, limit - bytes.size())
                    if (retained > 0) bytes.write(buffer, 0, retained)
                    if (retained < count) { overflow = true; if (stopOnOverflow) { process.destroyForcibly(); break } }
                }
            }
        }
    }
    fun text(): String = bytes.toString(Charsets.UTF_8)
}
