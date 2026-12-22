package chat.skein.ui

import chat.skein.media.MediaCaps
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class FormatBytesTest {

    @Test
    fun `sizes are SI, as Android's Files app reads them`() {
        assertEquals("35.7 MB", formatBytes(35_700_000))
        assertEquals("842 kB", formatBytes(842_000))
        assertEquals("999 B", formatBytes(999))
        assertEquals("1.0 MB", formatBytes(1_000_000))
    }

    @Test
    fun `every shared case formats as the fixture says`() {
        fixture.cases.forEach { case -> assertEquals(case.text, formatBytes(case.bytes), "${case.bytes} bytes") }
    }

    @Test
    fun `the limits are the fixture's, and round in the unit they are shown in`() {
        assertEquals(fixture.caps["image"], MediaCaps.IMAGE_BYTES)
        assertEquals(fixture.caps["video"], MediaCaps.VIDEO_BYTES)
        assertEquals(fixture.caps["document"], MediaCaps.DOCUMENT_BYTES)
        assertEquals(fixture.caps["voice"], MediaCaps.VOICE_BYTES)
        assertEquals("25.0 MB", formatBytes(MediaCaps.VIDEO_BYTES), "the video limit reads round")
        assertEquals("10.0 MB", formatBytes(MediaCaps.IMAGE_BYTES))
        assertEquals("3.0 MB", formatBytes(MediaCaps.VOICE_BYTES))
    }

    @Serializable
    private data class Case(val bytes: Long, val text: String)

    @Serializable
    private data class Fixture(val caps: Map<String, Long>, val cases: List<Case>)

    private companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** The shared file, from the path Gradle points at (RelayPolicyTest's way). */
        val fixture: Fixture by lazy {
            val dir = requireNotNull(System.getProperty("skein.fixtures")) { "skein.fixtures is unset: run through Gradle" }
            json.decodeFromString<Fixture>(File(dir, "media-sizes.json").readText())
        }
    }
}
