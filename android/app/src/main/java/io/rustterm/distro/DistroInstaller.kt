package io.rustterm.distro

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import org.tukaani.xz.XZInputStream

enum class Stage { INDEX, DOWNLOAD, VERIFY, EXTRACT, CONFIGURE, DONE }

class Progress(val stage: Stage, val done: Long, val total: Long, val message: String)

class InstallException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Memory XZ for Java may spend while unpacking an image. Rootfs tarballs are built with `xz -9`,
 * whose 64 MiB dictionary needs ~65640 KiB in the decoder — the former 64 MiB limit aborted the
 * Kali NetHunter install. Keep the budget bounded but above what real images need.
 */
internal const val XZ_MEMORY_LIMIT_KIB = 256 * 1024

interface Http {
    fun open(url: String): java.io.InputStream
    fun length(url: String): Long
    /** Optional HTTP Range resume; callers fall back to full downloads if unsupported. */
    fun openRange(url: String, from: Long): java.io.InputStream? = null
}

object JavaHttp : Http {
    private fun connect(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "Dexbox/0.1")
        return c
    }

    override fun open(url: String): java.io.InputStream {
        val c = connect(url)
        if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode} for $url")
        return c.inputStream
    }

    override fun openRange(url: String, from: Long): java.io.InputStream? {
        if (from <= 0) return open(url)
        val c = connect(url)
        c.setRequestProperty("Range", "bytes=$from-")
        if (c.responseCode != 206 ||
            !c.getHeaderField("Content-Range").orEmpty().startsWith("bytes $from-")) {
            c.disconnect()
            return null
        }
        return c.inputStream
    }

    override fun length(url: String): Long = try {
        val c = connect(url)
        c.requestMethod = "HEAD"
        c.contentLengthLong
    } catch (e: Exception) {
        -1L
    }
}

/**
 * Downloads, verifies and unpacks a distribution's root file system into [rootfs] (atomically: a
 * half-finished install never replaces a working one), then applies the distribution's configuration.
 */
