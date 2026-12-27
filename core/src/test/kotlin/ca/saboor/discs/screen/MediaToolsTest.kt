package ca.saboor.discs.screen

import java.io.File
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class MediaToolsTest {
    @TempDir lateinit var directory: File

    private fun script(name: String, body: String): File {
        assumeTrue(File("/bin/sh").canExecute())
        return File(directory, name).apply {
            writeText("#!/bin/sh\n$body\n")
            assertTrue(setExecutable(true))
        }
    }

    @Test fun `legacy selector drains noisy diagnostics before reading a valid stream URL`() {
        val executable = script("yt-dlp", """
            head -c 262144 /dev/zero >&2
            echo 'WARNING: skipping one format'
            echo 'https://example.org/video'
            echo 'https://example.org/audio'
        """.trimIndent())
        assertEquals("https://example.org/video", VideoSourceResolver.tryResolveWithYtDlp(
            "https://example.org", executable.path, false, 720))
    }

    @Test fun `concurrent resolution probes once and respects reload, launch failure and configuration`() {
        val count = File(directory, "count")
        val first = script("first", "echo probe >> '${count.path}'")
        val second = script("second", "echo probe >> '${count.path}'")
        try {
            runBlocking {
                val results = List(12) { async { FFmpegResolver.resolve(directory, first.path, false) } }.awaitAll()
                assertEquals(setOf(first.path), results.toSet())
                assertEquals(1, count.readLines().size)
                assertEquals(second.path, FFmpegResolver.resolve(directory, second.path, false))
                FFmpegResolver.clearCache()
                assertEquals(second.path, FFmpegResolver.resolve(directory, second.path, false))
                assertTrue(second.delete())
                assertThrows(IOException::class.java) { FFmpegResolver.start(ProcessBuilder(second.path)) }
                script("second", "echo probe >> '${count.path}'")
                assertEquals(second.path, FFmpegResolver.resolve(directory, second.path, false))
                assertEquals(4, count.readLines().size)
            }
        } finally {
            FFmpegResolver.clearCache()
        }
    }

    @Test fun `download button accepts web pages and can be disabled`() {
        assertEquals("https://example.org/mod", companionLink(" https://example.org/mod "))
        listOf("", "file:///mod", "https://", "not a URL", "https://user@example.org").forEach {
            assertNull(companionLink(it))
        }
    }
}
