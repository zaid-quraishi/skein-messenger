package chat.skein.net

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [SkeinEndpoints.privacyUrl]: the policy page is one document in English and Hindi, and every
 * link to it names the language the app is shown in.
 */
class PrivacyUrlTest {

    @Test
    fun `the policy link names the app's language, at the server root rather than under the API`() {
        val endpoints = SkeinEndpoints(baseUrl = "https://skein.example/")

        assertEquals("https://skein.example/privacy?lang=hi", endpoints.privacyUrl("hi"))
        assertEquals("https://skein.example/privacy?lang=en", endpoints.privacyUrl("en"))
    }
}
