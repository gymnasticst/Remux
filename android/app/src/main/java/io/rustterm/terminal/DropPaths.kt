package io.rustterm.terminal

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import io.rustterm.config.GuestPaths
import io.rustterm.config.StoragePaths
import java.io.File

/** Turns dropped content URIs into file paths the shell can use (copying only when there is no real path). */
object DropPaths {
    class Result(val paths: List<String>, val needsStorageAccess: Boolean)

    private const val MAX_COPY_BYTES = 2L * 1024 * 1024 * 1024

    /** Runs on a worker thread: copying a file can take a while. */
    fun resolve(ctx: Context, uris: List<Uri>, forLinux: Boolean): Result {
        val out = ArrayList<String>()
        var needsAccess = false
        for (uri in uris) {
            val host = hostPath(ctx, uri)
            val path = if (host != null) {
                if (host.startsWith("/storage/") || host.startsWith("/sdcard/")) {
                    if (!StorageSetup.hasAccess(ctx)) needsAccess = true
                }
                if (forLinux) {
                    GuestPaths.hostToGuest(host, Distro.rootfs(ctx).absolutePath)
                        ?: if (GuestPaths.visibleInGuest(host)) host else copy(ctx, uri, true)
                } else {
                    host
                }
            } else {
                copy(ctx, uri, forLinux)
            }
            if (path != null) out.add(path)
        }
        return Result(out, needsAccess)
    }

    private fun plausible(path: String) = path.startsWith("/storage/") || File(path).exists()

    private fun hostPath(ctx: Context, uri: Uri): String? {
        if (uri.scheme == ContentResolver.SCHEME_FILE) return uri.path
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        try {
            if (DocumentsContract.isDocumentUri(ctx, uri)) {
                val id = DocumentsContract.getDocumentId(uri)
                StoragePaths.documentPath(uri.authority ?: "", id, StorageSetup.primary())?.let { if (plausible(it)) return it }
            }
        } catch (_: Exception) {
        }
        return try {
            ctx.contentResolver.query(uri, arrayOf("_data"), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.takeIf { plausible(it) } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun displayName(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    } ?: uri.lastPathSegment

    /** Copies the content next to where the shell can see it; returns the path as the shell sees it. */
    private fun copy(ctx: Context, uri: Uri, forLinux: Boolean): String? {
        val raw = displayName(ctx, uri) ?: "dropped-file"
        val name = raw.map { if (it == '/' || it.code < 0x20) '_' else it }.joinToString("").take(120).ifBlank { "dropped-file" }
        val dir = if (forLinux) File(Distro.rootfs(ctx), "tmp/rustterm-drop") else File(ctx.cacheDir, "drop")
        dir.mkdirs()
        var target = File(dir, name)
        var n = 1
        while (target.exists()) target = File(dir, "${n++}-$name")
        try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val r = input.read(buf)
                        if (r < 0) break
                        total += r
                        if (total > MAX_COPY_BYTES) {
                            target.delete()
                            return null
                        }
                        out.write(buf, 0, r)
                    }
                }
            } ?: return null
        } catch (_: Exception) {
            target.delete()
            return null
        }
        return if (forLinux) "/tmp/rustterm-drop/${target.name}" else target.absolutePath
    }
}
