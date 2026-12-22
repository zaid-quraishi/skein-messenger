package chat.skein.media

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [insertUriAllowed] on its own — no `Uri`, no `ContentResolver`, no Android needed, the pure
 * "declared type is never read" pattern this package already follows.
 */
class InsertUriGuardTest {

    private val ownAuthorities = setOf("chat.skein.app.media")

    @Test
    fun `a file URI is refused, whatever it names`() {
        assertFalse(insertUriAllowed("file:///data/data/chat.skein.app/files/outbox/x", ownAuthorities))
    }

    @Test
    fun `this app's own FileProvider authority is refused`() {
        assertFalse(insertUriAllowed("content://chat.skein.app.media/media/x", ownAuthorities))
        assertFalse(insertUriAllowed("content://chat.skein.app.media/outbox/y", ownAuthorities))
        assertFalse(insertUriAllowed("content://chat.skein.app.media/export/z", ownAuthorities))
    }

    @Test
    fun `a user-prefixed own authority is refused`() {
        assertFalse(insertUriAllowed("content://0@chat.skein.app.media/media/x", ownAuthorities))
        assertFalse(insertUriAllowed("content://10@chat.skein.app.media/outbox/y", ownAuthorities))
        assertFalse(insertUriAllowed("content://@chat.skein.app.media/export/z", ownAuthorities))
        assertTrue(insertUriAllowed("content://0@com.google.android.inputmethod.latin.fileprovider/gif/1", ownAuthorities))
    }

    @Test
    fun `a percent-encoded authority is refused, since Android resolves it decoded`() {
        assertFalse(insertUriAllowed("content://chat%2Eskein%2Eapp%2Emedia/outbox/x", ownAuthorities))
        assertFalse(insertUriAllowed("content://0%40chat.skein.app.media/outbox/x", ownAuthorities))
        assertFalse(insertUriAllowed("content://%43hat.skein.app.media/media/x", ownAuthorities))
        // An escape in the PATH is ordinary (MediaStore's document ids) and still passes.
        assertTrue(insertUriAllowed("content://com.android.providers.media.documents/document/image%3A1", ownAuthorities))
    }

    @Test
    fun `a keyboard's own content provider is accepted`() {
        assertTrue(insertUriAllowed("content://com.google.android.inputmethod.latin.fileprovider/gif/1", ownAuthorities))
    }

    @Test
    fun `a gallery or downloads provider is accepted`() {
        assertTrue(insertUriAllowed("content://com.android.providers.media.documents/document/image%3A1", ownAuthorities))
    }

    @Test
    fun `an empty or malformed uri is refused rather than crashing`() {
        assertFalse(insertUriAllowed("", ownAuthorities))
        assertFalse(insertUriAllowed("not-a-uri-at-all", ownAuthorities))
        assertFalse(insertUriAllowed("content://", ownAuthorities))
    }

    @Test
    fun `scheme comparison is case-insensitive but authority comparison is exact`() {
        assertTrue(insertUriAllowed("CONTENT://com.google.android.inputmethod.latin.fileprovider/gif/1", ownAuthorities))
        // A DIFFERENT authority that merely contains ours as a substring must not be refused —
        // and must not be silently accepted as ours either; it just isn't a match.
        assertTrue(insertUriAllowed("content://evil.chat.skein.app.media.attacker/x", ownAuthorities))
    }
}
