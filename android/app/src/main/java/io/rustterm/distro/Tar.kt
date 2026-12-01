package io.rustterm.distro

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption

/** File-system operations the JDK cannot do portably (implemented with android.system.Os on Android). */
interface FsOps {
    fun symlink(target: String, link: File)
    fun hardlink(existing: File, link: File)
    fun chmod(file: File, mode: Int)
}

class TarException(message: String) : IOException(message)

/**
 * Minimal tar reader (ustar, GNU long names, pax headers) that extracts into [dest] with chroot semantics:
 * absolute symlinks inside the archive are resolved against [dest], never against the host file system.
 */
object TarExtractor {
    private const val BLOCK = 512

    fun extract(
        input: InputStream,
        dest: File,
        fs: FsOps,
        onProgress: ((files: Int, bytes: Long) -> Unit)? = null,
        cancelled: (() -> Boolean)? = null,
        /** Removes one wrapping top-level directory from every entry, as Kali's rootfs tarball needs. */
        stripTopDir: String? = null,
    ) {
        dest.mkdirs()
        val root = dest.canonicalFile
        val header = ByteArray(BLOCK)
        var longName: String? = null
        var longLink: String? = null
        var paxPath: String? = null
        var paxLink: String? = null
        var files = 0
        var bytes = 0L
        val hardlinks = ArrayList<Triple<String, String, Int>>()

        while (true) {
            if (cancelled?.invoke() == true) throw TarException("cancelled")
            if (!readFully(input, header)) break
            if (header.all { it.toInt() == 0 }) break
            verifyChecksum(header)
            val type = header[156].toInt().toChar()
            val size = parseNumber(header, 124, 12)
            var name = cString(header, 0, 100)
            val prefix = cString(header, 345, 155)
            val isUstar = cString(header, 257, 5) == "ustar"
            if (isUstar && prefix.isNotEmpty()) name = "$prefix/$name"
            var link = cString(header, 157, 100)
            val mode = parseNumber(header, 100, 8).toInt()

            when (type) {
                'L' -> {
                    longName = String(readData(input, size), Charsets.UTF_8).trimEnd('\u0000', '\n')
                    continue
                }
                'K' -> {
                    longLink = String(readData(input, size), Charsets.UTF_8).trimEnd('\u0000', '\n')
                    continue
                }
                'x' -> {
                    val (p, l) = parsePax(readData(input, size))
                    if (p != null) paxPath = p
                    if (l != null) paxLink = l
                    continue
                }
                'g' -> {
                    skip(input, size)
                    continue
                }
            }
            (paxPath ?: longName)?.let { name = it }
            (paxLink ?: longLink)?.let { link = it }
            longName = null; longLink = null; paxPath = null; paxLink = null
            if (stripTopDir != null) {
                fun under(p: String): String? = when {
                    p == stripTopDir -> ""
                    p.startsWith("$stripTopDir/") -> p.substring(stripTopDir.length + 1)
                    else -> null
                }
                val stripped = under(name.trimEnd('/'))
                if (stripped.isNullOrEmpty()) {
                    skip(input, size)
                    continue
                }
                name = stripped
                if (link.isNotEmpty()) {
                    // Only links that point into the wrapping directory are rewritten; relative targets
                    // such as "usr/bin" and absolute ones such as "/proc/mounts" keep their original form.
                    val absolute = link.startsWith("/")
                    val probe = if (absolute) link.trimStart('/') else link
                    under(probe)?.let { link = if (absolute) "/$it" else it }
                }
            }

            val rel = cleanPath(name)
            if (rel.isEmpty()) {
                skip(input, size)
                continue
            }
            when (type) {
                '0', '\u0000', '7' -> {
                    val target = resolveForWrite(root, rel)
                    target.parentFile?.mkdirs()
                    deleteExisting(target)
                    FileOutputStream(target).use { out ->
                        var remaining = size
                        val buf = ByteArray(64 * 1024)
                        while (remaining > 0) {
                            if (cancelled?.invoke() == true) throw TarException("cancelled")
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (n < 0) throw TarException("unexpected end of archive in $rel")
                            out.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                    skip(input, padding(size))
                    fs.chmod(target, (mode and 0x1FF) or 0x180) // keep rwx bits, force owner rw
                    bytes += size
                    files++
                }
                '5' -> {
                    val target = resolveForWrite(root, rel)
                    if (!Files.isDirectory(target.toPath())) {
                        deleteExisting(target)
                        target.mkdirs()
                    }
                    fs.chmod(target, (mode and 0x1FF) or 0x1C0) // owner rwx
                    skip(input, size)
                    files++
                }
                '2' -> {
                    val target = resolveForWrite(root, rel)
                    target.parentFile?.mkdirs()
                    deleteExisting(target)
                    fs.symlink(link, target)
                    skip(input, size)
                    files++
                }
                '1' -> {
                    hardlinks.add(Triple(rel, cleanPath(link), mode))
                    skip(input, size)
                }
                else -> skip(input, size + padding(size)) // devices, fifos: not needed in an app sandbox
            }
            onProgress?.invoke(files, bytes)
        }
        // Hard links last: their targets exist now. Falls back to a copy where links are not permitted.
        for ((rel, linkRel, mode) in hardlinks) {
            val target = resolveForWrite(root, rel)
            val source = resolveForWrite(root, linkRel)
            target.parentFile?.mkdirs()
            deleteExisting(target)
            try {
                fs.hardlink(source, target)
            } catch (e: Exception) {
                if (source.isFile) {
                    source.copyTo(target, overwrite = true)
                    // The copy is a new file, so it inherits the app umask instead of the header mode.
                    fs.chmod(target, (mode and 0x1FF) or 0x180)
                } else {
                    throw TarException("hard link target missing: $linkRel")
                }
            }
            files++
        }
        onProgress?.invoke(files, bytes)
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private fun padding(size: Long): Long = (BLOCK - size % BLOCK) % BLOCK

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return if (off == 0) false else throw TarException("truncated archive")
            off += n
        }
        return true
    }

    private fun skip(input: InputStream, count: Long) {
        var left = count
        val buf = ByteArray(8192)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw TarException("truncated archive")
            left -= n
        }
    }

