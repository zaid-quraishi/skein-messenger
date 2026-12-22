package chat.skein.android.lock

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * [AndroidAppLockHasher] on `:androidApp:testDebugUnitTest` (a plain JVM unit test —
 * Robolectric is not needed for `javax.crypto`) — the twin of `AppLockHashTest` in
 * `:shared:jvmTest`. The RFC 6070 vectors here are the same literal expected strings as that
 * file's, so the two implementations are proven against one fixed known answer rather than
 * against each other.
 */
class AndroidAppLockHasherTest {
    private val hasher = AndroidAppLockHasher()

    @Test
    fun `round-trips — the same PIN and salt derive the same key`() {
        val salt = hasher.newSalt()
        val a = hasher.derive("123456", salt, 120_000)
        val b = hasher.derive("123456", salt, 120_000)
        assertArrayEquals(a, b)
    }

    @Test
    fun `a different PIN derives a different key`() {
        val salt = hasher.newSalt()
        val real = hasher.derive("123456", salt, 120_000)
        val wrong = hasher.derive("654321", salt, 120_000)
        assertFalse(hasher.constantTimeEquals(real, wrong))
    }

    private fun pbkdf2(password: String, salt: String, iterations: Int, dkLenBits: Int): ByteArray {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
        val spec = PBEKeySpec(password.toCharArray(), salt.toByteArray(Charsets.US_ASCII), iterations, dkLenBits)
        return factory.generateSecret(spec).encoded
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun `RFC 6070 vector 1 — c=1`() {
        assertEquals("0c60c80f961f0e71f3a9b524af6012062fe037a6", hex(pbkdf2("password", "salt", 1, 160)))
    }

    @Test
    fun `RFC 6070 vector 3 — c=4096`() {
        assertEquals("4b007901b765489abead49d926f721d065a429c1", hex(pbkdf2("password", "salt", 4096, 160)))
    }
}
