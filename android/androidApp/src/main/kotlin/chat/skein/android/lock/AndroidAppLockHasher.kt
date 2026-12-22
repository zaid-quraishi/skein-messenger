package chat.skein.android.lock

import chat.skein.platform.AppLockHasher
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class AndroidAppLockHasher : AppLockHasher {
    private val random = SecureRandom()

    override fun newSalt(): ByteArray = randomBytes(SALT_BYTES)

    override fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val factory = SecretKeyFactory.getInstance(ALGORITHM)
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, DERIVED_KEY_BITS)
        return try {
            factory.generateSecret(spec).encoded
        } finally {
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
