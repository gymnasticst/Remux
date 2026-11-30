package io.rustterm.core

/**
 * The Rust core. Every call takes the opaque handle returned by [create];
 * [destroy] frees it.
 */
@Suppress("FunctionName")
object Native {
    init {
        System.loadLibrary("rustterm")
    }

    external fun create(rows: Int, cols: Int): Long
    external fun start(handle: Long, dataDir: String, sdcardPath: String, useProot: Boolean): Int
    external fun mode(handle: Long): Int
    external fun setupStorage(handle: Long, dataDir: String, sdcardPath: String): Int
    external fun write(handle: Long, data: ByteArray): Int
    external fun pump(handle: Long, timeoutMs: Int): Int
    external fun resize(handle: Long, rows: Int, cols: Int): Int
    external fun frame(handle: Long, scrollBack: Int): ByteArray
    external fun title(handle: Long): String?
    external fun history(handle: Long): Int
    external fun exitCode(handle: Long): Int
    external fun destroy(handle: Long)
    external fun installRootfs(handle: Long, dataDir: String, archivePath: String, sha256: String): Int
    external fun installDeb(handle: Long, debPath: String, dest: String): Int
    external fun isReady(handle: Long, dataDir: String): Boolean
    external fun imageUrl(abi: String): String?
    external fun provision(handle: Long, dataDir: String): String?
}
