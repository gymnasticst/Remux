package io.rustterm.editor

import java.io.File

class LoadedText(
    val text: String,
    /** "\n" or "\r\n": restored when saving. */
    val lineEnding: String,
    val bom: Boolean,
    val binary: Boolean,
    val tooLarge: Boolean,
)

object TextFile {
    const val MAX_BYTES = 8L * 1024 * 1024

    fun load(file: File): LoadedText {
        val size = file.length()
        if (size > MAX_BYTES) return LoadedText("", "\n", false, binary = false, tooLarge = true)
        val bytes = file.readBytes()
        val probe = minOf(bytes.size, 8000)
        for (i in 0 until probe) if (bytes[i].toInt() == 0) return LoadedText("", "\n", false, binary = true, tooLarge = false)
        var off = 0
        val bom = bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        if (bom) off = 3
        val raw = String(bytes, off, bytes.size - off, Charsets.UTF_8)
        val crlf = raw.indexOf("\r\n")
        val lf = raw.indexOf('\n')
        val ending = if (crlf >= 0 && (lf < 0 || crlf + 1 == lf)) "\r\n" else "\n"
        var text = raw
        if (raw.indexOf('\r') >= 0) text = raw.replace("\r\n", "\n").replace('\r', '\n')
        return LoadedText(text, ending, bom, binary = false, tooLarge = false)
    }

    /** Writes through a temporary file and renames it over the target; keeps the permission bits. */
    fun save(file: File, text: String, lineEnding: String = "\n", bom: Boolean = false) {
        val body = if (lineEnding == "\r\n") text.replace("\n", "\r\n") else text
        val data = body.toByteArray(Charsets.UTF_8)
        val parent = file.absoluteFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent, file.name + ".rustterm-tmp")
        tmp.outputStream().use { out ->
            if (bom) out.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
            out.write(data)
            out.flush()
            try {
                out.fd.sync()
            } catch (_: Exception) {
            }
        }
        if (file.exists()) {
            tmp.setExecutable(file.canExecute(), true)
            tmp.setReadable(file.canRead(), true)
        }
        if (!tmp.renameTo(file)) {
            file.outputStream().use { it.write(if (bom) byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + data else data) }
            tmp.delete()
        }
    }
}
