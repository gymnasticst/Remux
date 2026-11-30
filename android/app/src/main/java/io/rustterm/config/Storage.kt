package io.rustterm.config

/** Layout of `~/storage` (the same names termux-setup-storage creates) and DocumentsProvider id mapping. */
object StoragePaths {
    /** `(link name, target)` pairs. [externalAppDirs] are the app-specific folders on SD cards / USB volumes. */
    fun links(primary: String, externalAppDirs: List<String>): List<Pair<String, String>> {
        val p = primary.trimEnd('/')
        val out = ArrayList<Pair<String, String>>()
        out += "shared" to p
        out += "downloads" to "$p/Download"
        out += "dcim" to "$p/DCIM"
        out += "pictures" to "$p/Pictures"
        out += "music" to "$p/Music"
        out += "movies" to "$p/Movies"
        out += "documents" to "$p/Documents"
        externalAppDirs.forEachIndexed { i, d -> out += "external-${i + 1}" to d.trimEnd('/') }
        return out
    }

    /** File path for a DocumentsProvider document id when it names a plain file location, otherwise null. */
    fun documentPath(authority: String, docId: String, primary: String): String? {
        val root = primary.trimEnd('/')
        when (authority) {
            "com.android.externalstorage.documents" -> {
                val i = docId.indexOf(':')
                if (i <= 0) return null
                val volume = docId.substring(0, i)
                val rel = docId.substring(i + 1).trim('/')
                if (rel.split('/').any { it == ".." }) return null
                val base = when (volume) {
                    "primary" -> root
                    "home" -> "$root/Documents"
                    else -> if (volume.all { it.isLetterOrDigit() || it == '-' }) "/storage/$volume" else return null
                }
                return if (rel.isEmpty()) base else "$base/$rel"
            }
            "com.android.providers.downloads.documents" ->
                return if (docId.startsWith("raw:/") && !docId.contains("/../")) docId.substring(4) else null
        }
        return null
    }
}

object ShellQuote {
    private const val SAFE = "_@%+=:,./-"

    /**
     * Escapes a path the way macOS Terminal does when a file is dropped on it: special characters get a
     * backslash. Control characters (which cannot be backslash-escaped) fall back to single quotes.
     */
    fun path(p: String): String {
        if (p.isEmpty()) return "''"
        if (p.any { it.code < 0x20 || it.code == 0x7f }) return "'" + p.replace("'", "'\\''") + "'"
        val sb = StringBuilder()
        for (c in p) {
            if (c.isLetterOrDigit() || c in SAFE || c.code >= 0x80) sb.append(c) else sb.append('\\').append(c)
        }
        return sb.toString()
    }

    /** Several paths separated by spaces, with a trailing space (so the user can keep typing), like macOS. */
    fun paths(list: List<String>): String = list.joinToString(" ") { path(it) } + " "
}

object GuestPaths {
    /** Path as the program inside the proot guest sees it, or null if [path] is not inside [rootfs]. */
    fun hostToGuest(path: String, rootfs: String): String? {
        val r = rootfs.trimEnd('/')
        if (path == r) return "/"
        return if (path.startsWith("$r/")) path.substring(r.length) else null
    }

    /** Host locations that the guest launch binds at the same path. */
    fun visibleInGuest(path: String): Boolean = path == "/storage" || path.startsWith("/storage/") || path.startsWith("/sdcard/")
}
