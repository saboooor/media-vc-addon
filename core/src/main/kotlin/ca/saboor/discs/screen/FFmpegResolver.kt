package ca.saboor.discs.screen

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.*
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

object FFmpegResolver {

    private val logger = org.slf4j.LoggerFactory.getLogger("FFmpegResolver")

    private data class Request(val folder: File, val configuredPath: String, val autoInstall: Boolean)
    private data class Resolution(val request: Request, val path: String)
    private val cached = AtomicReference<Resolution?>()
    private val discovery = Mutex()

    val isWindows: Boolean = System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")
    private val binaryName: String = if (isWindows) "ffmpeg.exe" else "ffmpeg"

    /**
     * Resolves an executable path for FFmpeg.
     * Searches in:
     * 1. Explicitly configured path in discs.toml
     * 2. Local server/plugin directory: plugins/vc-addon-discs/bin/ffmpeg, plugins/vc-addon-discs/ffmpeg, ./ffmpeg
     * 3. System PATH
     * 4. If autoInstall is true, attempts to download and unpack a portable static FFmpeg binary.
     */
    suspend fun resolve(
        dataFolder: File,
        configuredPath: String = "ffmpeg",
        autoInstall: Boolean = true,
        onProgress: ((String) -> Unit)? = null
    ): String? {
        val request = Request(dataFolder.absoluteFile, configuredPath, autoInstall)
        cached.get()?.takeIf { it.request == request }?.let { return it.path }
        return discovery.withLock {
            cached.get()?.takeIf { it.request == request }?.let { return it.path }
            val path = withContext(Dispatchers.IO) {
                val candidates = buildSet {
                    if (configuredPath.isNotBlank() && configuredPath != "ffmpeg") {
                        add(File(configuredPath).absoluteFile)
                        if (!File(configuredPath).isAbsolute) add(File(dataFolder, configuredPath).absoluteFile)
                    }
                    for (folder in listOf(File(dataFolder, "bin"), dataFolder, File("."))) {
                        for (name in listOf(binaryName, "ffmpeg", "ffmpeg.exe")) {
                            add(File(folder, name).absoluteFile.normalize())
                        }
                    }
                }
                candidates.firstOrNull { it.isFile && testExecutable(it.path) }?.path
                    ?: "ffmpeg".takeIf { testExecutable(it) }
                    ?: if (autoInstall) download(dataFolder, onProgress) else null
            }
            if (path != null) cached.set(Resolution(request, path))
            path
        }
    }

    fun clearCache() = cached.set(null)

    internal fun start(builder: ProcessBuilder): Process = try {
        builder.start()
    } catch (e: IOException) {
        val entry = cached.get()
        if (entry?.path == builder.command().first()) cached.compareAndSet(entry, null)
        throw e
    }

