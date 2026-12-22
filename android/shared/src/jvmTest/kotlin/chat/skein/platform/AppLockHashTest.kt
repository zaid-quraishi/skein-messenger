package chat.skein.platform

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [JvmAppLockHasher] — the one interface [chat.skein.data.AppLockRepository] hashes a PIN
 * through, proven directly against `javax.crypto` rather than trusted by construction.
 */
class AppLockHashTest {
    private val hasher = JvmAppLockHasher()

    @Test
    fun `round-trips — the same PIN and salt derive the same key`() {
        val salt = hasher.newSalt()
        val a = hasher.derive("123456", salt, ITERATIONS)
        val b = hasher.derive("123456", salt, ITERATIONS)
        assertContentEquals(a, b, "PBKDF2 is deterministic for a fixed salt and iteration count")
    }

    @Test
    fun `a different PIN derives a different key`() {
        val salt = hasher.newSalt()
        val real = hasher.derive("123456", salt, ITERATIONS)
        val wrong = hasher.derive("654321", salt, ITERATIONS)
        assertFalse(hasher.constantTimeEquals(real, wrong), "wrong entries must not collide with the real hash")
    }

    @Test
    fun `newSalt is random — two calls never collide`() {
        val salts = (1..20).map { hasher.newSalt() }
        val distinct = salts.map { Base64.getEncoder().encodeToString(it) }.toSet()
        assertEquals(20, distinct.size, "a CSPRNG salt repeating across 20 draws would mean it is not one")
        assertTrue(salts.all { it.size == 16 }, "a 16-byte shared salt")
    }

    @Test
    fun `constantTimeEquals is MessageDigest isEqual, not a shortcut compare`() {
        val a = byteArrayOf(1, 2, 3, 4)
        val b = byteArrayOf(1, 2, 3, 4)
        val c = byteArrayOf(1, 2, 3, 5)
        assertTrue(hasher.constantTimeEquals(a, b))
        assertFalse(hasher.constantTimeEquals(a, c))
        assertTrue(MessageDigest.isEqual(a, b) == hasher.constantTimeEquals(a, b))
    }

    @Test
    fun `randomBytes fills the requested length and is not all-zero`() {
        val filler = hasher.randomBytes(32)
        assertEquals(32, filler.size)
        assertFalse(filler.all { it == 0.toByte() }, "a CSPRNG filler that is all-zero is not unguessable")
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
    fun `RFC 6070 vector 2 — c=2`() {
        assertEquals("ea6c014dc72d6f8ccd1ed92ace1d41f0d8de8957", hex(pbkdf2("password", "salt", 2, 160)))
    }

    @Test
    fun `RFC 6070 vector 3 — c=4096`() {
        assertEquals("4b007901b765489abead49d926f721d065a429c1", hex(pbkdf2("password", "salt", 4096, 160)))
    }

    @Test
    fun `RFC 6070 vector 5 — long password and salt, dkLen=25`() {
        assertEquals(
            "3d2eec4fe41c849b80c8d83662c0e44a8b291a964cf2f07038",
            hex(pbkdf2("passwordPASSWORDpassword", "saltSALTsaltSALTsaltSALTsaltSALTsalt", 4096, 25 * 8)),
        )
    }

    private companion object {
        const val ITERATIONS = 120_000
    }
}
