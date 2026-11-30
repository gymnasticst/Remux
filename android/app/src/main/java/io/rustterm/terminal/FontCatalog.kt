package io.rustterm.terminal

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import java.io.File
import kotlin.math.abs

class FontFamily(
    val id: String,
    val name: String,
    val regular: String? = null,
    val bold: String? = null,
    val italic: String? = null,
    val boldItalic: String? = null,
    val ligatures: Boolean = false,
)

/** Bundled monospace families, the system font, and one user-imported font file. */
object FontCatalog {
    val families = listOf(
        FontFamily("jetbrains", "JetBrains Mono", "JetBrainsMono-Regular.ttf", "JetBrainsMono-Bold.ttf", "JetBrainsMono-Italic.ttf", "JetBrainsMono-BoldItalic.ttf", true),
        FontFamily("firacode", "Fira Code", "FiraCode-Regular.ttf", "FiraCode-Bold.ttf", ligatures = true),
        FontFamily("hack", "Hack", "Hack-Regular.ttf", "Hack-Bold.ttf", "Hack-Italic.ttf", "Hack-BoldItalic.ttf"),
        FontFamily("sourcecode", "Source Code Pro", "SourceCodePro-Regular.ttf", "SourceCodePro-Bold.ttf", "SourceCodePro-It.ttf", "SourceCodePro-BoldIt.ttf"),
        FontFamily("system", "System monospace"),
        FontFamily("custom", "Imported font"),
    )

    private val cache = HashMap<String, Ui.Fonts>()

    fun customFile(ctx: Context) = File(ctx.filesDir, "custom-font.ttf")
    fun hasCustom(ctx: Context) = customFile(ctx).isFile

    fun family(id: String): FontFamily = families.firstOrNull { it.id == id } ?: families[0]

    fun displayName(ctx: Context, id: String): String =
        if (id == "custom" && hasCustom(ctx)) "Imported font" else family(id).name

    /** Loads the family selected in Settings (falls back to JetBrains Mono). */
    fun terminal(ctx: Context): Ui.Fonts {
        val id = Prefs.fontId(ctx)
        return loadFamily(ctx, if (id == "custom" && !hasCustom(ctx)) "jetbrains" else id)
    }

    fun loadFamily(ctx: Context, id: String): Ui.Fonts {
        val key = if (id == "custom") "custom:" + customFile(ctx).lastModified() else id
        cache[key]?.let { return it }
        val f = build(ctx.applicationContext, id)
        cache[key] = f
        return f
    }

    private fun build(ctx: Context, id: String): Ui.Fonts {
        fun asset(name: String?): Typeface? = name?.let {
            try {
                Typeface.createFromAsset(ctx.assets, "fonts/$it")
            } catch (e: Exception) {
                null
            }
        }
        val mono = Typeface.MONOSPACE
        if (id == "system") {
            return Ui.Fonts(mono, Typeface.create(mono, Typeface.BOLD), Typeface.create(mono, Typeface.ITALIC), Typeface.create(mono, Typeface.BOLD_ITALIC))
        }
        val regular: Typeface
        var bold: Typeface? = null
        var italic: Typeface? = null
        var boldItalic: Typeface? = null
        if (id == "custom") {
            regular = try {
                Typeface.createFromFile(customFile(ctx))
            } catch (e: Exception) {
                mono
            }
        } else {
            val fam = family(id)
            regular = asset(fam.regular) ?: mono
            bold = asset(fam.bold)
            italic = asset(fam.italic)
            boldItalic = asset(fam.boldItalic)
        }
        return Ui.Fonts(
            regular,
            bold ?: Typeface.create(regular, Typeface.BOLD),
            italic ?: Typeface.create(regular, Typeface.ITALIC),
            boldItalic ?: Typeface.create(regular, Typeface.BOLD_ITALIC),
        )
    }

    /** True when 'i', 'M', 'W' and '.' all have the same advance (what a terminal grid needs). */
    fun isMonospace(tf: Typeface): Boolean {
        val p = Paint().apply {
            typeface = tf
            textSize = 100f
        }
        val w = listOf("i", "M", "W", ".", "l").map { p.measureText(it) }
        val ref = w[1]
        return ref > 0 && w.all { abs(it - ref) / ref < 0.02f }
    }

    /** Copies a font file chosen by the user into app storage. Returns an error message, or null on success. */
    fun importCustom(ctx: Context, uri: Uri): String? {
        val tmp = File(ctx.cacheDir, "font-import.tmp")
        try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > 20L * 1024 * 1024) return "The file is too large for a font"
                        out.write(buf, 0, n)
                    }
                }
            } ?: return "Cannot open the file"
            val magic = tmp.inputStream().use { s -> ByteArray(4).also { s.read(it) } }
            val ok = magic.contentEquals(byteArrayOf(0, 1, 0, 0)) || String(magic, Charsets.ISO_8859_1) in setOf("OTTO", "true", "ttcf")
            if (!ok) return "This is not a TrueType/OpenType font"
            val tf = try {
                Typeface.createFromFile(tmp)
            } catch (e: Exception) {
                return "Android cannot read this font"
            }
            if (!isMonospace(tf)) return "This font is not monospace. The terminal needs a fixed-width font."
            val dest = customFile(ctx)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
            }
            cache.keys.removeAll { it.startsWith("custom") }
            return null
        } catch (e: Exception) {
            return e.message ?: "Import failed"
        } finally {
            tmp.delete()
        }
    }
}
