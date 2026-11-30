package io.rustterm.terminal

import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * Wait for every JNI user to leave the native session before freeing the pointer.
 * No Android dependency, so the critical race can be tested on the JVM.
 */
internal object SessionCleanup {
    fun start(
        reader: Thread,
        writer: ExecutorService,
        killChild: () -> Unit,
        freeNative: () -> Unit,
        name: String,
    ): Thread {
        // Discard queued input and interrupt any blocked writer. Interrupting a JNI
        // call is not guaranteed to stop it, so its *actual* completion is required.
        writer.shutdownNow()
        return Thread({
            try {
                reader.join(2000)
                if (reader.isAlive) {
                    killChild()
                    reader.join() // never free while nativePump/nativeWait might be using it
                }
                while (!writer.awaitTermination(1, TimeUnit.DAYS)) {
                    // A long-running or blocked JNI write must not result in use-after-free.
                }
                freeNative()
            } catch (_: InterruptedException) {
                // Deliberately keep the handle allocated rather than freeing unsafely.
                Thread.currentThread().interrupt()
            }
        }, name).apply { isDaemon = true; start() }
    }
}
