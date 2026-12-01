package io.rustterm.terminal

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import org.json.JSONObject

/** User-triggered Android SAF export of a verified Remux backup and its checksum manifest.
 * No routine cleanup, no implicit migration, no user-provided filesystem path is trusted.
 */
object BackupSafExport {
    private val archiveName = Regex("(rustterm|remux)-(full|selective)-[0-9]{8}T[0-9]{6}-[0-9a-f]{8}\\.tar\\.gz(\\.gpg)?")

    fun validName(name: String): Boolean = name.length <= 110 && archiveName.matches(name)

    fun privateDirectory(ctx: Context): File {
        val dir = File(ctx.filesDir, "backups")
        require(!java.nio.file.Files.isSymbolicLink(dir.toPath())) { "Unsafe backup directory" }
        require(dir.isDirectory || dir.mkdirs()) { "Cannot create private Android backup directory" }
        android.system.Os.chmod(dir.absolutePath, 0x1C0) // 0700
        return dir
    }

    private fun digest(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { source ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                md.update(buffer, 0, count)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun digestUri(ctx: Context, uri: Uri): String {
        val md = MessageDigest.getInstance("SHA-256")
        val input = ctx.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("SAF provider did not allow export verification")
        input.use { source ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                md.update(buffer, 0, count)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Exports without reading the whole backup into RAM. Only after BOTH exported
     * documents can be reread and verified do we write an .exported receipt.
     */
    fun export(ctx: Context, treeUri: Uri, name: String) {
        require(validName(name)) { "Invalid backup file name" }
        val directory = privateDirectory(ctx)
        val archive = File(directory, name)
        val manifest = File(directory, "$name.json")
        require(archive.isFile && !java.nio.file.Files.isSymbolicLink(archive.toPath())) { "Archive unavailable" }
        require(manifest.isFile && !java.nio.file.Files.isSymbolicLink(manifest.toPath())) { "Manifest unavailable" }
        val info = JSONObject(manifest.readText(Charsets.UTF_8))
        val expected = info.getString("sha256")
        require(digest(archive) == expected && info.getLong("size") == archive.length()) {
            "Archive checksum does not match its manifest"
        }
        val resolver = ctx.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        val created = ArrayList<Uri>()
        try {
            for ((source, mime) in listOf(archive to "application/octet-stream", manifest to "application/json")) {
                val document = DocumentsContract.createDocument(resolver, parent, mime, source.name)
                    ?: throw IllegalStateException("Android SAF refused to create ${source.name}")
                created.add(document)
                resolver.openOutputStream(document, "w")?.use { output ->
                    FileInputStream(source).use { input -> input.copyTo(output, 64 * 1024) }
                    output.flush()
                } ?: throw IllegalStateException("Android SAF refused output stream")
                require(digestUri(ctx, document) == digest(source)) { "SAF export integrity check failed" }
            }
            val receipt = File(directory, "$name.exported")
            val temporary = File(directory, ".$name.receipt-tmp")
            require(!java.nio.file.Files.isSymbolicLink(receipt.toPath()) &&
                    !java.nio.file.Files.isSymbolicLink(temporary.toPath())) { "Unsafe backup receipt" }
            temporary.writeText(expected + "\n", Charsets.UTF_8)
            require(temporary.renameTo(receipt)) { "Failed to save export receipt" }
        } catch (failure: Exception) {
            for (uri in created) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            throw failure
        }
    }
}
