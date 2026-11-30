package io.rustterm.editor

import java.io.File

/** Maps a file to the shell command that runs it. Commands execute in the user's terminal session. */
object RunConfig {
    private val templates: Map<String, String> = mapOf(
        "py" to "python3 {file}",
        "js" to "node {file}",
        "mjs" to "node {file}",
        "cjs" to "node {file}",
        "sh" to "sh {file}",
        "bash" to "bash {file}",
        "c" to "cc {file} -o \"\${TMPDIR:-/tmp}/{name}.out\" && \"\${TMPDIR:-/tmp}/{name}.out\"",
        "cpp" to "c++ {file} -o \"\${TMPDIR:-/tmp}/{name}.out\" && \"\${TMPDIR:-/tmp}/{name}.out\"",
        "cc" to "c++ {file} -o \"\${TMPDIR:-/tmp}/{name}.out\" && \"\${TMPDIR:-/tmp}/{name}.out\"",
        "rs" to "rustc {file} -o \"\${TMPDIR:-/tmp}/{name}.out\" && \"\${TMPDIR:-/tmp}/{name}.out\"",
        "go" to "go run {file}",
        "java" to "java {file}",
        "rb" to "ruby {file}",
        "pl" to "perl {file}",
        "php" to "php {file}",
        "lua" to "lua {file}",
    )

    fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    fun hasTemplate(file: File): Boolean = templates.containsKey(file.extension.lowercase())

    /** Full command line (starts with `cd <dir> &&`), or null if the extension has no runner. */
    fun commandFor(file: File, overrides: Map<String, String> = emptyMap()): String? {
        val ext = file.extension.lowercase()
        val template = overrides[ext] ?: templates[ext] ?: return null
        val name = file.nameWithoutExtension.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val cmd = template
            .replace("{file}", shQuote(file.name))
            .replace("{path}", shQuote(file.absolutePath))
            .replace("{name}", name)
        val dir = file.absoluteFile.parentFile?.absolutePath ?: "."
        return "cd ${shQuote(dir)} && $cmd"
    }
}