    private fun readData(input: InputStream, size: Long): ByteArray {
        if (size > 1_000_000) throw TarException("oversized header record")
        val data = ByteArray(size.toInt())
        var off = 0
        while (off < data.size) {
            val n = input.read(data, off, data.size - off)
            if (n < 0) throw TarException("truncated archive")
            off += n
        }
        skip(input, padding(size))
        return data
    }

    private fun cString(b: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && b[end].toInt() != 0) end++
        return String(b, off, end - off, Charsets.UTF_8)
    }

    private fun parseNumber(b: ByteArray, off: Int, len: Int): Long {
        if (b[off].toInt() and 0x80 != 0) { // base-256 (large sizes)
            var v = (b[off].toInt() and 0x7F).toLong()
            for (i in 1 until len) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
            return v
        }
        var v = 0L
        var i = off
        while (i < off + len && b[i].toInt() == ' '.code) i++
        while (i < off + len) {
            val c = b[i].toInt()
            if (c < '0'.code || c > '7'.code) break
            v = v * 8 + (c - '0'.code)
            i++
        }
        return v
    }

    private fun verifyChecksum(h: ByteArray) {
        var sum = 0L
        for (i in 0 until BLOCK) sum += if (i in 148..155) 32 else (h[i].toInt() and 0xFF)
        val stored = parseNumber(h, 148, 8)
        if (sum != stored) throw TarException("bad tar header checksum")
    }

    private fun parsePax(data: ByteArray): Pair<String?, String?> {
        var path: String? = null
        var link: String? = null
        var i = 0
        while (i < data.size) {
            var sp = i
            while (sp < data.size && data[sp] != ' '.code.toByte()) sp++
            val len = String(data, i, sp - i).toIntOrNull() ?: break
            if (len <= 0 || i + len > data.size) break
            val rec = String(data, sp + 1, i + len - sp - 2, Charsets.UTF_8) // drop trailing '\n'
            val eq = rec.indexOf('=')
            if (eq > 0) {
                when (rec.substring(0, eq)) {
                    "path" -> path = rec.substring(eq + 1)
                    "linkpath" -> link = rec.substring(eq + 1)
                }
            }
            i += len
        }
        return path to link
    }

    /** Strips "./" and leading slashes; rejects ".." segments. */
    fun cleanPath(raw: String): String {
        val parts = raw.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) throw TarException("unsafe path in archive: $raw")
        return parts.joinToString("/")
    }

    private fun deleteExisting(f: File) {
        val p = f.toPath()
        if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) f.deleteRecursively() else Files.delete(p)
        }
    }

    /**
     * Resolves the directory part of [rel] inside [root] as a chroot would: absolute symlink targets are
     * interpreted relative to [root] and `..` can never climb above it. The last component is not followed.
     */
    fun resolveForWrite(root: File, rel: String): File {
        val segs = rel.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return root
        var cur = root
        var depth = 0
        // java.util.ArrayDeque works on API 26 and does not depend on
        // Kotlin stdlib's ArrayDeque API (which differs by compiler version).
        val queue = java.util.ArrayDeque(segs.dropLast(1))
        while (queue.isNotEmpty()) {
            val seg = queue.removeFirst()
            when (seg) {
                "." -> continue
                ".." -> {
                    if (cur != root) cur = cur.parentFile
                    continue
                }
            }
            val next = File(cur, seg)
            val p = next.toPath()
            if (Files.isSymbolicLink(p)) {
                if (++depth > 40) throw TarException("too many symbolic links: $rel")
                val t = Files.readSymbolicLink(p).toString()
                if (t.startsWith("/")) cur = root
                val parts = t.split('/').filter { it.isNotEmpty() }
                for (x in parts.asReversed()) queue.addFirst(x)
                continue
            }
            cur = next
        }
        return File(cur, segs.last())
    }
}
