package io.rustterm.install

import android.content.Context
import android.os.Build
import io.rustterm.core.Native
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Downloads the Debian userland and the PRoot binaries.
 *
 * PRoot comes from the Termux APT repository, unpacked with the Rust `.deb`
 * reader. If that download fails the app keeps working in native mode with
 * Android's own shell, so a broken repository never bricks the terminal.
 */
object DebianInstaller {

    data class Status(val step: String, val fraction: Float)

    private const val REPO = "https://packages.termux.dev/apt/termux-main"

    suspend fun install(
        context: Context,
        handle: Long,
        dataDir: File,
        onStatus: (Status) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
            val image = Native.imageUrl(abi)
                ?: return@withContext Result.failure(IOException("unsupported ABI: $abi"))
            val (url, sha) = image.split('|')

            val archive = File(context.cacheDir, "debian-rootfs.tar.xz")
            onStatus(Status("Downloading Debian", 0.02f))
            download(url, archive) { p -> onStatus(Status("Downloading Debian", 0.02f + p * 0.58f)) }

            onStatus(Status("Unpacking Debian", 0.62f))
            if (Native.installRootfs(handle, dataDir.absolutePath, archive.absolutePath, sha) < 0) {
                return@withContext Result.failure(IOException("could not unpack the Debian image"))
            }
            archive.delete()

            onStatus(Status("Installing PRoot", 0.85f))
            val prootOk = runCatching { installProot(context, handle, dataDir, abi) }.getOrDefault(false)
            onStatus(Status(if (prootOk) "Ready" else "Ready (native shell)", 1f))
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun archSlug(abi: String): String = when (abi) {
        "arm64-v8a" -> "aarch64"
        "armeabi-v7a", "armeabi" -> "arm"
        "x86_64" -> "x86_64"
        "x86" -> "i686"
        else -> "aarch64"
    }

    private fun installProot(context: Context, handle: Long, dataDir: File, abi: String): Boolean {
        val arch = archSlug(abi)
        val prefix = File(dataDir, "proot-env")
        prefix.mkdirs()

        for (pkg in listOf("proot", "libtalloc")) {
            val filename = resolvePackage(arch, pkg) ?: return false
            val deb = File(context.cacheDir, "$pkg.deb")
            download("$REPO/$filename", deb)
            if (Native.installDeb(handle, deb.absolutePath, prefix.absolutePath) < 0) return false
            deb.delete()
        }

        val binary = File(prefix, "usr/bin/proot")
        if (!binary.exists()) return false
        val target = File(dataDir, "bin/proot")
        target.parentFile?.mkdirs()
        binary.copyTo(target, overwrite = true)
        target.setExecutable(true, false)
        return true
    }

    private fun resolvePackage(arch: String, name: String): String? {
        val indexUrl = URL("$REPO/dists/stable/main/binary-$arch/Packages.gz")
        val index = (indexUrl.openConnection() as HttpURLConnection).let { connection ->
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            GZIPInputStream(connection.inputStream).bufferedReader().use { it.readText() }
        }
        return index.split("\n\n")
            .firstOrNull { stanza ->
                stanza.lineSequence().any { it.trim() == "Package: $name" }
            }
            ?.lineSequence()
            ?.firstOrNull { it.startsWith("Filename:") }
            ?.removePrefix("Filename:")
            ?.trim()
    }

    private fun download(url: String, dest: File, onProgress: (Float) -> Unit = {}) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        connection.inputStream.use { input ->
            val total = connection.contentLengthLong
            dest.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var written = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    written += read
                    if (total > 0) onProgress((written.toFloat() / total).coerceIn(0f, 1f))
                }
            }
        }
    }
}
