package chat.skein.platform

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The real `javax.crypto` [AppLockHasher] — the JVM half of "the Android actual and the JVM
 * test double both use `javax.crypto`, so the hashing is exercised on the JVM."
 * [chat.skein.android.lock.AndroidAppLockHasher] is its production twin; the two are
 * independent implementations of the same interface rather than shared code, because
 * `:shared`'s `jvmMain` and `:androidApp` cannot see each other's source sets — the RFC 6070
 * known-answer test is what proves they agree rather than a shared class proving it by
 * construction.
 */
class JvmAppLockHasher : AppLockHasher {
    private val random = SecureRandom()

    override fun newSalt(): ByteArray = randomBytes(SALT_BYTES)

    override fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val factory = SecretKeyFactory.getInstance(ALGORITHM)
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, DERIVED_KEY_BITS)
        return try {
            factory.generateSecret(spec).encoded
        } finally {
            // PBEKeySpec keeps its own copy of the password; nothing to clear on the char[]
            // argument itself (KeySpec API), but clearing the local copy is free and correct.
            spec.clearPassword()
        }
    }

    override fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    override fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

    private companion object {
        const val ALGORITHM = "PBKDF2WithHmacSHA1"
        const val SALT_BYTES = 16
        const val DERIVED_KEY_BITS = 256
    }
}