class DistroInstaller(
    private val fs: FsOps,
    private val http: Http = JavaHttp,
) {
    fun install(
        def: DistroDef,
        rootfs: File,
        cacheDir: File,
        progress: (Progress) -> Unit,
        cancelled: () -> Boolean = { false },
    ) {
        cacheDir.mkdirs()
        val part = File(cacheDir, "rootfs-${def.id}.tar.gz.part")
        var layer: OciLayer? = null
        val failures = ArrayList<String>()
        for (base in def.bases) {
            if (cancelled()) throw InstallException("cancelled")
            try {
                progress(Progress(Stage.INDEX, 0, 0, "Contacting the mirror"))
                val metadata = http.open("$base/${def.metadataPath}").use { input ->
                    // Use InputStream.read, available on all supported Android API levels.
                    // Metadata is always capped before decoding to prevent unbounded allocations.
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (out.size() <= 1024 * 1024) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                    if (out.size() > 1024 * 1024) throw InstallException("image metadata too large")
                    out.toString("UTF-8")
                }
                val l = when (def.imageFormat) {
                    ImageFormat.OCI -> OciIndex.parseLayer(metadata)
                    ImageFormat.SHA256SUMS, ImageFormat.SHA256_FILE ->
                        ArchiveChecksums.lookup(metadata, def.archivePath.substringAfterLast('/'))
                } ?: throw InstallException("missing or unsupported image checksum")
                download("$base/${def.archivePath}", part, l, progress, cancelled)
                layer = l
                break
            } catch (e: InstallException) {
                if (e.message == "cancelled") throw e
                failures.add(e.message ?: e.toString())
            } catch (e: IOException) {
                failures.add(e.message ?: e.toString())
            }
        }
        if (layer == null) {
            val mismatch = failures.firstOrNull { it.contains("Checksum mismatch") }
            throw InstallException(mismatch ?: "Cannot download a verified ${def.title} image from its mirrors. Check the internet connection.${failures.lastOrNull()?.let { "\n($it)" } ?: ""}")
        }

        try {
            unpackVerified(def, rootfs, part, layer, progress, cancelled)
        } finally {
            part.delete()
        }
    }

    /**
     * Install a fully provisioned ARM64 image supplied by the APK itself.
     * Verify the complete compressed byte stream before extracting anything.
     * A bad/missing bundled image MUST NOT fall back to a network installation.
     */
    fun installBundled(
        def: DistroDef,
        rootfs: File,
        cacheDir: File,
        openAsset: () -> java.io.InputStream,
        expectedSha256: String,
        progress: (Progress) -> Unit,
        cancelled: () -> Boolean = { false },
    ) {
        require(Regex("[0-9a-f]{64}").matches(expectedSha256)) { "Invalid bundled rootfs digest" }
        // Offline assets are for new Ubuntu installations, never implicit migrations.
        if (rootfs.exists()) throw InstallException("Existing Ubuntu preserved; explicit migration is required")
        require(cacheDir.mkdirs() || cacheDir.isDirectory)
        val part = File(cacheDir, "rootfs-${def.id}-bundled.tar.gz.part")
        if (Files.isSymbolicLink(part.toPath())) throw InstallException("Unsafe bundled download cache link")
        val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        try {
            progress(Progress(Stage.DOWNLOAD, 0, 0, "Copying verified APK image"))
            openAsset().use { source ->
                FileOutputStream(part).use { dest ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) throw InstallException("cancelled")
                        val n = source.read(buffer)
                        if (n < 0) break
                        bytes += n
                        // A broken/malicious asset must not exhaust app storage.
                        if (bytes > 2_000_000_000L) throw InstallException("Bundled Ubuntu archive exceeds 2 GB")
                        digest.update(buffer, 0, n)
                        dest.write(buffer, 0, n)
                        if (bytes % (4 * 1024 * 1024) < buffer.size) {
                            progress(Progress(Stage.DOWNLOAD, bytes, 0, "Copying APK image"))
                        }
                    }
                    dest.fd.sync()
                }
            }
            progress(Progress(Stage.VERIFY, bytes, bytes, "Checking bundled SHA-256"))
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (bytes == 0L || actual != expectedSha256) {
                throw InstallException("Checksum mismatch in bundled Ubuntu image; existing data preserved")
            }
            unpackVerified(def, rootfs, part, OciLayer(actual, bytes), progress, cancelled)
        } finally {
            part.delete()
        }
    }

    private fun unpackVerified(
        def: DistroDef,
        rootfs: File,
        part: File,
        layer: OciLayer,
        progress: (Progress) -> Unit,
        cancelled: () -> Boolean,
    ) {
        val staging = File(rootfs.parentFile, rootfs.name + ".new")
        deleteTree(staging)
        try {
            progress(Progress(Stage.EXTRACT, 0, 0, "Unpacking"))
            val raw = FileInputStream(part)
            val stream = if (def.archiveXz) XZInputStream(raw, XZ_MEMORY_LIMIT_KIB) else GZIPInputStream(raw, 64 * 1024)
            stream.use { input ->
                TarExtractor.extract(
                    input, staging, fs,
                    { files, _ -> if (files % 100 == 0) progress(Progress(Stage.EXTRACT, files.toLong(), 0, "Unpacking ($files files)")) },
                    cancelled,
                    def.stripTopDir,
                )
            }
            progress(Progress(Stage.CONFIGURE, 0, 0, "Configuring"))
            def.configure(staging, fs)
            Provisioning.ensure(def, staging, fs)
            ImageHistory.prepareNewInstall(staging, fs)
            if (!GuestShellPath.isUsable(staging, def.shell.first())) {
                throw InstallException("${def.title} image has no usable ${def.shell.first()} shell. Existing Linux data was preserved.")
            }
            RootWriter(staging, fs).write(".installed", "${def.id}\n${def.release}\n${layer.sha256}\n")
            // Atomic-ish replacement on the same filesystem. Keep the previous
            // rootfs intact until the new image has been downloaded and configured.
            val backup = File(rootfs.parentFile, rootfs.name + ".previous")
            deleteTree(backup)
            if (rootfs.exists() && !rootfs.renameTo(backup)) throw InstallException("Cannot back up the old rootfs")
            if (!staging.renameTo(rootfs)) {
                if (backup.exists()) backup.renameTo(rootfs)
                throw InstallException("Cannot move the new root file system into place")
            }
            deleteTree(backup)
        } catch (e: Exception) {
            deleteTree(staging)
            throw e
        }
        progress(Progress(Stage.DONE, 1, 1, "Done"))
    }

    /** Resumes a verified mirror download when Range is available; never trusts a partial digest. */
    private fun download(url: String, part: File, layer: OciLayer, progress: (Progress) -> Unit, cancelled: () -> Boolean) {
        val provenance = File(part.parentFile, part.name + ".source")
        val expected = "$url\n${layer.sha256}"
        if (!provenance.isFile || provenance.readText() != expected) {
            part.delete()
            provenance.writeText(expected)
        }
        if (layer.size > 0 && part.length() > layer.size) part.delete()
        val previous = if (part.isFile) part.length() else 0L
        val resumed = if (previous > 0) http.openRange(url, previous) else null
        val keepPart = resumed != null
        if (!keepPart && previous > 0) part.delete()
        val digest = MessageDigest.getInstance("SHA-256")
        var done = if (keepPart) previous else 0L
        if (keepPart) {
            FileInputStream(part).use { src ->
                val block = ByteArray(64 * 1024)
                while (true) {
                    val count = src.read(block)
                    if (count < 0) break
                    digest.update(block, 0, count)
                }
            }
        }
        val input = resumed ?: http.open(url)
        input.use { source ->
            FileOutputStream(part, keepPart).use { output ->
                val block = ByteArray(64 * 1024)
                var lastReport = done
                while (true) {
                    if (cancelled()) throw InstallException("cancelled")
                    val count = source.read(block)
                    if (count < 0) break
                    output.write(block, 0, count)
                    digest.update(block, 0, count)
                    done += count
                    if (done - lastReport >= 128 * 1024 || done == layer.size) {
                        lastReport = done
                        progress(Progress(Stage.DOWNLOAD, done, layer.size, "Downloading"))
                    }
                }
            }
        }
        progress(Progress(Stage.VERIFY, 0, 0, "Verifying checksum"))
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if ((layer.size > 0 && done != layer.size) || actual != layer.sha256.lowercase()) {
            part.delete()
            provenance.delete()
            throw InstallException("Checksum mismatch or incomplete Ubuntu image")
        }
        provenance.delete()
    }

    companion object {
        /** Deletes a tree without following symlinks; makes read-only directories writable first. */
        fun deleteTree(dir: File) {
            val start: Path = dir.toPath()
            if (!Files.exists(start, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult {
                    d.toFile().setWritable(true, true)
                    d.toFile().setExecutable(true, true)
                    d.toFile().setReadable(true, true)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(f: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(f)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(d: Path, exc: IOException?): FileVisitResult {
                    Files.delete(d)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }
}