    fun testExecutable(path: String): Boolean {
        return try {
            val file = File(path)
            if (file.isFile) trySetExecutable(file)
            val process = ProcessBuilder(path, "-version")
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
            try {
                process.waitFor(3, TimeUnit.SECONDS) && process.exitValue() == 0
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } catch (e: IOException) {
            logger.debug("testExecutable failed for '$path': ${e.message}")
            false
        }
    }

    fun trySetExecutable(file: File) {
        try {
            if (!file.canExecute()) {
                file.setExecutable(true, false)
            }
            if (!file.canRead()) {
                file.setReadable(true, false)
            }
        } catch (_: Throwable) {}
    }

    /**
     * Downloads and installs a platform-specific static portable FFmpeg binary into plugins/vc-addon-discs/bin/.
     */
    suspend fun installStaticFFmpeg(dataFolder: File, onProgress: ((String) -> Unit)? = null): String? {
        return discovery.withLock {
            clearCache()
            withContext(Dispatchers.IO) {
                val local = File(dataFolder, "bin/$binaryName")
                if (local.isFile && testExecutable(local.absolutePath)) local.absolutePath
                else download(dataFolder, onProgress)
            }
        }
    }

    private fun download(dataFolder: File, onProgress: ((String) -> Unit)?): String? {
        val downloadUrl = getDownloadUrlForCurrentPlatform()
        if (downloadUrl == null) {
            val os = System.getProperty("os.name")
            val arch = System.getProperty("os.arch")
            logger.warn("Automatic FFmpeg download is not supported for platform: $os ($arch). Please upload a static ffmpeg binary to 'plugins/vc-addon-discs/bin/ffmpeg'.")
            onProgress?.invoke("Automatic FFmpeg download not supported for $os ($arch).")
            return null
        }

        val binDir = File(dataFolder, "bin")
        binDir.mkdirs()
        val targetFile = File(binDir, binaryName)
        val tempZip = File(binDir, "ffmpeg-download.tmp")

        try {
            logger.info("Downloading static portable FFmpeg from $downloadUrl ...")
            onProgress?.invoke("Downloading portable FFmpeg...")

            val conn = URI(downloadUrl).toURL().openConnection() as HttpURLConnection
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (vc-addon-discs)")
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.instanceFollowRedirects = true

            // Follow redirects manually if needed (GitHub releases redirect to AWS S3)
            var currentConn = conn
            var status = currentConn.responseCode
            var redirects = 0
            while ((status == HttpURLConnection.HTTP_MOVED_TEMP || status == HttpURLConnection.HTTP_MOVED_PERM || status == 307 || status == 308) && redirects < 5) {
                val location = currentConn.getHeaderField("Location") ?: break
                currentConn.disconnect()
                currentConn = URI(location).toURL().openConnection() as HttpURLConnection
                currentConn.setRequestProperty("User-Agent", "Mozilla/5.0 (vc-addon-discs)")
                currentConn.connectTimeout = 15000
                currentConn.readTimeout = 60000
                status = currentConn.responseCode
                redirects++
            }

            if (status != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP download failed with status $status")
            }

            currentConn.inputStream.use { input ->
                tempZip.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            logger.info("Unpacking FFmpeg binary to ${targetFile.absolutePath} ...")
            onProgress?.invoke("Extracting FFmpeg binary...")

            ZipFile(tempZip).use { zip ->
                val entry = zip.entries().asSequence().firstOrNull {
                    val name = it.name.lowercase(Locale.ROOT)
                    name == "ffmpeg" || name == "ffmpeg.exe" || name.endsWith("/ffmpeg") || name.endsWith("/ffmpeg.exe")
                } ?: throw IllegalStateException("ffmpeg binary not found inside downloaded archive")

                zip.getInputStream(entry).use { entryInput ->
                    targetFile.outputStream().use { targetOutput ->
                        entryInput.copyTo(targetOutput)
                    }
                }
            }

            tempZip.delete()
            trySetExecutable(targetFile)

            if (testExecutable(targetFile.absolutePath)) {
                logger.info("Static portable FFmpeg installed successfully at ${targetFile.absolutePath}")
                onProgress?.invoke("Static portable FFmpeg installed and verified successfully!")
                return targetFile.absolutePath
            } else {
                logger.warn("FFmpeg downloaded to ${targetFile.absolutePath} but failed execution test (container may enforce noexec).")
                onProgress?.invoke("FFmpeg downloaded but failed execution test (container may enforce noexec).")
                return null
            }
        } catch (e: Exception) {
            tempZip.delete()
            logger.error("Failed to automatically download and unpack FFmpeg: ${e.message}", e)
            onProgress?.invoke("Failed to install FFmpeg: ${e.message}")
            return null
        }
    }

    private fun getDownloadUrlForCurrentPlatform(): String? {
        val os = System.getProperty("os.name").lowercase(Locale.ROOT)
        val arch = System.getProperty("os.arch").lowercase(Locale.ROOT)

        val isArm = arch.contains("aarch64") || arch.contains("arm64")
        val isX64 = arch.contains("amd64") || arch.contains("x86_64")

        return when {
            os.contains("linux") && isX64 ->
                "https://github.com/ffbinaries/ffbinaries-prebuilt/releases/download/v6.1/ffmpeg-6.1-linux-64.zip"
            os.contains("linux") && isArm ->
                "https://github.com/ffbinaries/ffbinaries-prebuilt/releases/download/v6.1/ffmpeg-6.1-linux-arm-64.zip"
            os.contains("win") && isX64 ->
                "https://github.com/ffbinaries/ffbinaries-prebuilt/releases/download/v6.1/ffmpeg-6.1-win-64.zip"
            (os.contains("mac") || os.contains("darwin")) && isX64 ->
                "https://github.com/ffbinaries/ffbinaries-prebuilt/releases/download/v6.1/ffmpeg-6.1-macos-64.zip"
            else -> null
        }
    }
}

