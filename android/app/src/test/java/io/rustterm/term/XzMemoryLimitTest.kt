package io.rustterm.term

import io.rustterm.distro.XZ_MEMORY_LIMIT_KIB
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tukaani.xz.MemoryLimitException
import org.tukaani.xz.XZInputStream
import java.io.ByteArrayInputStream
import java.util.Base64

class XzMemoryLimitTest {
    // `printf 'kali-rootfs-test-payload\n' | xz -9 -c`: preset 9 declares a 64 MiB dictionary,
    // like the Kali NetHunter rootfs that failed to unpack with a 64 MiB decoder budget.
    private val archive = Base64.getDecoder().decode(
        "/Td6WFoAAATm1rRGBMAdGSEBHAAAAAAAAAAAACBFpCEBABhrYWxpLXJvb3Rmcy10ZXN0LXBheWxvYWQKAAAAACmw8KoFm7LKAAE5GVGQaUoftvN9AQAAAAAEWVo=",
    )
    private val payload = "kali-rootfs-test-payload\n".toByteArray()

    @Test
    fun installerBudgetUnpacksA64MiBDictionaryArchive() {
        val restored = XZInputStream(ByteArrayInputStream(archive), XZ_MEMORY_LIMIT_KIB).use { it.readBytes() }
        assertArrayEquals(payload, restored)
    }

    @Test
    fun a64MiBBudgetIsTooSmallForThatArchive() {
        val error = runCatching {
            XZInputStream(ByteArrayInputStream(archive), 64 * 1024).use { it.readBytes() }
        }.exceptionOrNull()
        assertTrue("expected MemoryLimitException, got $error", error is MemoryLimitException)
    }
}
